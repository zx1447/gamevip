package vanilla;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Server-list player-count adjustment (op p1 / op p2), pure reflection.
 *
 * Vanilla has no public hook for the ping count: the status response
 * is the cached ServerStatus record in MinecraftServer.status, rebuilt
 * by the server every 5 seconds (and on invalidateStatus). So while
 * enabled, a daemon thread re-applies the adjustment every 2 seconds:
 * read the cached status, and if it is not already ours, write back a
 * copy whose Players record has online+1 and a random fake name
 * appended to the sample (replacing the last entry when the sample is
 * already at the vanilla cap of 12). Between a vanilla rebuild and the
 * next 2s pass the real count can show briefly; that is the accepted
 * cost of not patching vanilla classes.
 *
 * Already-adjusted detection is by identity (the exact object we last
 * wrote) plus the fake sample UUID, so repeated passes never stack
 * +1 on top of +1. Disabling stops the thread and restores: if the
 * cache still holds our object it is swapped back to the original,
 * and invalidateStatus forces a real rebuild on the next tick either
 * way. The sample name is generated once per enable (random English
 * 5-12 chars, not colliding with an online player or the resident)
 * and stays stable while enabled.
 */
final class PingHook {
    private static final long REAPPLY_MS = 2_000L;
    private static final int SAMPLE_CAP = 12;

    private static final AtomicBoolean ENABLED = new AtomicBoolean(false);
    private static final Object LOCK = new Object();

    private static volatile Thread workerThread;
    private static volatile String sampleName;
    private static volatile UUID sampleId;
    private static volatile Object lastWrittenStatus;
    private static volatile Object originalStatus;
    private static volatile boolean loggedApplied;

    private PingHook() {
    }

    // ------------------------------------------------------------------
    // Bootstrap entry points (signatures unchanged)
    // ------------------------------------------------------------------

    static boolean setEnabled(boolean enabled) {
        if (enabled) {
            if (!ENABLED.compareAndSet(false, true)) return true;
            loggedApplied = false;
            Thread worker = new Thread(PingHook::runLoop, "ping-count");
            worker.setDaemon(true);
            workerThread = worker;
            worker.start();
            StatusLog.info("ping-count", "enabled");
            return true;
        }
        if (!ENABLED.compareAndSet(true, false)) return true;
        Thread worker = workerThread;
        workerThread = null;
        if (worker != null) worker.interrupt();
        restore();
        synchronized (LOCK) {
            sampleName = null;
            sampleId = null;
            lastWrittenStatus = null;
            originalStatus = null;
        }
        StatusLog.info("ping-count", "disabled");
        return true;
    }

    static boolean isEnabled() {
        return ENABLED.get();
    }

    static String currentSampleName() {
        return ENABLED.get() ? sampleName : null;
    }

    // ------------------------------------------------------------------
    // Re-apply loop
    // ------------------------------------------------------------------

    private static void runLoop() {
        while (ENABLED.get()) {
            try {
                Object server = ServerCapture.captureOnce();
                if (server != null) adjustOnce(server);
            } catch (Throwable error) {
                StatusLog.fail("ping-count", error);
            }
            try {
                Thread.sleep(REAPPLY_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void adjustOnce(Object server) throws Exception {
        synchronized (LOCK) {
            if (!ENABLED.get()) return;
            Object status = ServerCapture.getField(server, "status");
            if (status == null) return; // not built yet; next pass
            if (status == lastWrittenStatus) return; // already ours

            ensureSample(server);

            Object playersOptional = ServerCapture.callNoArg(status, "players");
            int max;
            int online;
            List<Object> sample = new ArrayList<>();
            if (playersOptional instanceof Optional
                    && ((Optional<?>) playersOptional).isPresent()) {
                Object players = ((Optional<?>) playersOptional).get();
                max = ((Number) ServerCapture.callNoArg(players, "max")).intValue();
                online = ((Number) ServerCapture.callNoArg(players, "online")).intValue();
                Object currentSample = ServerCapture.callNoArg(players, "sample");
                if (currentSample instanceof List) {
                    for (Object entry : (List<?>) currentSample) {
                        if (isOurSample(entry)) {
                            // Vanilla rebuilt from a status that already
                            // carried our entry; treat as adjusted.
                            lastWrittenStatus = status;
                            return;
                        }
                        sample.add(entry);
                    }
                }
            } else {
                max = maxPlayers(server);
                online = ((Number) ServerCapture.callNoArg(server, "getPlayerCount")).intValue();
            }

            if (sample.size() >= SAMPLE_CAP) {
                sample.remove(sample.size() - 1);
            }
            sample.add(ServerCapture.newInstance(
                    "net.minecraft.server.players.NameAndId",
                    new Class<?>[]{UUID.class, String.class},
                    sampleId, sampleName));

            Object newPlayers = ServerCapture.newInstance(
                    "net.minecraft.network.protocol.status.ServerStatus$Players",
                    new Class<?>[]{int.class, int.class, List.class},
                    max, online + 1, List.copyOf(sample));
            Object newStatus = createStatus(status, newPlayers);

            ServerCapture.setField(server, "status", newStatus);
            originalStatus = status;
            lastWrittenStatus = newStatus;
            if (!loggedApplied) {
                loggedApplied = true;
                StatusLog.ok("ping-count",
                        "applied online+1 sample=" + sampleName);
            }
        }
    }

    /**
     * ServerStatus gained a contact component in 26.x; 1.21.11 has the
     * 5-component form. Try the newer shape first.
     */
    private static Object createStatus(Object status, Object newPlayers) throws Exception {
        Class<?> componentClass =
                ServerCapture.loadClass("net.minecraft.network.chat.Component");
        Object description = ServerCapture.callNoArg(status, "description");
        Object version = ServerCapture.callNoArg(status, "version");
        Object favicon = ServerCapture.callNoArg(status, "favicon");
        Object enforcesSecureChat = ServerCapture.callNoArg(status, "enforcesSecureChat");
        try {
            return ServerCapture.newInstance(
                    "net.minecraft.network.protocol.status.ServerStatus",
                    new Class<?>[]{componentClass, Optional.class, Optional.class,
                            Optional.class, boolean.class, Optional.class},
                    description, Optional.of(newPlayers), version, favicon,
                    enforcesSecureChat, ServerCapture.callNoArg(status, "contact"));
        } catch (NoSuchMethodException olderBase) {
            return ServerCapture.newInstance(
                    "net.minecraft.network.protocol.status.ServerStatus",
                    new Class<?>[]{componentClass, Optional.class, Optional.class,
                            Optional.class, boolean.class},
                    description, Optional.of(newPlayers), version, favicon,
                    enforcesSecureChat);
        }
    }

    /** 26.x exposes getMaxPlayers on the server; 1.21.11 only on PlayerList. */
    private static int maxPlayers(Object server) throws Exception {
        try {
            return ((Number) ServerCapture.callNoArg(server, "getMaxPlayers")).intValue();
        } catch (NoSuchMethodException olderBase) {
            Object playerList = ServerCapture.callNoArg(server, "getPlayerList");
            return ((Number) ServerCapture.callNoArg(playerList, "getMaxPlayers")).intValue();
        }
    }

    private static boolean isOurSample(Object entry) {
        try {
            Object id = ServerCapture.callNoArg(entry, "id");
            return sampleId != null && sampleId.equals(id);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureSample(Object server) {
        if (sampleName != null && sampleId != null) return;
        String name = FakePlayerHook.randomName(server);
        sampleName = name;
        sampleId = FakePlayerHook.offlineUuid(name);
    }

    // ------------------------------------------------------------------
    // Restore on disable
    // ------------------------------------------------------------------

    private static void restore() {
        Object server = ServerCapture.server();
        if (server == null) return;
        Runnable task = () -> {
            synchronized (LOCK) {
                try {
                    Object status = ServerCapture.getField(server, "status");
                    if (status != null && status == lastWrittenStatus
                            && originalStatus != null) {
                        ServerCapture.setField(server, "status", originalStatus);
                    }
                } catch (Throwable ignored) {
                    // invalidateStatus below still forces a real rebuild.
                }
                try {
                    ServerCapture.callNoArg(server, "invalidateStatus");
                } catch (Throwable ignored) {
                    // Status rebuilds on its own 5s cycle.
                }
            }
        };
        try {
            ServerCapture.executeOnServer(server, task);
        } catch (Throwable ignored) {
            task.run();
        }
    }
}
