package vanilla;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Captures the running MinecraftServer instance without patching any
 * vanilla class. Vanilla keeps no static singleton: MinecraftServer.spin
 * creates the server on the caller thread, stores it in a local
 * AtomicReference, and starts a thread named "Server thread" whose
 * Runnable is a lambda capturing that reference
 * (() -&gt; ref.get().runServer()). So the instance is reachable as:
 *
 *   "Server thread" -&gt; Thread.holder.task (the lambda)
 *                   -&gt; captured AtomicReference field -&gt; get()
 *
 * Thread internals live in java.base, which does not open java.lang to
 * the unnamed module, so plain reflection on Thread.holder/target is
 * refused (verified on JDK 21). sun.misc.Unsafe (jdk.unsupported opens
 * sun.misc) reads those two fields instead; the lambda's captured field
 * is in the unnamed module and reads fine with plain reflection once
 * the task object is in hand (also verified on JDK 21 with a spin()
 * replica). Everything is looked up by name/shape, never by compile
 * time reference, so this compiles on JDK 21 and runs on Java 25.
 *
 * Named ServerCapture2 so it cannot clash with a ServerCapture helper
 * written for the fake-player route; the two are independent.
 */
final class ServerCapture2 {
    private static final String SERVER_CLASS = "net.minecraft.server.MinecraftServer";
    private static final String SERVER_THREAD_NAME = "Server thread";

    private static volatile Object cachedServer;
    private static volatile Thread cachedThread;
    private static volatile long lastFailureLog;

    // Lazily resolved sun.misc.Unsafe access (null when unavailable).
    private static volatile Object unsafe;
    private static volatile Method unsafeFieldOffset;
    private static volatile Method unsafeGetObject;
    private static volatile boolean unsafeTried;

    private ServerCapture2() {
    }

    /**
     * The running server instance, or null when it cannot be found yet
     * (server thread not started, or its task shape changed). A cached
     * instance is reused only while its server thread is still alive.
     */
    static Object capture() {
        Object cached = cachedServer;
        Thread thread = cachedThread;
        if (cached != null && thread != null && thread.isAlive()
                && SERVER_THREAD_NAME.equals(thread.getName())) {
            return cached;
        }
        cachedServer = null;
        cachedThread = null;
        try {
            for (Thread candidate : candidateThreads()) {
                Object server = serverFromThread(candidate);
                if (server != null && verify(server, candidate)) {
                    cachedServer = server;
                    cachedThread = candidate;
                    return server;
                }
            }
        } catch (Throwable error) {
            logFailure(error);
            return null;
        }
        logFailure(null);
        return null;
    }

    /** Threads named "Server thread" first, then any thread running runServer. */
    private static List<Thread> candidateThreads() {
        List<Thread> named = new ArrayList<>();
        List<Thread> byStack = new ArrayList<>();
        for (Map.Entry<Thread, StackTraceElement[]> entry
                : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            if (!thread.isAlive()) continue;
            if (SERVER_THREAD_NAME.equals(thread.getName())) {
                named.add(thread);
                continue;
            }
            StackTraceElement[] stack = entry.getValue();
            if (stack == null) continue;
            for (StackTraceElement frame : stack) {
                if (SERVER_CLASS.equals(frame.getClassName())
                        && "runServer".equals(frame.getMethodName())) {
                    byStack.add(thread);
                    break;
                }
            }
        }
        named.addAll(byStack);
        return named;
    }

    /** Thread task -> captured reference -> server, scanning by shape. */
    private static Object serverFromThread(Thread thread) {
        Object task = threadTask(thread);
        if (task == null) return null;
        Object direct = asServer(task);
        if (direct != null) return direct;
        // One level: fields of the task (lambda captures, anonymous
        // Runnable fields). Values may be the server itself or an
        // AtomicReference holding it (the spin() shape). Only
        // AtomicReference.get() is invoked: it is side-effect free,
        // unlike an arbitrary captured Supplier.
        for (Object value : fieldValues(task)) {
            Object server = asServer(value);
            if (server != null) return server;
            if (value instanceof AtomicReference) {
                server = asServer(((AtomicReference<?>) value).get());
                if (server != null) return server;
            }
        }
        return null;
    }

    /** The Runnable a thread was created with, across JDK layouts. */
    private static Object threadTask(Thread thread) {
        // JDK 19+ layout: Thread.holder.task. Older: Thread.target.
        try {
            Field holderField = Thread.class.getDeclaredField("holder");
            Object holder = readField(thread, holderField);
            if (holder != null) {
                Object task = readField(holder,
                        holder.getClass().getDeclaredField("task"));
                if (task != null) return task;
            }
        } catch (Throwable ignored) {
            // Fall through to the legacy field below.
        }
        try {
            return readField(thread, Thread.class.getDeclaredField("target"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Reads a field by plain reflection when the module allows it
     * (unnamed-module classes: the lambda, vanilla classes), otherwise
     * through Unsafe (java.base internals such as Thread.holder).
     */
    private static Object readField(Object owner, Field field) throws Exception {
        try {
            field.setAccessible(true);
            return field.get(owner);
        } catch (Throwable refused) {
            Object access = unsafe();
            if (access == null) {
                if (refused instanceof Exception) throw (Exception) refused;
                throw new IllegalStateException("field access refused", refused);
            }
            long offset = ((Number) unsafeFieldOffset.invoke(access, field)).longValue();
            return unsafeGetObject.invoke(access, owner, offset);
        }
    }

    private static Object unsafe() {
        if (unsafeTried) return unsafe;
        synchronized (ServerCapture2.class) {
            if (unsafeTried) return unsafe;
            unsafeTried = true;
            try {
                Class<?> type = Class.forName("sun.misc.Unsafe");
                Field theUnsafe = type.getDeclaredField("theUnsafe");
                theUnsafe.setAccessible(true);
                unsafeFieldOffset = type.getMethod("objectFieldOffset", Field.class);
                unsafeGetObject = type.getMethod("getObject", Object.class, long.class);
                unsafe = theUnsafe.get(null);
            } catch (Throwable unavailable) {
                unsafe = null;
            }
            return unsafe;
        }
    }

    /** Non-static field values of an object, best effort per field. */
    private static List<Object> fieldValues(Object owner) {
        List<Object> values = new ArrayList<>();
        Class<?> type = owner.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    values.add(readField(owner, field));
                } catch (Throwable ignored) {
                    // Inaccessible fields are simply skipped.
                }
            }
            type = type.getSuperclass();
        }
        return values;
    }

    /** The value itself when its class hierarchy contains MinecraftServer. */
    private static Object asServer(Object value) {
        if (value == null) return null;
        Class<?> type = value.getClass();
        while (type != null) {
            if (SERVER_CLASS.equals(type.getName())) return value;
            type = type.getSuperclass();
        }
        return null;
    }

    /**
     * Cross-checks a candidate: MinecraftServer.serverThread must be
     * the thread it was captured from (when that field is readable),
     * which rejects stale instances from an earlier server in the JVM.
     */
    private static boolean verify(Object server, Thread thread) {
        try {
            Class<?> type = server.getClass();
            while (type != null && !SERVER_CLASS.equals(type.getName())) {
                type = type.getSuperclass();
            }
            if (type == null) return false;
            Object serverThread = readField(server,
                    type.getDeclaredField("serverThread"));
            return serverThread == null || serverThread == thread;
        } catch (Throwable unreadable) {
            // Field renamed in some future version: the capture shape
            // (named thread + captured reference) is already specific.
            return true;
        }
    }

    private static void logFailure(Throwable error) {
        long now = System.currentTimeMillis();
        if (now - lastFailureLog < 60_000L) return;
        lastFailureLog = now;
        if (error != null) {
            StatusLog.fail("server-capture", error);
        } else {
            StatusLog.fail("server-capture",
                    "server instance not found via Server thread target");
        }
    }
}
