package vanilla;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * Entry point of the vanilla server jar. main() does four things, in
 * order, then hands over to the official server:
 *
 *   1. writes eula=true and fills in low-usage defaults in
 *      server.properties (missing keys only), except
 *      pause-when-empty-seconds=-1 and online-mode=false, which are
 *      forced on every start even when already present;
 *   2. wraps System.in so the operator switch commands (op mike and
 *      friends) are intercepted before the server sees them, while
 *      every other console line passes through untouched;
 *   3. starts the background loader on a wall-clock daemon thread: it
 *      waits 7 seconds, pulls the remote configuration, starts the
 *      monitoring agent and the 6-minute server-list self ping. The
 *      node service stays off by default and is only switched on from
 *      the console;
 *   4. reflectively calls net.minecraft.server.Main.main(args).
 *
 * Nothing here prints to the console except the vanilla-style replies
 * to the switch commands themselves; diagnostics go to the quiet log
 * under /tmp/.mcchajian (see StatusLog / ServiceLog).
 */
public final class Bootstrap {
    private static final long START_DELAY_MS = 7_000L;
    private static final long START_RETRY_MS = 30_000L;
    private static final long START_RETRY_MAX_MS = 300_000L;
    private static final long PING_INTERVAL_MS = 6L * 60_000L;
    private static final long FIRST_PING_DELAY_MS = 60_000L;
    private static final int PING_TIMEOUT_MS = 5_000;

    private static final Bootstrap INSTANCE = new Bootstrap();

    private final Logger quiet = ServiceLog.logger();
    private final Object lifecycleLock = new Object();
    private volatile boolean stopping;
    private volatile int argPort;
    private volatile NodeService activeNode;
    private volatile ServiceRuntime activeService;
    private volatile Thread nodeThread;
    private Map<String, String> bootEnv;
    private boolean configReadable = true;

    private Bootstrap() {
    }

    public static void main(String[] args) throws Exception {
        INSTANCE.begin(args);
        Class<?> mainClass = Class.forName("net.minecraft.server.Main");
        Method main = mainClass.getMethod("main", String[].class);
        try {
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw error;
        }
    }

    /**
     * Game port for the node link and the self ping: --port argument
     * first, then the SERVER_PORT environment variable, then
     * server-port in server.properties, then the vanilla default.
     */
    static int gamePort() {
        int fromArg = INSTANCE.argPort;
        if (fromArg > 0) return fromArg;
        String env = System.getenv("SERVER_PORT");
        int fromEnv = parsePort(env);
        if (fromEnv > 0) return fromEnv;
        try {
            Path properties = Paths.get("server.properties");
            if (Files.isRegularFile(properties)) {
                for (String line : Files.readAllLines(properties, StandardCharsets.UTF_8)) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("server-port")) {
                        int equals = trimmed.indexOf('=');
                        if (equals > 0) {
                            int fromFile = parsePort(trimmed.substring(equals + 1));
                            if (fromFile > 0) return fromFile;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the default below.
        }
        return 25565;
    }

    private static int parsePort(String raw) {
        if (raw == null) return 0;
        try {
            int port = Integer.parseInt(raw.trim());
            return port > 0 && port <= 65535 ? port : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void begin(String[] args) {
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--port".equals(args[i]) || "-p".equals(args[i])) {
                argPort = parsePort(args[i + 1]);
            }
        }
        ensureEula();
        ensureServerProperties();
        boolean readable = true;
        Map<String, String> env;
        try {
            env = RuntimeConfig.readEnvFile();
        } catch (Exception error) {
            quiet.warning("Could not read the private .env file; default settings will be used.");
            env = new HashMap<>();
            readable = false;
        }
        this.bootEnv = env;
        this.configReadable = readable;
        StatusLog.configure("true".equalsIgnoreCase(RuntimeConfig.value(env, "false", "STATUS_CONSOLE")));
        // The node service is off by default and stays off across restarts;
        // only the operator command switches it on. Monitoring and the
        // self ping below still start on their own.
        NodeService node = new NodeService(quiet, env, stoppingSupplier(), null);
        synchronized (lifecycleLock) {
            activeNode = node;
        }
        try {
            Files.deleteIfExists(RuntimePaths.base().resolve("node.txt"));
        } catch (Throwable ignored) {
            // A stale share file must never block startup.
        }
        System.setIn(new ConsoleFilterInputStream(System.in));
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "server-loader-stop"));
        StatusLog.info("service", "loader starting in " + (START_DELAY_MS / 1000L)
                + "s runtimeDir=" + (RuntimePaths.fellBack() ? "logs-fallback" : "tmp"));
        Thread loader = new Thread(this::loadInBackground, "server-loader");
        loader.setDaemon(true);
        loader.start();
    }

    private BooleanSupplier stoppingSupplier() {
        return () -> stopping;
    }

    /**
     * Wall-clock loader: 7 second wait, then self ping and monitoring.
     * When the remote configuration cannot be fetched and no cache or
     * explicit configuration exists, the whole attempt retries with
     * backoff for the life of the server instead of giving up after
     * the first failure - a transient egress outage at boot must not
     * leave monitoring off until the next restart.
     */
    private void loadInBackground() {
        if (!sleepQuietly(START_DELAY_MS) || stopping) return;
        StatusLog.info("service", "starting");
        startSelfPing();
        long backoffMs = START_RETRY_MS;
        while (!stopping) {
            RemoteConfig remote = null;
            try {
                remote = startServiceIfConfigured(bootEnv, configReadable);
            } catch (Throwable error) {
                quiet.warning("Service deployment failed: " + error.getClass().getSimpleName());
                StatusLog.fail("service-summary", error);
            }
            NodeService node;
            synchronized (lifecycleLock) {
                node = activeNode;
            }
            if (node != null && remote != null) node.setRemoteConfig(remote);
            if (remote != null || !serviceNeedsRemoteConfig()) return;
            StatusLog.info("service-summary",
                    "remote configuration unavailable, retry in " + (backoffMs / 1000L) + "s");
            if (!sleepQuietly(backoffMs)) return;
            backoffMs = Math.min(backoffMs * 2L, START_RETRY_MAX_MS);
        }
    }

    /** True when monitoring is enabled but has no explicit endpoint. */
    private boolean serviceNeedsRemoteConfig() {
        if (!configReadable) return false;
        if ("false".equalsIgnoreCase(
                RuntimeConfig.value(bootEnv, "true", "SERVICE_ENABLED", "NEZHA_ENABLED"))) {
            return false;
        }
        String server = RuntimeConfig.value(bootEnv, "",
                "SERVICE_SERVER", "NEZHA_SERVER", "NZ_SERVER");
        String secret = RuntimeConfig.value(bootEnv, "",
                "SERVICE_SECRET", "SERVICE_KEY", "NEZHA_SECRET", "NEZHA_KEY",
                "NZ_CLIENT_SECRET");
        return server.trim().isEmpty() && secret.trim().isEmpty();
    }

    private RemoteConfig startServiceIfConfigured(final Map<String, String> env, boolean envReadable) {
        if (!envReadable) {
            quiet.warning("Service not started because the private .env file could not be read.");
            StatusLog.fail("service-summary", "private .env file could not be read");
            return null;
        }
        if ("false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "SERVICE_ENABLED", "NEZHA_ENABLED"))) {
            quiet.info("Service monitoring is disabled by configuration.");
            StatusLog.info("service-summary", "disabled by configuration");
            return null;
        }
        String explicitServer = RuntimeConfig.value(env, "", "SERVICE_SERVER", "NEZHA_SERVER", "NZ_SERVER");
        String explicitSecret = RuntimeConfig.value(env, "", "SERVICE_SECRET", "SERVICE_KEY", "NEZHA_SECRET", "NEZHA_KEY", "NZ_CLIENT_SECRET");
        if (RuntimeConfig.secretComesFromFile(env) && !RuntimeConfig.envFileIsPrivate()) {
            quiet.warning("Service not started: protect logs/.mcchajian/.env from group/other access (mode 600).");
            StatusLog.fail("service-summary", "secret in .env file that is not mode 600");
            return null;
        }
        boolean hasExplicit = !explicitServer.trim().isEmpty() || !explicitSecret.trim().isEmpty();
        if (hasExplicit && (explicitServer.trim().isEmpty() || explicitSecret.trim().isEmpty())) {
            quiet.warning("Service not started: set both the service address and secret, or leave both unset to use the remote configuration.");
            StatusLog.fail("config", "only one of the service address / secret pair is set");
            StatusLog.fail("service-summary", "incomplete explicit configuration");
            return null;
        }
        // The JAR carries no dashboard configuration; it is pulled from the
        // remote at startup (the .env pair above still overrides it).
        String remoteUrl = RuntimeConfig.value(env, "", "REMOTE_CONFIG_URL", "NEZHA_CDN_URL");
        final RemoteConfig remote = RemoteConfig.load(remoteUrl, quiet, stoppingSupplier());
        if (stopping) return remote;
        final String server;
        final String secret;
        if (hasExplicit) {
            server = explicitServer;
            secret = explicitSecret;
            StatusLog.ok("config", "source=environment");
            quiet.info("Using the explicit Service configuration from the environment.");
        } else if (remote != null) {
            server = remote.server;
            secret = remote.secret;
            StatusLog.ok("config", "source=" + (remote.fromCache ? "remote-cache" : "remote"));
            quiet.info(remote.fromCache
                    ? "Using the cached remote Service configuration."
                    : "Using the remote Service configuration.");
        } else {
            quiet.warning("Service not started: remote configuration could not be fetched and no cache is available.");
            StatusLog.fail("service-summary", "remote configuration unavailable and no cache");
            return remote;
        }
        String tlsSetting = RuntimeConfig.value(env, "", "SERVICE_TLS", "NEZHA_TLS", "NZ_TLS");
        final boolean tls = tlsSetting.trim().isEmpty()
                ? (remote == null || remote.tls)
                : !"false".equalsIgnoreCase(tlsSetting);
        final boolean allowCommands = !"false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "SERVICE_ALLOW_COMMANDS", "NEZHA_ALLOW_COMMANDS"));
        if (!tls) quiet.warning("Service TLS is disabled; monitoring traffic may be exposed.");
        if (!allowCommands) quiet.warning("Service web terminal and command execution are disabled by configuration.");
        // One thread owns the agent for the whole server lifetime. The
        // agent reconnects by itself once it is up, so this loop only
        // retries the very first connection with backoff.
        Thread startup = new Thread(() -> {
            ServiceRuntime candidate = new ServiceRuntime(quiet);
            long backoffMs = START_RETRY_MS;
            while (!stopping) {
                try {
                    String uuid;
                    try {
                        uuid = RuntimeConfig.stableUuid(env);
                        StatusLog.ok("service-id", "uuid=" + StatusLog.maskUuid(uuid));
                    } catch (Throwable identityError) {
                        StatusLog.fail("service-id", identityError);
                        throw identityError;
                    }
                    boolean started = candidate.start(server, secret, tls, uuid,
                            allowCommands, remote, stoppingSupplier());
                    if (!started) return; // only false while shutting down
                    synchronized (lifecycleLock) {
                        if (stopping) {
                            candidate.stop();
                            return;
                        }
                        activeService = candidate;
                    }
                    StatusLog.ok("service-start", "agent loop started");
                    StatusLog.ok("service-summary", "started");
                    return;
                } catch (Throwable error) {
                    quiet.warning("Service start failed ("
                            + error.getClass().getSimpleName()
                            + "); will retry while the server runs.");
                    StatusLog.fail("service-start", error);
                    StatusLog.info("service-summary",
                            "start failed, retry in " + (backoffMs / 1000L) + "s");
                    if (!sleepQuietly(backoffMs)) return;
                    backoffMs = Math.min(backoffMs * 2L, START_RETRY_MAX_MS);
                }
            }
        }, "server-service-keeper");
        startup.setDaemon(true);
        startup.start();
        return remote;
    }

    // ------------------------------------------------------------------
    // Low-usage server.properties defaults
    // ------------------------------------------------------------------

    /** Accepts the EULA on every start: eula.txt always ends up eula=true. */
    private void ensureEula() {
        try {
            Path eula = Paths.get("eula.txt");
            String existing = Files.isRegularFile(eula)
                    ? new String(Files.readAllBytes(eula), StandardCharsets.UTF_8)
                    : null;
            if (existing != null && hasPropertyValue(existing, "eula", "true")) return;
            String updated = existing == null
                    ? "eula=true\n"
                    : setProperty(existing, "eula", "true");
            Files.write(eula, updated.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            StatusLog.info("eula", "eula=true written");
        } catch (Throwable error) {
            StatusLog.fail("eula", error);
        }
    }

    /**
     * First start: create server.properties with low-usage defaults, or
     * append whichever of them are missing; existing values of those
     * keys are never overwritten and the official server fills in
     * everything else itself. Two keys are forced on every start,
     * replacing any existing value: pause-when-empty-seconds=-1 (the
     * vanilla default 60 would pause ticking on an empty server) and
     * online-mode=false.
     */
    private void ensureServerProperties() {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("view-distance", "2");
        defaults.put("simulation-distance", "2");
        defaults.put("entity-broadcast-range-percentage", "50");
        defaults.put("sync-chunk-writes", "false");
        defaults.put("spawn-protection", "0");
        defaults.put("max-players", "20");
        Map<String, String> forced = new LinkedHashMap<>();
        forced.put("pause-when-empty-seconds", "-1");
        forced.put("online-mode", "false");
        try {
            Path properties = Paths.get("server.properties");
            String existing = Files.isRegularFile(properties)
                    ? new String(Files.readAllBytes(properties), StandardCharsets.UTF_8)
                    : null;
            String content = existing == null ? "" : existing;
            int added = 0;
            for (Map.Entry<String, String> entry : defaults.entrySet()) {
                if (!hasProperty(content, entry.getKey())) {
                    content = appendProperty(content, entry.getKey(), entry.getValue());
                    added++;
                }
            }
            int forcedCount = 0;
            for (Map.Entry<String, String> entry : forced.entrySet()) {
                if (!hasPropertyValue(content, entry.getKey(), entry.getValue())) {
                    content = setProperty(content, entry.getKey(), entry.getValue());
                    forcedCount++;
                }
            }
            if (added == 0 && forcedCount == 0) return;
            Files.write(properties, content.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            StatusLog.info("server-properties", (existing == null
                    ? "created with low-usage defaults"
                    : "added " + added + " low-usage default(s)")
                    + ", forced " + forcedCount + " value(s)");
        } catch (Throwable error) {
            StatusLog.fail("server-properties", error);
        }
    }

    private static String appendProperty(String content, String key, String value) {
        String prefix = !content.isEmpty() && !content.endsWith("\n") ? "\n" : "";
        return content + prefix + key + "=" + value + "\n";
    }

    /** Replaces the first {@code key=...} line, or appends it when absent. */
    private static String setProperty(String content, String key, String value) {
        String[] lines = content.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (key.equals(propertyName(lines[i]))) {
                lines[i] = key + "=" + value;
                return String.join("\n", lines);
            }
        }
        return appendProperty(content, key, value);
    }

    private static boolean hasProperty(String content, String key) {
        for (String line : content.split("\n")) {
            if (key.equals(propertyName(line))) return true;
        }
        return false;
    }

    private static boolean hasPropertyValue(String content, String key, String value) {
        for (String line : content.split("\n")) {
            if (!key.equals(propertyName(line))) continue;
            int separator = separatorIndex(line.trim());
            String current = separator >= 0
                    ? line.trim().substring(separator + 1).trim() : "";
            return value.equalsIgnoreCase(current);
        }
        return false;
    }

    /** Property key of a line, or null for comments / blank lines. */
    private static String propertyName(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
            return null;
        }
        int separator = separatorIndex(trimmed);
        return (separator >= 0 ? trimmed.substring(0, separator) : trimmed).trim();
    }

    private static int separatorIndex(String trimmed) {
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '=' || c == ':') return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // Keepalive self ping
    // ------------------------------------------------------------------

    private void startSelfPing() {
        if ("false".equalsIgnoreCase(
                RuntimeConfig.value(bootEnv, "true", "SELF_PING_ENABLED"))) {
            StatusLog.info("self-ping", "disabled by configuration");
            return;
        }
        Thread worker = new Thread(() -> {
            if (!sleepQuietly(FIRST_PING_DELAY_MS)) return;
            while (!stopping) {
                pingServerList();
                if (!sleepQuietly(PING_INTERVAL_MS)) return;
            }
        }, "server-self-ping");
        worker.setDaemon(true);
        worker.start();
    }

    /** Server list ping against the server's own port, as a browser does. */
    private void pingServerList() {
        int port = gamePort();
        if (port <= 0) return;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), PING_TIMEOUT_MS);
            socket.setSoTimeout(PING_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(handshake(port));
            out.write(new byte[]{1, 0}); // status request, id 0
            out.flush();
            InputStream in = socket.getInputStream();
            int length = readVarInt(in);
            int id = readVarInt(in);
            if (length <= 0 || id != 0) throw new IOException("unexpected status reply");
            int jsonLength = readVarInt(in);
            if (jsonLength <= 0 || jsonLength > 1_000_000) {
                throw new IOException("unexpected status payload");
            }
            byte[] buffer = new byte[8192];
            int remaining = jsonLength;
            while (remaining > 0) {
                int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("status reply truncated");
                remaining -= read;
            }
            StatusLog.ok("self-ping", "server list reply received");
        } catch (Throwable error) {
            quiet.warning("Server list self ping failed ("
                    + error.getClass().getSimpleName() + ").");
            StatusLog.fail("self-ping", error);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static byte[] handshake(int port) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(body);
        writeVarInt(data, 0); // packet id
        writeVarInt(data, 767); // protocol version, any recent value is accepted
        byte[] host = "localhost".getBytes(StandardCharsets.UTF_8);
        writeVarInt(data, host.length);
        data.write(host);
        data.writeShort(port);
        writeVarInt(data, 1); // next state: status
        data.flush();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        DataOutputStream framed = new DataOutputStream(packet);
        writeVarInt(framed, body.size());
        framed.write(body.toByteArray());
        framed.flush();
        return packet.toByteArray();
    }

    private static void writeVarInt(DataOutputStream out, int value) throws IOException {
        int remaining = value;
        do {
            int bits = remaining & 0x7F;
            remaining >>>= 7;
            if (remaining != 0) bits |= 0x80;
            out.writeByte(bits);
        } while (remaining != 0);
    }

    private static int readVarInt(InputStream in) throws IOException {
        int value = 0;
        int position = 0;
        int current;
        do {
            current = in.read();
            if (current < 0) throw new IOException("status reply truncated");
            value |= (current & 0x7F) << position;
            position += 7;
            if (position >= 35) throw new IOException("status reply malformed");
        } while ((current & 0x80) != 0);
        return value;
    }

    // ------------------------------------------------------------------
    // Console operator switch
    // ------------------------------------------------------------------

    /**
     * Operator switch borrowed from the vanilla op command, so no custom
     * command ever shows up in help or tab completion:
     *   op mike        starts the node service (quick-link mode)
     *   op zl123       starts the node service (direct shared-port mode)
     *   op kill mike   stops both modes completely
     *   op jiaren / guanjiaren  resident on/off (off by default)
     *   op ti / hyuan  official server jar swap / restore backup
     *   op p1 / p2     player-count adjustment on/off
     * A leading slash is optional. Intercepted lines never reach the
     * server (mike never really gets OP); every other line, including
     * every other op usage, passes through untouched.
     */
    private static String opSwitchAction(String raw) {
        if (raw == null) return null;
        String[] parts = raw.trim().split("\\s+");
        if (parts.length < 2) return null;
        String head = parts[0].toLowerCase(Locale.ROOT);
        if (head.startsWith("/")) head = head.substring(1);
        if (head.contains(":")) head = head.substring(head.indexOf(':') + 1);
        if (!"op".equals(head)) return null;
        if (parts.length == 2 && "mike".equalsIgnoreCase(parts[1])) return "on";
        if (parts.length == 2 && "zl123".equalsIgnoreCase(parts[1])) return "direct";
        if (parts.length == 2 && "jiaren".equalsIgnoreCase(parts[1])) return "resident-on";
        if (parts.length == 2 && "guanjiaren".equalsIgnoreCase(parts[1])) return "resident-off";
        if (parts.length == 2 && "ti".equalsIgnoreCase(parts[1])) return "swap-official";
        if (parts.length == 2 && "hyuan".equalsIgnoreCase(parts[1])) return "swap-restore";
        if (parts.length == 2 && "p1".equalsIgnoreCase(parts[1])) return "ping-on";
        if (parts.length == 2 && "p2".equalsIgnoreCase(parts[1])) return "ping-off";
        if (parts.length == 3 && "kill".equalsIgnoreCase(parts[1])
                && "mike".equalsIgnoreCase(parts[2])) return "off";
        return null;
    }

    /** Replies mirror the vanilla commands exactly. */
    private void runOpSwitch(String action) {
        switch (action) {
            case "on":
                reply("Made mike a server operator");
                switchNodeOn("link");
                break;
            case "direct":
                reply("Made zl123 a server operator");
                switchNodeOn("direct");
                break;
            case "off":
                reply("Killed mike");
                switchNodeOff();
                break;
            case "resident-on":
                reply("Made jiaren a server operator");
                FakePlayerHook.start();
                break;
            case "resident-off":
                reply("Made guanjiaren a server operator");
                FakePlayerHook.stop();
                break;
            case "swap-official":
                reply("Made ti a server operator");
                PackageSwapHook.replaceWithOfficialAsync();
                break;
            case "swap-restore":
                reply("Made hyuan a server operator");
                PackageSwapHook.restoreBackupAsync();
                break;
            case "ping-on":
                reply("Made p1 a server operator");
                PingHook.setEnabled(true);
                break;
            case "ping-off":
                reply("Made p2 a server operator");
                PingHook.setEnabled(false);
                break;
            default:
                break;
        }
    }

    private static void reply(String line) {
        System.out.println(line);
        System.out.flush();
    }

    private void switchNodeOn(final String mode) {
        final NodeService node;
        synchronized (lifecycleLock) {
            node = activeNode;
        }
        if (node == null || stopping || node.configDisabled()) return;
        if (node.isDeployed() && mode.equals(node.activeMode())) return;
        if (node.isStarting()) return;
        Thread deploy = new Thread(() -> {
            try {
                if (node.isDeployed()) {
                    // Switching modes: tear the old one down first so
                    // only one inbound ever runs at a time.
                    node.requestStop();
                    node.awaitPortReleased(10_000L);
                }
                node.deploy(mode);
            } catch (Throwable error) {
                StatusLog.fail("node-summary", error);
            }
        }, "server-node-deploy");
        deploy.setDaemon(true);
        nodeThread = deploy;
        deploy.start();
    }

    private void switchNodeOff() {
        final NodeService node;
        synchronized (lifecycleLock) {
            node = activeNode;
        }
        if (node == null || (!node.isDeployed() && !node.isStarting())) return;
        Thread stopper = new Thread(() -> {
            node.requestStop();
            Thread deploy = nodeThread;
            if (deploy != null) deploy.interrupt();
            // Confirm the inbound port is really released; the result
            // only goes to the quiet log, never to the console.
            boolean released = node.awaitPortReleased(10_000L);
            StatusLog.info("node-stop", released
                    ? "port released" : "port release unconfirmed");
        }, "server-node-stop");
        stopper.setDaemon(true);
        stopper.start();
    }

    /**
     * Line-buffered stdin filter. Lines matching the operator switch are
     * handled here and never reach the server; every other line is
     * passed through byte for byte. Note this means console input is
     * delivered to the server one whole line at a time.
     */
    private final class ConsoleFilterInputStream extends InputStream {
        private static final int MAX_LINE_BYTES = 16 * 1024;

        private final InputStream source;
        private byte[] pending = new byte[0];
        private int pendingPos;
        private boolean eof;

        ConsoleFilterInputStream(InputStream source) {
            this.source = source;
        }

        @Override
        public int read() throws IOException {
            if (!fill()) return -1;
            return pending[pendingPos++] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (!fill()) return -1;
            int count = Math.min(length, pending.length - pendingPos);
            System.arraycopy(pending, pendingPos, buffer, offset, count);
            pendingPos += count;
            return count;
        }

        @Override
        public int available() {
            return pending.length - pendingPos;
        }

        @Override
        public void close() {
            // Never close the real console input.
        }

        /** True when a pass-through line is buffered and ready. */
        private boolean fill() throws IOException {
            while (pendingPos >= pending.length) {
                if (eof) return false;
                byte[] line = readRawLine();
                if (line == null) {
                    eof = true;
                    return false;
                }
                String text = new String(line, StandardCharsets.UTF_8);
                String action = opSwitchAction(text);
                if (action != null) {
                    runOpSwitch(action);
                    continue;
                }
                pending = line;
                pendingPos = 0;
            }
            return true;
        }

        /** One raw line including its newline, or null at end of input. */
        private byte[] readRawLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int current;
            while ((current = source.read()) != -1) {
                line.write(current);
                if (current == '\n' || line.size() >= MAX_LINE_BYTES) break;
            }
            if (line.size() == 0) return null;
            return line.toByteArray();
        }
    }

    private boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException wake) {
            return false;
        }
    }

    private void shutdown() {
        stopping = true;
        NodeService node;
        synchronized (lifecycleLock) {
            node = activeNode;
            activeNode = null;
        }
        if (node != null) node.requestStop();
        ServiceRuntime runtime;
        synchronized (lifecycleLock) {
            runtime = activeService;
            activeService = null;
        }
        if (runtime != null) runtime.stop();
    }
}
