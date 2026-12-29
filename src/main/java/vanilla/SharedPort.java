package vanilla;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Direct mode: shares the game port with the loopback node inbound
 * (see NodeService). Vanilla port of the exvipX2 plugin implementation,
 * with the Bukkit server lookup replaced by ServerCapture2 and the
 * channel lookup pinned to the vanilla 26.4.1 layout:
 *
 *   MinecraftServer.getConnection()                 (public)
 *     -> ServerConnectionListener.channels          (private
 *        List&lt;ChannelFuture&gt;, a synchronizedList)
 *     -> future.channel()                           (listening channel)
 *
 * A handler at the head of each listening pipeline tags every accepted
 * child channel with a sniffing handler before the ServerBootstrap
 * acceptor registers it, so the sniffer stays ahead of the child
 * pipeline vanilla builds in ServerConnectionListener$1.initChannel:
 *
 *   timeout, [legacy_query], splitter, FlowControlHandler, decoder,
 *   prepender, outbound_config, hackfix, packet_handler
 *
 * Game handshakes (and legacy 0xFE pings) are fired downstream
 * untouched and the sniffer removes itself, so
 * ServerHandshakePacketListenerImpl sees exactly the bytes it would
 * have seen anyway. Plain HTTP requests (the WebSocket upgrade) are
 * bridged byte-for-byte to the loopback inbound instead: the game
 * codecs and the 30s read timeout are stripped from that child's
 * pipeline so bridged bytes are never reframed or timed out, while
 * packet_handler (the Connection) stays for disconnect bookkeeping.
 *
 * Everything Netty/vanilla-shaped is reached by reflection: those
 * classes are Java 25 bytecode and must not be compile-time references
 * for the JDK 21 build. install() is called by NodeService with the
 * loopback inbound port; uninstall() removes the listening handler and
 * drops bridged connections, game traffic is never touched.
 */
final class SharedPort {
    private static final String HANDLER_NAME = "shared-port";
    private static final String[] HTTP_METHODS = {
            "GET ", "POST ", "PUT ", "HEAD ", "OPTIONS ", "DELETE ",
            "PATCH ", "CONNECT ", "TRACE "};
    private static final int MAX_BRIDGES = 512;
    private static final long MAX_QUEUED_BYTES = 8L * 1024L * 1024L;
    private static final long INSTALL_WAIT_MS = 3_000L;

    private static volatile SharedPort active;

    private final int targetPort;
    private final ClassLoader loader;
    private final Class<?> handlerType;
    private final Class<?> channelHandlerType;
    private final List<Object> listeningChannels = new ArrayList<>();
    private final Set<Socket> bridges =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private final Set<Object> httpChannels =
            Collections.newSetFromMap(new ConcurrentHashMap<Object, Boolean>());
    private volatile boolean enabled = true;

    private SharedPort(int targetPort, ClassLoader loader,
                       Class<?> handlerType, Class<?> channelHandlerType) {
        this.targetPort = targetPort;
        this.loader = loader;
        this.handlerType = handlerType;
        this.channelHandlerType = channelHandlerType;
    }

    /**
     * Installs the sniffing handler on every TCP listening channel.
     * Waits briefly for the server/listener to exist so enabling direct
     * mode during startup still lands; NodeService retries on top.
     */
    static synchronized boolean install(int targetPort) {
        uninstall();
        long deadline = System.currentTimeMillis() + INSTALL_WAIT_MS;
        Throwable lastError = null;
        while (true) {
            try {
                Object server = ServerCapture2.capture();
                if (server != null) {
                    List<Object> channels = listeningChannels(server);
                    if (!channels.isEmpty()) {
                        return installOn(server, channels, targetPort);
                    }
                    lastError = new IllegalStateException(
                            "no TCP listening channel yet");
                } else {
                    lastError = new IllegalStateException(
                            "server instance not captured yet");
                }
            } catch (Throwable error) {
                lastError = error;
            }
            if (System.currentTimeMillis() >= deadline) break;
            try {
                Thread.sleep(250L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        StatusLog.fail("shared-port", lastError);
        return false;
    }

    private static boolean installOn(Object server, List<Object> channels,
                                     int targetPort) throws Exception {
        ClassLoader loader = server.getClass().getClassLoader();
        Class<?> handlerType = Class.forName(
                "io.netty.channel.ChannelInboundHandler", false, loader);
        Class<?> channelHandlerType = Class.forName(
                "io.netty.channel.ChannelHandler", false, loader);
        SharedPort shared = new SharedPort(
                targetPort, loader, handlerType, channelHandlerType);
        try {
            for (Object channel : channels) {
                Object pipeline = call(channel, "pipeline");
                removeHandler(pipeline);
                shared.addFirst(pipeline, shared.serverHandler());
                if (call(pipeline, "get",
                        new Class<?>[]{String.class}, HANDLER_NAME) == null) {
                    throw new IllegalStateException(
                            "handler did not stick on listening pipeline");
                }
                shared.listeningChannels.add(channel);
            }
        } catch (Throwable error) {
            // Roll back a partial install so no channel is left tagged
            // by a dead instance.
            shared.enabled = false;
            for (Object channel : shared.listeningChannels) {
                try {
                    removeHandler(call(channel, "pipeline"));
                } catch (Throwable ignored) {
                    // Channel may already be closed during shutdown.
                }
            }
            if (error instanceof Exception) throw (Exception) error;
            throw new IllegalStateException(error);
        }
        active = shared;
        StatusLog.ok("shared-port", "installed on " + channels.size()
                + " listening channel(s) " + describe(channels)
                + ", target=127.0.0.1:" + targetPort);
        return true;
    }

    /** Removes the handler and drops bridged connections. */
    static synchronized void uninstall() {
        SharedPort shared = active;
        active = null;
        if (shared == null) return;
        shared.enabled = false;
        for (Object channel : shared.listeningChannels) {
            try {
                removeHandler(call(channel, "pipeline"));
            } catch (Throwable ignored) {
                // Channel may already be closed during shutdown.
            }
        }
        // Bridged (HTTP) child channels have a stripped pipeline and
        // cannot return to game service; close them. Game channels,
        // including still-undecided ones, are left alone: their
        // sniffer now forces the game decision.
        for (Object channel : shared.httpChannels) {
            try {
                call(channel, "close");
            } catch (Throwable ignored) {
                // Already closed.
            }
        }
        shared.httpChannels.clear();
        for (Socket bridge : shared.bridges) {
            closeQuietly(bridge);
        }
        shared.bridges.clear();
        StatusLog.info("shared-port", "removed");
    }

    static boolean isInstalled() {
        return active != null;
    }

    private static String describe(List<Object> channels) {
        StringBuilder out = new StringBuilder("[");
        for (Object channel : channels) {
            if (out.length() > 1) out.append(", ");
            try {
                out.append(call(channel, "localAddress"));
            } catch (Throwable ignored) {
                out.append('?');
            }
        }
        return out.append(']').toString();
    }

    /**
     * TCP listening channels of the vanilla server. Primary path is the
     * exact 26.4.1 layout (getConnection -> channels field); a shape
     * scan of the same holders is the fallback if a future version
     * renames the field.
     */
    private static List<Object> listeningChannels(Object server) throws Exception {
        Object listener = null;
        try {
            listener = call(server, "getConnection");
        } catch (Throwable ignored) {
            // Shape scan below still gets its chance.
        }
        if (listener != null) {
            List<Object> channels = channelsFromField(listener, "channels");
            if (!channels.isEmpty()) return channels;
        }
        List<Object> holders = new ArrayList<>();
        if (listener != null) holders.add(listener);
        holders.add(server);
        for (Object holder : holders) {
            List<Object> channels = channelsIn(holder);
            if (!channels.isEmpty()) return channels;
        }
        return Collections.emptyList();
    }

    /** Snapshot of a named List field, honouring synchronizedList locking. */
    private static List<Object> channelsFromField(Object holder, String name) {
        try {
            Field field = findField(holder.getClass(), name);
            if (field == null) return Collections.emptyList();
            field.setAccessible(true);
            Object value = field.get(holder);
            if (!(value instanceof List)) return Collections.emptyList();
            List<?> snapshot;
            synchronized (value) {
                snapshot = new ArrayList<>((List<?>) value);
            }
            List<Object> channels = new ArrayList<>();
            for (Object entry : snapshot) {
                Object channel = asChannel(entry);
                if (channel != null && isTcpListening(channel)) {
                    channels.add(channel);
                }
            }
            return channels;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static List<Object> channelsIn(Object holder) {
        List<Object> channels = new ArrayList<>();
        for (Object value : fieldValues(holder)) {
            if (value instanceof List) {
                List<?> snapshot;
                synchronized (value) {
                    snapshot = new ArrayList<>((List<?>) value);
                }
                for (Object entry : snapshot) {
                    Object channel = asChannel(entry);
                    if (channel != null && isTcpListening(channel)) {
                        channels.add(channel);
                    }
                }
            } else {
                Object channel = asChannel(value);
                if (channel != null && isTcpListening(channel)) {
                    channels.add(channel);
                }
            }
        }
        return channels;
    }

    /** ChannelFuture-like (has channel()) or Channel-like (has pipeline()). */
    private static Object asChannel(Object value) {
        if (value == null) return null;
        try {
            Object channel = call(value, "channel");
            if (channel != null && hasMethod(channel, "pipeline")) return channel;
        } catch (Throwable ignored) {
            // Not a future; maybe the channel itself.
        }
        return hasMethod(value, "pipeline") && hasMethod(value, "localAddress")
                ? value : null;
    }

    /**
     * Listening TCP channel only: bound to an InetSocketAddress with no
     * peer. This excludes the memory (LocalServerChannel) listener and
     * every accepted child channel.
     */
    private static boolean isTcpListening(Object channel) {
        try {
            Object local = call(channel, "localAddress");
            Object remote = call(channel, "remoteAddress");
            return local instanceof InetSocketAddress && remote == null;
        } catch (Throwable error) {
            return false;
        }
    }

    private void addFirst(Object pipeline, Object handler) throws Exception {
        Method addFirst = pipeline.getClass().getMethod(
                "addFirst", String.class, channelHandlerType);
        addFirst.invoke(pipeline, HANDLER_NAME, handler);
    }

    private static void removeHandler(Object pipeline) {
        try {
            if (call(pipeline, "get",
                    new Class<?>[]{String.class}, HANDLER_NAME) != null) {
                call(pipeline, "remove",
                        new Class<?>[]{String.class}, HANDLER_NAME);
            }
        } catch (Throwable ignored) {
            // Handler may not be present.
        }
    }

    /** Handler for the listening channel: tags each accepted child. */
    private Object serverHandler() {
        return Proxy.newProxyInstance(loader, new Class<?>[]{handlerType},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method,
                                         Object[] args) throws Throwable {
                        if ("channelRead".equals(method.getName())
                                && args != null && args.length == 2) {
                            Object child = args[1];
                            if (enabled && hasMethod(child, "pipeline")) {
                                try {
                                    // The child pipeline is still empty
                                    // here (the acceptor registers the
                                    // child and vanilla's initializer
                                    // fills it afterwards), so addFirst
                                    // keeps the sniffer at the head.
                                    addFirst(call(child, "pipeline"),
                                            childHandler());
                                } catch (Throwable error) {
                                    StatusLog.fail("shared-port", error);
                                }
                            }
                            call(args[0], "fireChannelRead",
                                    new Class<?>[]{Object.class}, child);
                            return null;
                        }
                        return forward(proxy, method, args);
                    }
                });
    }

    /** Sniffing handler for one accepted child channel. */
    private Object childHandler() {
        final ChildState state = new ChildState();
        return Proxy.newProxyInstance(loader, new Class<?>[]{handlerType},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method,
                                         Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("channelRead".equals(name)
                                && args != null && args.length == 2) {
                            onChildRead(state, args[0], args[1]);
                            return null;
                        }
                        if ("channelInactive".equals(name)) {
                            state.closeBridge();
                            releaseBuffered(state);
                            if (args != null && args.length == 1) {
                                // Connection bookkeeping must see the
                                // disconnect in both modes.
                                call(args[0], "fireChannelInactive");
                            }
                            return null;
                        }
                        if ("exceptionCaught".equals(name)
                                && state.decision == ChildState.HTTP) {
                            // Bridged channel: the game pipeline is
                            // stripped, so end the bridge here instead
                            // of handing raw IO errors to Connection.
                            state.closeBridge();
                            try {
                                call(call(args[0], "channel"), "close");
                            } catch (Throwable ignored) {
                                // Already closed.
                            }
                            return null;
                        }
                        return forward(proxy, method, args);
                    }
                });
    }

    private void onChildRead(ChildState state, Object ctx, Object message)
            throws Exception {
        if (state.decision == ChildState.GAME) {
            call(ctx, "fireChannelRead", new Class<?>[]{Object.class}, message);
            return;
        }
        if (state.decision == ChildState.HTTP) {
            state.enqueue(message);
            return;
        }
        state.buffered.add(message);
        int decision = enabled ? classify(state.buffered) : ChildState.GAME;
        if (decision == ChildState.UNDECIDED) return;
        state.decision = decision;
        List<Object> pending = new ArrayList<>(state.buffered);
        state.buffered.clear();
        if (decision == ChildState.GAME) {
            for (Object buffered : pending) {
                call(ctx, "fireChannelRead",
                        new Class<?>[]{Object.class}, buffered);
            }
            try {
                removeHandler(call(ctx, "pipeline"));
            } catch (Throwable ignored) {
                // The game pipeline may already have closed the channel;
                // a leftover sniffer still forwards every read.
            }
            return;
        }
        startBridge(state, ctx, pending);
    }

    /**
     * HTTP method prefix means node traffic; anything else is the game.
     * A Minecraft handshake cannot collide: its second byte is packet
     * id 0, never an ASCII letter of a method name.
     */
    private static int classify(List<Object> buffered) throws Exception {
        byte[] head = peek(buffered, 8);
        if (head.length == 0) return ChildState.UNDECIDED;
        String text = new String(head, "US-ASCII");
        for (String method : HTTP_METHODS) {
            if (text.startsWith(method)) return ChildState.HTTP;
            if (method.startsWith(text)) return ChildState.UNDECIDED;
        }
        return ChildState.GAME;
    }

    private void startBridge(final ChildState state, Object ctx,
                             List<Object> pending) {
        Object channel = null;
        try {
            channel = call(ctx, "channel");
            if (bridges.size() >= MAX_BRIDGES) {
                throw new IllegalStateException("too many bridged connections");
            }
            // Strip the game codecs and the 30s read timeout so bridged
            // bytes are never reframed or timed out. packet_handler
            // (the Connection) stays so disconnect bookkeeping and the
            // pending/connections lists stay normal; its tick has no
            // handshake timeout of its own.
            Object pipeline = call(ctx, "pipeline");
            Object names = call(pipeline, "names");
            if (names instanceof List) {
                for (Object entry : new ArrayList<>((List<?>) names)) {
                    String handlerName = String.valueOf(entry);
                    if (!HANDLER_NAME.equals(handlerName)
                            && !"packet_handler".equals(handlerName)) {
                        try {
                            call(pipeline, "remove",
                                    new Class<?>[]{String.class}, handlerName);
                        } catch (Throwable ignored) {
                            // Checked below: a codec that refuses
                            // removal aborts this bridge instead of
                            // corrupting the byte stream.
                        }
                    }
                }
            }
            Object remaining = call(pipeline, "names");
            if (remaining instanceof List) {
                for (Object entry : (List<?>) remaining) {
                    String handlerName = String.valueOf(entry);
                    if (!HANDLER_NAME.equals(handlerName)
                            && !"packet_handler".equals(handlerName)) {
                        throw new IllegalStateException(
                                "pipeline handler not removable: " + handlerName);
                    }
                }
            }
            Socket socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress("127.0.0.1", targetPort), 5_000);
            state.bridge = socket;
            bridges.add(socket);
            httpChannels.add(channel);
            for (Object buffered : pending) {
                state.enqueue(buffered);
            }
            final Object bridgedChannel = channel;
            Thread writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    bridgeWriter(state);
                }
            }, "shared-port-bridge-write");
            writer.setDaemon(true);
            writer.start();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    bridgeReader(state, bridgedChannel);
                }
            }, "shared-port-bridge-read");
            reader.setDaemon(true);
            reader.start();
        } catch (Throwable error) {
            StatusLog.fail("shared-port", error);
            state.closeBridge();
            for (Object buffered : pending) release(buffered);
            if (channel != null) {
                httpChannels.remove(channel);
                try {
                    call(channel, "close");
                } catch (Throwable ignored) {
                    // Already closed.
                }
            }
        }
    }

    /** Loopback inbound -> game channel, honouring Netty writability. */
    private void bridgeReader(ChildState state, Object channel) {
        byte[] chunk = new byte[16_384];
        try {
            InputStream in = state.bridge.getInputStream();
            int read;
            while ((read = in.read(chunk)) >= 0) {
                if (read == 0) continue;
                while (!isWritable(channel)) {
                    if (!isOpen(channel) || state.closed.get()) return;
                    Thread.sleep(10L);
                }
                byte[] copy = new byte[read];
                System.arraycopy(chunk, 0, copy, 0, read);
                call(channel, "writeAndFlush",
                        new Class<?>[]{Object.class}, wrappedBuffer(copy));
            }
        } catch (Throwable ignored) {
            // Either side closing ends the bridge.
        } finally {
            state.closeBridge();
            httpChannels.remove(channel);
            try {
                call(channel, "close");
            } catch (Throwable ignored) {
                // Already closed.
            }
        }
    }

    /**
     * Game channel -> loopback inbound. Runs off the Netty event loop
     * so a slow inbound can never stall game traffic; the queue is
     * byte-capped and overflow closes the bridge.
     */
    private void bridgeWriter(ChildState state) {
        try {
            OutputStream out = state.bridge.getOutputStream();
            while (!state.closed.get()) {
                byte[] data = state.outbound.poll(30, TimeUnit.SECONDS);
                if (data == null) continue;
                state.queuedBytes.addAndGet(-data.length);
                if (data.length == 0) continue;
                out.write(data);
                out.flush();
            }
        } catch (Throwable ignored) {
            // Either side closing ends the bridge.
        } finally {
            state.closeBridge();
        }
    }

    private boolean isWritable(Object channel) {
        try {
            Object value = call(channel, "isWritable");
            return !(value instanceof Boolean) || (Boolean) value;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean isOpen(Object channel) {
        try {
            Object value = call(channel, "isOpen");
            return !(value instanceof Boolean) || (Boolean) value;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private Object wrappedBuffer(byte[] bytes) throws Exception {
        Class<?> unpooled = Class.forName("io.netty.buffer.Unpooled", false, loader);
        return unpooled.getMethod("wrappedBuffer", byte[].class)
                .invoke(null, new Object[]{bytes});
    }

    /** First bytes across buffered chunks, without consuming them. */
    private static byte[] peek(List<Object> buffered, int max) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (Object message : buffered) {
            int readable = readableBytes(message);
            int index = readerIndex(message);
            int take = Math.min(readable, max - out.size());
            if (take > 0) {
                byte[] chunk = new byte[take];
                call(message, "getBytes",
                        new Class<?>[]{int.class, byte[].class}, index, chunk);
                out.write(chunk, 0, take);
            }
            if (out.size() >= max) break;
        }
        return out.toByteArray();
    }

    private static int readableBytes(Object buffer) throws Exception {
        Object value = call(buffer, "readableBytes");
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static int readerIndex(Object buffer) throws Exception {
        Object value = call(buffer, "readerIndex");
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static byte[] drain(Object buffer) throws Exception {
        int readable = readableBytes(buffer);
        byte[] bytes = new byte[readable];
        if (readable > 0) {
            call(buffer, "getBytes",
                    new Class<?>[]{int.class, byte[].class},
                    readerIndex(buffer), bytes);
        }
        release(buffer);
        return bytes;
    }

    private static void release(Object buffer) {
        try {
            call(buffer, "release");
        } catch (Throwable ignored) {
            // Reference counting is best effort here.
        }
    }

    private static void releaseBuffered(ChildState state) {
        for (Object buffered : new ArrayList<>(state.buffered)) {
            release(buffered);
        }
        state.buffered.clear();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (Throwable ignored) {
            // Already closed.
        }
    }

    /** Default inbound-handler behaviour: forward every event downstream. */
    private static Object forward(Object proxy, Method method, Object[] args)
            throws Throwable {
        String name = method.getName();
        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
        if ("equals".equals(name)) return proxy == (args == null ? null : args[0]);
        if ("toString".equals(name)) return HANDLER_NAME;
        if (args == null || args.length == 0) return null;
        Object ctx = args[0];
        try {
            if ("channelRegistered".equals(name)) call(ctx, "fireChannelRegistered");
            else if ("channelUnregistered".equals(name)) call(ctx, "fireChannelUnregistered");
            else if ("channelActive".equals(name)) call(ctx, "fireChannelActive");
            else if ("channelInactive".equals(name)) call(ctx, "fireChannelInactive");
            else if ("channelReadComplete".equals(name)) call(ctx, "fireChannelReadComplete");
            else if ("channelWritabilityChanged".equals(name)) call(ctx, "fireChannelWritabilityChanged");
            else if ("userEventTriggered".equals(name) && args.length == 2) {
                call(ctx, "fireUserEventTriggered",
                        new Class<?>[]{Object.class}, args[1]);
            } else if ("exceptionCaught".equals(name) && args.length == 2) {
                call(ctx, "fireExceptionCaught",
                        new Class<?>[]{Throwable.class}, args[1]);
            }
            // handlerAdded/handlerRemoved need no forwarding.
        } catch (Throwable ignored) {
            // Forwarding must never break the pipeline.
        }
        return null;
    }

    private static boolean hasMethod(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            for (Method method : type.getMethods()) {
                if (method.getName().equals(name)) return true;
            }
            type = type.getSuperclass();
        }
        return false;
    }

    private static List<Object> fieldValues(Object holder) {
        List<Object> values = new ArrayList<>();
        Class<?> type = holder.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    values.add(field.get(holder));
                } catch (Throwable ignored) {
                    // Inaccessible fields are simply skipped.
                }
            }
            type = type.getSuperclass();
        }
        return values;
    }

    private static Field findField(Class<?> type, String name) {
        Field field = findFieldNamed(type, name);
        if (field != null) return field;
        // 1.21.11 base is obfuscated (channels field = d, ...).
        for (String[] candidate : VanillaNames.fieldCandidates(type, name)) {
            field = findFieldNamed(type, candidate[1], candidate[0]);
            if (field != null) return field;
        }
        return null;
    }

    private static Field findFieldNamed(Class<?> type, String name) {
        return findFieldNamed(type, name, null);
    }

    private static Field findFieldNamed(Class<?> type, String name, String declaringClass) {
        Class<?> current = type;
        while (current != null) {
            if (declaringClass != null && !declaringClass.equals(current.getName())) {
                current = current.getSuperclass();
                continue;
            }
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException missing) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static Object call(Object target, String name) throws Exception {
        return call(target, name, new Class<?>[0]);
    }

    private static Object call(Object target, String name,
                               Class<?>[] types, Object... args) throws Exception {
        Method method = findMethod(target.getClass(), name, types);
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    private static Method findMethod(Class<?> type, String name, Class<?>[] types)
            throws NoSuchMethodException {
        try {
            return findMethodNamed(type, name, types);
        } catch (NoSuchMethodException missing) {
            // 1.21.11 base is obfuscated (getConnection = ak, ...).
            for (String[] candidate : VanillaNames.methodCandidates(type, name)) {
                try {
                    return findMethodNamed(type, candidate[1], candidate[0], types);
                } catch (NoSuchMethodException alsoMissing) {
                    // try the next candidate
                }
            }
            throw missing;
        }
    }

    private static Method findMethodNamed(Class<?> type, String name, Class<?>[] types)
            throws NoSuchMethodException {
        return findMethodNamed(type, name, null, types);
    }

    private static Method findMethodNamed(Class<?> type, String name,
                                          String declaringClass, Class<?>[] types)
            throws NoSuchMethodException {
        Class<?> current = type;
        while (current != null) {
            if (declaringClass != null && !declaringClass.equals(current.getName())) {
                current = current.getSuperclass();
                continue;
            }
            try {
                return current.getMethod(name, types);
            } catch (NoSuchMethodException missing) {
                try {
                    return current.getDeclaredMethod(name, types);
                } catch (NoSuchMethodException alsoMissing) {
                    current = current.getSuperclass();
                }
            }
        }
        // Interface methods (pipeline, channel, ...) live on interfaces.
        for (Class<?> iface : allInterfaces(type)) {
            try {
                return iface.getMethod(name, types);
            } catch (NoSuchMethodException missing) {
                // Keep looking.
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    private static List<Class<?>> allInterfaces(Class<?> type) {
        List<Class<?>> out = new ArrayList<>();
        Class<?> current = type;
        while (current != null) {
            for (Class<?> iface : current.getInterfaces()) {
                collectInterface(iface, out);
            }
            current = current.getSuperclass();
        }
        return out;
    }

    private static void collectInterface(Class<?> iface, List<Class<?>> out) {
        if (out.contains(iface)) return;
        out.add(iface);
        for (Class<?> parent : iface.getInterfaces()) {
            collectInterface(parent, out);
        }
    }

    private final class ChildState {
        static final int UNDECIDED = 0;
        static final int GAME = 1;
        static final int HTTP = 2;

        final List<Object> buffered = new ArrayList<>();
        final LinkedBlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>();
        final AtomicLong queuedBytes = new AtomicLong();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile int decision = UNDECIDED;
        volatile Socket bridge;

        /** ByteBuf -> bridge writer queue; called on the event loop. */
        void enqueue(Object message) {
            try {
                byte[] bytes = drain(message);
                if (bytes.length == 0) return;
                if (closed.get()
                        || queuedBytes.addAndGet(bytes.length) > MAX_QUEUED_BYTES) {
                    closeBridge();
                    return;
                }
                outbound.offer(bytes);
            } catch (Throwable error) {
                closeBridge();
            }
        }

        void closeBridge() {
            if (!closed.compareAndSet(false, true)) return;
            outbound.offer(new byte[0]);
            Socket socket = bridge;
            if (socket != null) {
                bridges.remove(socket);
                closeQuietly(socket);
            }
        }
    }
}
