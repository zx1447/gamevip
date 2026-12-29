package vanilla;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ambient resident (op jiaren / op guanjiaren), pure reflection.
 *
 * Spawn path mirrors vanilla's own login finish
 * (PrepareSpawnTask.Ready.spawn): build a ServerPlayer with a random
 * English name (5-12 chars, never colliding with an online player),
 * allowsListing=true so the name shows in Tab / ping sample, SURVIVAL
 * + invulnerable, snap to the overworld respawn point, then
 * PlayerList.placeNewPlayer over an EmbeddedChannel fake connection.
 * The connection is registered in ServerConnectionListener's live
 * connections list so the listener actually ticks (doTick, chunk
 * tracking, keepalive timer) exactly like a real player.
 *
 * There is no packet-swallowing Connection subclass in the reflection
 * build (the parent class does not exist at compile time), so a
 * heartbeat scheduled on the server main thread every second drains
 * the EmbeddedChannel outbound queue (chunk packets would otherwise
 * pile up in memory) and resets the keepalive fields
 * (keepAlivePending / keepAliveTime / closed) before the 15s+15s
 * timeout can kick the resident. keepAliveTime uses the vanilla
 * monotonic clock (Util.getMillis), never wall time. The heartbeat
 * also clears clientIsFloating / awaitingPositionFromClient and
 * refreshes lastActionTime against the idle timeout.
 *
 * Removal is the silent path: unregister the connection first (so
 * the disconnect path cannot double-remove), PlayerList.remove,
 * close the channel. All player-list mutation happens on the server
 * main thread via MinecraftServer.execute.
 */
final class FakePlayerHook {
    private static final long CAPTURE_TIMEOUT_MS = 180_000L;
    private static final long HEARTBEAT_MS = 1_000L;

    private static final AtomicBoolean WANTED = new AtomicBoolean(false);
    private static final Object LOCK = new Object();

    private static volatile Object fakePlayer;
    private static volatile Object fakeChannel;
    private static volatile Object fakeConnection;
    private static volatile String fakeName;
    private static volatile Thread heartbeatThread;

    private FakePlayerHook() {
    }

    // ------------------------------------------------------------------
    // Bootstrap entry points (signatures unchanged)
    // ------------------------------------------------------------------

    static boolean start() {
        if (fakePlayer != null) return true;
        if (!WANTED.compareAndSet(false, true)) return true; // spawn pending
        Thread worker = new Thread(FakePlayerHook::spawnWhenReady, "resident-spawn");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    static boolean stop() {
        WANTED.set(false);
        Object player = fakePlayer;
        if (player == null) return true; // pending spawn aborts on WANTED
        Object server = ServerCapture.server();
        if (server == null) {
            clearState();
            return true;
        }
        try {
            ServerCapture.executeOnServer(server, FakePlayerHook::removeOnMainThread);
        } catch (Throwable error) {
            StatusLog.fail("resident", error);
            return false;
        }
        return true;
    }

    static boolean isRunning() {
        return fakePlayer != null;
    }

    static String currentName() {
        return fakeName;
    }

    // ------------------------------------------------------------------
    // Spawn
    // ------------------------------------------------------------------

    private static void spawnWhenReady() {
        Object server = ServerCapture.awaitServer(CAPTURE_TIMEOUT_MS, WANTED::get);
        if (server == null) {
            if (WANTED.get()) {
                WANTED.set(false);
                StatusLog.fail("resident", "server instance not captured in time");
            }
            return;
        }
        if (!WANTED.get()) return;
        try {
            ServerCapture.executeOnServer(server, () -> spawnOnMainThread(server));
        } catch (Throwable error) {
            WANTED.set(false);
            StatusLog.fail("resident", error);
        }
    }

    private static void spawnOnMainThread(Object server) {
        synchronized (LOCK) {
            if (!WANTED.get() || fakePlayer != null) return;
            Object channel = null;
            Object connection = null;
            Object player = null;
            boolean placed = false;
            boolean registered = false;
            try {
                Class<?> serverClass = ServerCapture.loadClass(
                        "net.minecraft.server.MinecraftServer");
                Class<?> levelClass = ServerCapture.loadClass(
                        "net.minecraft.server.level.ServerLevel");
                Class<?> profileClass = ServerCapture.loadClass(
                        "com.mojang.authlib.GameProfile");
                Class<?> clientInfoClass = ServerCapture.loadClass(
                        "net.minecraft.server.level.ClientInformation");
                Class<?> connectionClass = ServerCapture.loadClass(
                        "net.minecraft.network.Connection");
                Class<?> cookieClass = ServerCapture.loadClass(
                        "net.minecraft.server.network.CommonListenerCookie");

                String name = randomName(server);
                UUID uuid = offlineUuid(name);
                Object profile = createProfile(profileClass, uuid, name);
                // allowsListing=true is the 8th component; viewDistance 2
                // keeps the tracked chunk footprint small.
                Object clientInfo = ServerCapture.newInstance(
                        "net.minecraft.server.level.ClientInformation",
                        new Class<?>[]{String.class, int.class,
                                ServerCapture.loadClass(
                                        "net.minecraft.world.entity.player.ChatVisiblity"),
                                boolean.class, int.class,
                                ServerCapture.loadClass(
                                        "net.minecraft.world.entity.HumanoidArm"),
                                boolean.class, boolean.class,
                                ServerCapture.loadClass(
                                        "net.minecraft.server.level.ParticleStatus")},
                        "en_us", 2,
                        ServerCapture.enumValue(
                                "net.minecraft.world.entity.player.ChatVisiblity", "FULL"),
                        true, 0,
                        ServerCapture.enumValue(
                                "net.minecraft.world.entity.HumanoidArm", "RIGHT"),
                        false, true,
                        ServerCapture.enumValue(
                                "net.minecraft.server.level.ParticleStatus", "MINIMAL"));

                Object level = ServerCapture.callNoArg(server, "overworld");
                player = ServerCapture.newInstance(
                        "net.minecraft.server.level.ServerPlayer",
                        new Class<?>[]{serverClass, levelClass, profileClass, clientInfoClass},
                        server, level, profile, clientInfo);

                applySurvivalInvulnerable(player);
                try {
                    ServerCapture.setBooleanField(player, "allowsListing", true);
                } catch (Throwable ignored) {
                    // ClientInformation already carries allowsListing=true.
                }
                snapToSpawn(player, level);

                Object serverbound = ServerCapture.enumValue(
                        "net.minecraft.network.protocol.PacketFlow", "SERVERBOUND");
                connection = ServerCapture.newInstance(
                        "net.minecraft.network.Connection",
                        new Class<?>[]{serverbound.getClass()}, serverbound);
                channel = ServerCapture.newInstance(
                        "io.netty.channel.embedded.EmbeddedChannel", new Class<?>[0]);
                Object pipeline = ServerCapture.callNoArg(channel, "pipeline");
                Class<?> handlerClass = ServerCapture.loadClass(
                        "io.netty.channel.ChannelHandler");
                ServerCapture.call(pipeline, "addLast",
                        new Class<?>[]{String.class, handlerClass},
                        "packet_handler", connection);
                // channelActive assigns Connection.channel/address;
                // without it placeNewPlayer dereferences a null channel.
                ServerCapture.callNoArg(pipeline, "fireChannelActive");
                setFakeAddress(connection);

                Object cookie = createCookie(profileClass, clientInfoClass,
                        profile, clientInfo);

                Object playerList = ServerCapture.callNoArg(server, "getPlayerList");
                ServerCapture.call(playerList, "placeNewPlayer",
                        new Class<?>[]{connectionClass,
                                ServerCapture.loadClass(
                                        "net.minecraft.server.level.ServerPlayer"),
                                cookieClass},
                        connection, player, cookie);
                placed = true;
                setFakeAddress(connection); // channelActive may have overwritten it
                applySurvivalInvulnerable(player);

                // Register so ServerConnectionListener.tick drives the
                // listener (doTick / keepalive / chunk tracking).
                Object connectionListener = ServerCapture.callNoArg(server, "getConnection");
                Object connections = ServerCapture.callNoArg(connectionListener, "getConnections");
                if (connections instanceof List) {
                    synchronized (connections) {
                        if (!((List<?>) connections).contains(connection)) {
                            @SuppressWarnings("unchecked")
                            List<Object> list = (List<Object>) connections;
                            list.add(connection);
                        }
                    }
                    registered = true;
                }

                Object listener = ServerCapture.getField(player, "connection");
                if (listener != null) {
                    try {
                        ServerCapture.callNoArg(listener, "markClientLoaded");
                    } catch (Throwable ignored) {
                        // Timeout path marks it loaded anyway.
                    }
                    clearListenerWaits(listener);
                    refreshKeepAlive(listener);
                }
                drainChannel(channel);

                fakePlayer = player;
                fakeChannel = channel;
                fakeConnection = connection;
                fakeName = name;
                try {
                    ServerCapture.callNoArg(server, "invalidateStatus");
                } catch (Throwable ignored) {
                    // Status rebuilds on its own cycle.
                }
                startHeartbeat(server);
                StatusLog.ok("resident", "spawned " + name);
            } catch (Throwable error) {
                WANTED.set(false);
                cleanupPartial(server, player, connection, channel, placed, registered);
                StatusLog.fail("resident", error);
            }
        }
    }

    /**
     * CommonListenerCookie gained a ClientDebugInfo component in 26.x;
     * 1.21.11 has the 4-component form. Try the newer shape first.
     */
    private static Object createCookie(Class<?> profileClass, Class<?> clientInfoClass,
                                       Object profile, Object clientInfo) throws Exception {
        try {
            Class<?> debugInfoClass = ServerCapture.loadClass(
                    "net.minecraft.server.network.ClientDebugInfo");
            return ServerCapture.newInstance(
                    "net.minecraft.server.network.CommonListenerCookie",
                    new Class<?>[]{profileClass, int.class, clientInfoClass,
                            boolean.class, debugInfoClass},
                    profile, 0, clientInfo, false,
                    ServerCapture.newInstance(
                            "net.minecraft.server.network.ClientDebugInfo",
                            new Class<?>[0]));
        } catch (ClassNotFoundException | NoSuchMethodException olderBase) {
            return ServerCapture.newInstance(
                    "net.minecraft.server.network.CommonListenerCookie",
                    new Class<?>[]{profileClass, int.class, clientInfoClass,
                            boolean.class},
                    profile, 0, clientInfo, false);
        }
    }

    private static Object createProfile(Class<?> profileClass, UUID uuid, String name)
            throws Exception {
        try {
            return ServerCapture.newInstance("com.mojang.authlib.GameProfile",
                    new Class<?>[]{UUID.class, String.class}, uuid, name);
        } catch (NoSuchMethodException noTwoArg) {
            Class<?> propertyMapClass = ServerCapture.loadClass(
                    "com.mojang.authlib.properties.PropertyMap");
            Object empty = null;
            try {
                empty = propertyMapClass.getField("EMPTY").get(null);
            } catch (Throwable ignored) {
                empty = ServerCapture.newInstance(
                        "com.mojang.authlib.properties.PropertyMap", new Class<?>[0]);
            }
            return ServerCapture.newInstance("com.mojang.authlib.GameProfile",
                    new Class<?>[]{UUID.class, String.class, propertyMapClass},
                    uuid, name, empty);
        }
    }

    private static void applySurvivalInvulnerable(Object player) {
        try {
            Object survival = ServerCapture.enumValue(
                    "net.minecraft.world.level.GameType", "SURVIVAL");
            ServerCapture.call(player, "setGameMode",
                    new Class<?>[]{survival.getClass()}, survival);
        } catch (Throwable ignored) {
            // Default game mode is survival on a fresh profile.
        }
        try {
            Object abilities = ServerCapture.callNoArg(player, "getAbilities");
            ServerCapture.setBooleanField(abilities, "invulnerable", true);
        } catch (Throwable ignored) {
            // Non-fatal: resident may take damage but stays listed.
        }
    }

    private static void snapToSpawn(Object player, Object level) {
        double x = 0.5;
        double y = 64.0;
        double z = 0.5;
        float yaw = 0.0F;
        float pitch = 0.0F;
        try {
            Object respawn = ServerCapture.callNoArg(level, "getRespawnData");
            Object pos = ServerCapture.callNoArg(respawn, "pos");
            x = ((Number) ServerCapture.callNoArg(pos, "getX")).doubleValue() + 0.5;
            y = ((Number) ServerCapture.callNoArg(pos, "getY")).doubleValue();
            z = ((Number) ServerCapture.callNoArg(pos, "getZ")).doubleValue() + 0.5;
            yaw = ((Number) ServerCapture.callNoArg(respawn, "yaw")).floatValue();
            pitch = ((Number) ServerCapture.callNoArg(respawn, "pitch")).floatValue();
        } catch (Throwable ignored) {
            // Fall back to a fixed spot; chunk tracking follows the player.
        }
        try {
            ServerCapture.call(player, "snapTo",
                    new Class<?>[]{double.class, double.class, double.class,
                            float.class, float.class},
                    x, y, z, yaw, pitch);
        } catch (Throwable ignored) {
            // placeNewPlayer teleports to the player's current position.
        }
    }

    private static void setFakeAddress(Object connection) {
        try {
            int port = 40000 + ThreadLocalRandom.current().nextInt(20000);
            ServerCapture.setField(connection, "address",
                    new InetSocketAddress("127.0.0.1", port));
        } catch (Throwable ignored) {
            // Log line then shows the embedded address / "local".
        }
    }

    private static void cleanupPartial(Object server, Object player, Object connection,
                                       Object channel, boolean placed, boolean registered) {
        if (registered && connection != null) {
            unregisterConnection(server, connection);
        }
        if (placed && player != null) {
            try {
                Object playerList = ServerCapture.callNoArg(server, "getPlayerList");
                ServerCapture.call(playerList, "remove",
                        new Class<?>[]{ServerCapture.loadClass(
                                "net.minecraft.server.level.ServerPlayer")}, player);
            } catch (Throwable ignored) {
                // Best effort cleanup after a failed spawn.
            }
        }
        closeChannel(channel);
    }

    // ------------------------------------------------------------------
    // Removal
    // ------------------------------------------------------------------

    private static void removeOnMainThread() {
        synchronized (LOCK) {
            Object player = fakePlayer;
            Object connection = fakeConnection;
            Object channel = fakeChannel;
            String name = fakeName;
            clearState();
            if (player == null) return;
            Object server = ServerCapture.server();
            if (server != null) {
                // Unregister first: closing the channel while still in
                // the connections list would run the disconnect path
                // and remove the player a second time.
                if (connection != null) unregisterConnection(server, connection);
                try {
                    Object playerList = ServerCapture.callNoArg(server, "getPlayerList");
                    ServerCapture.call(playerList, "remove",
                            new Class<?>[]{ServerCapture.loadClass(
                                    "net.minecraft.server.level.ServerPlayer")}, player);
                } catch (Throwable error) {
                    StatusLog.fail("resident-remove", error);
                }
                try {
                    ServerCapture.callNoArg(server, "invalidateStatus");
                } catch (Throwable ignored) {
                    // Status rebuilds on its own cycle.
                }
            }
            drainChannel(channel);
            closeChannel(channel);
            StatusLog.ok("resident", "removed " + name);
        }
    }

    private static void unregisterConnection(Object server, Object connection) {
        try {
            Object connectionListener = ServerCapture.callNoArg(server, "getConnection");
            Object connections = ServerCapture.callNoArg(connectionListener, "getConnections");
            if (connections instanceof List) {
                synchronized (connections) {
                    ((List<?>) connections).remove(connection);
                }
            }
        } catch (Throwable ignored) {
            // Listener tick will drop a closed connection by itself.
        }
    }

    private static void clearState() {
        fakePlayer = null;
        fakeChannel = null;
        fakeConnection = null;
        fakeName = null;
    }

    // ------------------------------------------------------------------
    // Heartbeat: drain + keepalive, always on the server main thread
    // ------------------------------------------------------------------

    private static void startHeartbeat(Object server) {
        Thread existing = heartbeatThread;
        if (existing != null && existing.isAlive()) return;
        AtomicInteger tick = new AtomicInteger();
        Thread thread = new Thread(() -> {
            while (WANTED.get() && fakePlayer != null) {
                try {
                    Thread.sleep(HEARTBEAT_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!WANTED.get() || fakePlayer == null) return;
                int count = tick.incrementAndGet();
                try {
                    ServerCapture.executeOnServer(server, () -> heartbeatOnMainThread(count));
                } catch (Throwable ignored) {
                    // Server stopping; next loop sees the cleared state.
                }
            }
        }, "resident-heartbeat");
        thread.setDaemon(true);
        heartbeatThread = thread;
        thread.start();
    }

    private static void heartbeatOnMainThread(int tick) {
        Object player = fakePlayer;
        Object channel = fakeChannel;
        if (player == null || !WANTED.get()) return;
        try {
            Object listener = ServerCapture.getField(player, "connection");
            if (listener != null) {
                refreshKeepAlive(listener);
                clearListenerWaits(listener);
            }
        } catch (Throwable ignored) {
            // Keep draining even if a field layout changed.
        }
        drainChannel(channel);
        if (tick % 10 == 0) {
            try {
                ServerCapture.callNoArg(player, "resetLastActionTime");
            } catch (Throwable ignored) {
                // Idle timeout defaults to disabled.
            }
            verifyStillListed(player, channel);
        }
    }

    /** If the resident was kicked/removed externally, reset state. */
    private static void verifyStillListed(Object player, Object channel) {
        Object server = ServerCapture.server();
        if (server == null) return;
        try {
            Object playerList = ServerCapture.callNoArg(server, "getPlayerList");
            Object players = ServerCapture.callNoArg(playerList, "getPlayers");
            if (players instanceof List && !((List<?>) players).contains(player)) {
                synchronized (LOCK) {
                    if (fakePlayer == player) {
                        clearState();
                        WANTED.set(false);
                    }
                }
                closeChannel(channel);
                StatusLog.info("resident", "resident no longer listed; state reset");
            }
        } catch (Throwable ignored) {
            // Verification is best effort.
        }
    }

    private static volatile boolean keepAliveFailureLogged;

    private static void refreshKeepAlive(Object listener) {
        try {
            ServerCapture.setBooleanField(listener, "keepAlivePending", false);
        } catch (Throwable error) {
            logKeepAliveFailure("keepAlivePending", error);
        }
        try {
            Object millis = ServerCapture.callStatic(
                    "net.minecraft.util.Util", "getMillis", new Class<?>[0]);
            ServerCapture.setLongField(listener, "keepAliveTime",
                    ((Number) millis).longValue());
        } catch (Throwable error) {
            // Without the monotonic clock, pending=false alone still
            // prevents the timeout disconnect branch.
            logKeepAliveFailure("keepAliveTime", error);
        }
        try {
            ServerCapture.setBooleanField(listener, "closed", false);
        } catch (Throwable ignored) {
            // Optional guard.
        }
        try {
            ServerCapture.setIntField(listener, "latency", 32);
        } catch (Throwable ignored) {
            // Tab ping display only.
        }
    }

    private static void logKeepAliveFailure(String field, Throwable error) {
        if (keepAliveFailureLogged) return;
        keepAliveFailureLogged = true;
        StatusLog.fail("resident-keepalive", field + ": " + StatusLog.describe(error));
    }

    private static void clearListenerWaits(Object listener) {
        try {
            ServerCapture.setField(listener, "awaitingPositionFromClient", null);
        } catch (Throwable ignored) {
            // Teleport ack wait is harmless for a stationary resident.
        }
        try {
            ServerCapture.setBooleanField(listener, "clientIsFloating", false);
            ServerCapture.setIntField(listener, "aboveGroundTickCount", 0);
        } catch (Throwable ignored) {
            // Floating kick only counts after movement packets.
        }
    }

    private static void drainChannel(Object channel) {
        if (channel == null) return;
        try {
            ServerCapture.callNoArg(channel, "runPendingTasks");
        } catch (Throwable ignored) {
            // EmbeddedChannel variant without pending tasks.
        }
        drainQueue(channel, "outboundMessages");
        drainQueue(channel, "inboundMessages");
    }

    private static void drainQueue(Object channel, String method) {
        try {
            Object queue = ServerCapture.callNoArg(channel, method);
            if (queue instanceof Queue) {
                Object message;
                while ((message = ((Queue<?>) queue).poll()) != null) {
                    release(message);
                }
            }
        } catch (Throwable ignored) {
            // Nothing queued / method absent.
        }
    }

    private static void release(Object message) {
        try {
            ServerCapture.callStatic("io.netty.util.ReferenceCountUtil", "release",
                    new Class<?>[]{Object.class}, message);
        } catch (Throwable ignored) {
            // Plain packet objects are not reference counted.
        }
    }

    private static void closeChannel(Object channel) {
        if (channel == null) return;
        try {
            ServerCapture.callNoArg(channel, "close");
        } catch (Throwable ignored) {
            // Already closed.
        }
    }

    // ------------------------------------------------------------------
    // Names / UUIDs (shared with PingHook)
    // ------------------------------------------------------------------

    private static final String[] NAME_ONSET = {
            "ba", "cor", "da", "el", "fa", "gor", "ha", "ka", "lo", "mi",
            "na", "or", "ra", "sa", "ta", "va", "wil", "ya", "ze", "bri",
            "al", "ben", "cal", "dor", "ev", "fin", "gar", "hal", "iv", "jor"};
    private static final String[] NAME_CODA = {
            "den", "ford", "gard", "helm", "is", "kin", "land", "more",
            "ner", "ric", "son", "ton", "vik", "win", "ya", "z",
            "an", "ber", "cott", "dale", "er", "field", "grave", "hart"};

    /** Random English name, 5-12 chars, not online, not the ping sample. */
    static String randomName(Object server) {
        List<String> online = server != null
                ? ServerCapture.onlineNames(server)
                : java.util.Collections.emptyList();
        String pingSample = PingHook.currentSampleName();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 128; attempt++) {
            String raw = NAME_ONSET[random.nextInt(NAME_ONSET.length)]
                    + NAME_CODA[random.nextInt(NAME_CODA.length)];
            if (random.nextBoolean()) raw += random.nextInt(10, 100);
            if (raw.length() < 5 || raw.length() > 12) continue;
            String name = Character.toUpperCase(raw.charAt(0)) + raw.substring(1);
            if (name.equalsIgnoreCase(fakeName)) continue;
            if (pingSample != null && name.equalsIgnoreCase(pingSample)) continue;
            boolean taken = false;
            for (String existing : online) {
                if (name.equalsIgnoreCase(existing)) {
                    taken = true;
                    break;
                }
            }
            if (!taken) return name;
        }
        return "Resident" + random.nextInt(1000, 10000);
    }

    /** Offline UUID, same derivation vanilla uses for offline players. */
    static UUID offlineUuid(String name) {
        try {
            Object nameAndId = ServerCapture.callStatic(
                    "net.minecraft.server.players.NameAndId", "createOffline",
                    new Class<?>[]{String.class}, name);
            Object id = ServerCapture.callNoArg(nameAndId, "id");
            if (id instanceof UUID) return (UUID) id;
        } catch (Throwable ignored) {
            // Fall through to the local derivation.
        }
        return UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }
}
