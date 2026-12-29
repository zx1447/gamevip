package vanilla;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Manual package swap for the vanilla server jar itself.
 *
 * op ti: downloads the newest official release server jar that runs on
 * the current Java version (on Java 21 that is 1.21.11, not the
 * Java-25-only 26.x line), verifies its SHA-1 and size against the
 * Mojang manifest, backs the current jar up as &lt;current-name&gt;.bak.jar
 * under the runtime folder (/tmp/.mcchajian, server folder as
 * fallback), leaves a restore-guard helper jar
 * (&lt;current-name&gt;-helper.jar) next to the server jar, and replaces
 * the current jar file itself with the official one. After the next
 * restart the server is pure official and this loader no longer starts.
 *
 * op hyuan: restores the backup over the current jar file and removes
 * the helper jar and marker. In the same session this is handled by the
 * console switch in Bootstrap; after a restart it is handled by the
 * helper jar when that jar is the one being launched (see RestoreGuard).
 *
 * Either way the running JVM is untouched; the change takes effect on
 * the next restart. Every stage and failure is appended to
 * logs/package-swap.log in the server folder (visible in the panel
 * file manager) as well as the quiet log, so a failed swap is never
 * silent. Downloads retry with backoff, honour the https_proxy /
 * http_proxy environment (Java ignores it by default), fall back from
 * piston-meta to the launchermeta mirror, and finally to a pinned
 * official 1.21.11 jar when no manifest is reachable.
 */
final class PackageSwapHook {
    private static final String[] MANIFEST_URLS = {
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
            "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json",
    };
    // Pinned official 1.21.11 (newest Java-21 release), used only when
    // every manifest is unreachable. Verified against the manifest:
    // size 56327581, sha1 below.
    private static final String[] PINNED_OFFICIAL = {
            "1.21.11",
            "https://piston-data.mojang.com/v1/objects/"
                    + "64bb6d763bed0a9f1d632ec347938594144943ed/server.jar",
            "64bb6d763bed0a9f1d632ec347938594144943ed",
            "56327581",
    };
    private static final long MAX_JAR_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
    private static final int MAX_VERSION_BYTES = 4 * 1024 * 1024;
    private static final int ATTEMPTS = 3;
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 120_000;

    private PackageSwapHook() {
    }

    static void replaceWithOfficialAsync() {
        Thread worker = new Thread(() -> {
            try {
                String version = replaceWithOfficial();
                StatusLog.ok("package-swap", "official staged: " + version);
            } catch (Throwable error) {
                StatusLog.fail("package-swap", error);
            }
        }, "server-package-swap");
        worker.setDaemon(true);
        worker.start();
    }

    static void restoreBackupAsync() {
        Thread worker = new Thread(() -> {
            try {
                restoreBackup();
                StatusLog.ok("package-swap", "backup restored");
            } catch (Throwable error) {
                StatusLog.fail("package-swap", error);
            }
        }, "server-package-swap");
        worker.setDaemon(true);
        worker.start();
    }

    // Backup lives in the runtime folder under /tmp, following the
    // current jar's actual file name; the server folder is the fallback
    // when /tmp cannot hold it.
    static Path backupPath(Path own) {
        return RuntimePaths.base().resolve(stem(own) + ".bak.jar").toAbsolutePath();
    }

    private static Path fallbackBackupPath(Path own) {
        return own.resolveSibling(stem(own) + ".bak.jar");
    }

    static Path guardJarPath(Path ownJar) {
        return ownJar.resolveSibling(stem(ownJar) + "-helper.jar");
    }

    static Path guardMarkerPath(Path own) {
        return backupPath(own).resolveSibling(stem(own) + ".marker");
    }

    private static String stem(Path jar) {
        String name = jar.getFileName().toString();
        return name.toLowerCase().endsWith(".jar")
                ? name.substring(0, name.length() - 4) : name;
    }

    /** Downloads the official jar and swaps it in; returns its version id. */
    static String replaceWithOfficial() throws Exception {
        String stage = "locate-own-jar";
        Path own = null;
        Path staged = null;
        boolean helperInstalled = false;
        try {
            own = ownJar();
            swapLog("ti start own=" + own + " size=" + Files.size(own)
                    + " java=" + System.getProperty("java.version"));
            stage = "find-official-release";
            String[] release = latestOfficialServer(); // [version, url, sha1, size]
            swapLog("ti official version=" + release[0] + " size=" + release[3]
                    + " url=" + release[1]);
            // Stage next to the server jar: same filesystem, so the
            // final swap is a rename, not another 56 MB copy.
            staged = own.resolveSibling("." + stem(own) + ".official-staged.tmp");
            stage = "download-official";
            downloadWithRetry(release[1], staged);
            stage = "verify-official";
            long expectedSize = Long.parseLong(release[3]);
            if (expectedSize > 0 && Files.size(staged) != expectedSize) {
                throw new IllegalStateException("official jar size mismatch: got "
                        + Files.size(staged) + " expected " + expectedSize);
            }
            String actualSha1 = sha1(staged);
            if (!release[2].equalsIgnoreCase(actualSha1)) {
                throw new IllegalStateException("official jar sha1 mismatch: got "
                        + actualSha1 + " expected " + release[2]);
            }
            verifyOfficialJar(staged);
            swapLog("ti download verified bytes=" + Files.size(staged));
            // Back up the current jar before touching it, then leave the
            // restore guard behind, and only then swap the official jar
            // in, so any failure before the swap leaves the current jar
            // exactly as it was.
            stage = "backup-own-jar";
            Path backup = backupOwnJar(own);
            swapLog("ti backup=" + backup + " bytes=" + Files.size(backup));
            stage = "install-restore-guard";
            installRestoreGuard(own, backup);
            helperInstalled = true;
            stage = "swap-in-official";
            moveOver(staged, own);
            staged = null;
            swapLog("ti done official " + release[0] + " now at " + own
                    + " bytes=" + Files.size(own) + " restart to apply");
            return release[0];
        } catch (Exception error) {
            swapLog("ti FAILED stage=" + stage + " error=" + describe(error));
            if (helperInstalled && own != null) {
                // The swap did not complete; the guard must not linger.
                try { Files.deleteIfExists(guardJarPath(own)); } catch (Exception ignored) { }
                try { Files.deleteIfExists(guardMarkerPath(own)); } catch (Exception ignored) { }
            }
            if (staged != null) {
                try { Files.deleteIfExists(staged); } catch (Exception ignored) { }
            }
            throw new IllegalStateException("stage=" + stage + " " + error.getMessage(), error);
        }
    }

    /** Restores the backed-up jar over the current jar file. */
    static void restoreBackup() throws Exception {
        Path own = ownJar();
        Path backup = backupPath(own);
        if (!Files.isRegularFile(backup)) {
            backup = fallbackBackupPath(own);
        }
        if (!Files.isRegularFile(backup)) {
            swapLog("hyuan FAILED no backup jar found own=" + own);
            throw new IllegalStateException("no backup jar found");
        }
        try {
            verifyOwnJar(backup);
            moveOver(backup, own);
            // Restored before restart: the guard is no longer needed.
            Files.deleteIfExists(guardJarPath(own));
            Files.deleteIfExists(guardMarkerPath(own));
            swapLog("hyuan done restored " + backup + " over " + own
                    + " bytes=" + Files.size(own) + " restart to apply");
        } catch (Exception error) {
            swapLog("hyuan FAILED error=" + describe(error));
            throw error;
        }
    }

    private static Path backupOwnJar(Path own) throws Exception {
        Path backup = backupPath(own);
        try {
            Files.createDirectories(backup.getParent());
            Files.copy(own, backup, StandardCopyOption.REPLACE_EXISTING);
            return backup;
        } catch (Exception tmpFailed) {
            swapLog("ti backup to " + backup + " failed (" + describe(tmpFailed)
                    + "), falling back to server folder");
            Path fallback = fallbackBackupPath(own);
            Files.copy(own, fallback, StandardCopyOption.REPLACE_EXISTING);
            return fallback;
        }
    }

    /**
     * Packs the RestoreGuard class (compiled into this jar) plus a small
     * properties file with the backup/target paths into a stand-alone
     * helper jar next to the server jar. Generated at runtime, only by a
     * manual swap; the build does not need to produce it.
     */
    private static void installRestoreGuard(Path own, Path backup) throws Exception {
        byte[] guardClass;
        try (InputStream in = PackageSwapHook.class
                .getResourceAsStream("/vanilla/RestoreGuard.class")) {
            if (in == null) throw new IllegalStateException("guard class missing");
            guardClass = readAll(in, 1024 * 1024);
        }
        String manifest = "Manifest-Version: 1.0\n"
                + "Main-Class: vanilla.RestoreGuard\n";
        String props = "backup=" + backup.toAbsolutePath() + "\n"
                + "target=" + own.toAbsolutePath() + "\n"
                + "marker=" + guardMarkerPath(own).toAbsolutePath() + "\n";
        Path guard = guardJarPath(own);
        Path temp = guard.resolveSibling(guard.getFileName().toString() + ".swap-tmp");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write(manifest.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("restore-guard.properties"));
            out.write(props.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("vanilla/RestoreGuard.class"));
            out.write(guardClass);
            out.closeEntry();
        }
        moveOver(temp, guard);
        Files.deleteIfExists(temp);
        Files.createDirectories(guardMarkerPath(own).getParent());
        Files.write(guardMarkerPath(own),
                ("guard=" + guard.toAbsolutePath() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void moveOver(Path source, Path target) throws Exception {
        if (source.toAbsolutePath().getParent() != null
                && source.toAbsolutePath().getParent()
                        .equals(target.toAbsolutePath().getParent())) {
            // Same directory: rename straight over the target.
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (Exception atomicFailed) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
        }
        Path temp = target.resolveSibling(target.getFileName().toString() + ".swap-tmp");
        Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception atomicFailed) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * The jar file the operator actually launches - the outer bundler
     * jar, never the inner jar the bundler extracted under versions/.
     * Lookup order:
     *   1. server.jar in the working directory (the panel layout);
     *   2. a bundler jar on java.class.path (the -jar entry; under the
     *      bundler the classpath does not contain the extracted inner
     *      jar, and the code source points at that inner jar, so the
     *      code source is only a last resort);
     *   3. any bundler jar in the working directory that carries our
     *      Bootstrap in its inner jar;
     *   4. the code source (plain non-bundler layouts).
     */
    private static Path ownJar() throws Exception {
        Path cwdJar = Paths.get("server.jar").toAbsolutePath();
        if (Files.isRegularFile(cwdJar) && isBundlerJar(cwdJar)) {
            return cwdJar;
        }
        String classPath = System.getProperty("java.class.path", "");
        for (String entry : classPath.split(java.io.File.pathSeparator)) {
            if (entry.trim().isEmpty()) continue;
            Path path = Paths.get(entry.trim());
            if (Files.isRegularFile(path) && isBundlerJar(path)) {
                return path.toAbsolutePath();
            }
        }
        Path cwd = Paths.get("").toAbsolutePath();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cwd, "*.jar")) {
            for (Path candidate : stream) {
                if (Files.isRegularFile(candidate) && isBundlerJar(candidate)
                        && carriesBootstrap(candidate)) {
                    return candidate.toAbsolutePath();
                }
            }
        } catch (Exception ignored) {
            // Fall through to the code source below.
        }
        java.security.CodeSource source =
                Bootstrap.class.getProtectionDomain().getCodeSource();
        if (source != null && source.getLocation() != null) {
            Path path = Paths.get(source.getLocation().toURI());
            if (Files.isRegularFile(path)) return path.toAbsolutePath();
        }
        throw new IllegalStateException("current server jar not found (cwd=" + cwd
                + " classpath=" + classPath + ")");
    }

    private static boolean isBundlerJar(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry("net/minecraft/bundler/Main.class") != null
                    || zip.getEntry("META-INF/main-class") != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean carriesBootstrap(Path jar) {
        try {
            verifyOwnJar(jar);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Official jar: bundler layout, or a plain server jar layout. */
    private static void verifyOfficialJar(Path jar) throws Exception {
        long size = Files.size(jar);
        if (size < 1_000_000L || size > MAX_JAR_BYTES) {
            throw new IllegalStateException("jar size out of range");
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            boolean bundler = zip.getEntry("net/minecraft/bundler/Main.class") != null;
            boolean plain = zip.getEntry("net/minecraft/server/Main.class") != null;
            if (!bundler && !plain) {
                throw new IllegalStateException("not an official server jar");
            }
        }
    }

    private static void verifyOwnJar(Path jar) throws Exception {
        long size = Files.size(jar);
        if (size < 10_000L || size > MAX_JAR_BYTES) {
            throw new IllegalStateException("backup jar size out of range");
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            if (zip.getEntry("vanilla/Bootstrap.class") != null) return;
            // Bundler layout: our classes sit in the inner version jar.
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("META-INF/versions/") || !name.endsWith(".jar")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry);
                     java.util.zip.ZipInputStream inner =
                             new java.util.zip.ZipInputStream(in)) {
                    ZipEntry innerEntry;
                    while ((innerEntry = inner.getNextEntry()) != null) {
                        if ("vanilla/Bootstrap.class".equals(innerEntry.getName())) return;
                    }
                }
            }
            throw new IllegalStateException("backup is not this server jar");
        }
    }

    /**
     * Newest official release whose javaVersion fits the running JVM:
     * [version id, server jar url, sha1, size]. Manifest mirrors are
     * tried in order; when none answers, the pinned 1.21.11 official
     * jar is used so ti still works if only the manifest hosts are
     * unreachable.
     */
    private static String[] latestOfficialServer() throws Exception {
        int javaMajor = javaMajor();
        Exception lastError = null;
        for (String manifestUrl : MANIFEST_URLS) {
            try {
                String manifest = fetchTextWithRetry(manifestUrl, MAX_MANIFEST_BYTES);
                List<String[]> releases = releaseEntries(manifest);
                int checked = 0;
                for (String[] entry : releases) {
                    if (++checked > 16) break;
                    String versionJson = fetchTextWithRetry(entry[1], MAX_VERSION_BYTES);
                    int required = requiredJavaMajor(versionJson);
                    if (required > javaMajor) {
                        swapLog("ti skip " + entry[0] + " (needs Java " + required
                                + ", running " + javaMajor + ")");
                        continue;
                    }
                    String[] server = serverDownload(versionJson);
                    if (server != null) {
                        return new String[]{entry[0], server[0], server[1], server[2]};
                    }
                }
                throw new IllegalStateException(
                        "no official release fits Java " + javaMajor);
            } catch (Exception error) {
                lastError = error;
                swapLog("ti manifest " + manifestUrl + " failed: " + describe(error));
            }
        }
        swapLog("ti falling back to pinned official " + PINNED_OFFICIAL[0]
                + (lastError == null ? "" : " (last error: " + describe(lastError) + ")"));
        return PINNED_OFFICIAL.clone();
    }

    private static int javaMajor() {
        String version = System.getProperty("java.version", "21");
        try {
            String[] parts = version.split("[^0-9]+");
            int first = Integer.parseInt(parts[0]);
            // Legacy 1.8 style.
            return first == 1 && parts.length > 1 ? Integer.parseInt(parts[1]) : first;
        } catch (Exception ignored) {
            return 21;
        }
    }

    /** Release entries [id, version-json url], newest first. */
    private static List<String[]> releaseEntries(String manifest) {
        List<String[]> out = new ArrayList<>();
        Matcher matcher = Pattern.compile(
                "\"id\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"type\"\\s*:\\s*\"release\""
                        + "\\s*,\\s*\"url\"\\s*:\\s*\"([^\"]+)\"").matcher(manifest);
        while (matcher.find()) {
            out.add(new String[]{matcher.group(1), matcher.group(2)});
        }
        return out;
    }

    private static int requiredJavaMajor(String versionJson) {
        Matcher matcher = Pattern.compile(
                "\"javaVersion\"\\s*:\\s*\\{[^}]*\"majorVersion\"\\s*:\\s*(\\d+)")
                .matcher(versionJson);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    /** [url, sha1, size] of downloads.server, or null when absent. */
    private static String[] serverDownload(String versionJson) {
        int downloads = versionJson.indexOf("\"downloads\"");
        int server = downloads < 0 ? -1 : versionJson.indexOf("\"server\"", downloads);
        if (server < 0) return null;
        int end = versionJson.indexOf('}', server);
        String block = versionJson.substring(server, end < 0 ? versionJson.length() : end);
        String sha1 = field(block, "\"sha1\"\\s*:\\s*\"([0-9a-fA-F]{40})\"");
        String size = field(block, "\"size\"\\s*:\\s*(\\d+)");
        String url = field(block, "\"url\"\\s*:\\s*\"([^\"]+)\"");
        if (sha1 == null || url == null) return null;
        return new String[]{url, sha1, size == null ? "0" : size};
    }

    private static String field(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String fetchTextWithRetry(String rawUrl, int maxBytes) throws Exception {
        Exception lastError = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                return fetchText(rawUrl, maxBytes);
            } catch (Exception error) {
                lastError = error;
                swapLog("ti fetch attempt " + attempt + "/" + ATTEMPTS + " "
                        + rawUrl + " failed: " + describe(error));
                backoff(attempt);
            }
        }
        throw lastError;
    }

    private static void downloadWithRetry(String rawUrl, Path target) throws Exception {
        Exception lastError = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                download(rawUrl, target);
                return;
            } catch (Exception error) {
                lastError = error;
                swapLog("ti download attempt " + attempt + "/" + ATTEMPTS
                        + " failed: " + describe(error));
                try { Files.deleteIfExists(target); } catch (Exception ignored) { }
                backoff(attempt);
            }
        }
        throw lastError;
    }

    private static void backoff(int attempt) {
        if (attempt >= ATTEMPTS) return;
        try {
            Thread.sleep(attempt * 5_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String fetchText(String rawUrl, int maxBytes) throws Exception {
        HttpURLConnection conn = open(rawUrl);
        try (InputStream in = conn.getInputStream()) {
            return new String(readAll(in, maxBytes), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    private static void download(String rawUrl, Path target) throws Exception {
        HttpURLConnection conn = open(rawUrl);
        try (InputStream in = conn.getInputStream();
             OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_JAR_BYTES) {
                    throw new IllegalStateException("download too large");
                }
                out.write(buffer, 0, read);
            }
            if (total == 0) throw new IllegalStateException("download empty");
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(String rawUrl) throws Exception {
        URL url = new URL(rawUrl);
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = (HttpURLConnection) openProxiedConnection(url);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "server-runtime");
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null) break;
                url = new URL(url, location);
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new IllegalStateException("download HTTP " + code + " for " + url);
            }
            return conn;
        }
        throw new IllegalStateException("too many redirects for " + rawUrl);
    }

    /**
     * Java ignores the https_proxy/http_proxy environment variables that
     * many hosts set for egress; honour them (and the https.proxyHost
     * system properties) so ti works behind such a proxy too. Proxy
     * credentials are never logged.
     */
    static java.net.URLConnection openProxiedConnection(URL url) throws Exception {
        Proxy proxy = proxyFor(url);
        return proxy == null ? url.openConnection() : url.openConnection(proxy);
    }

    private static Proxy proxyFor(URL url) {
        String scheme = url.getProtocol();
        String host = System.getProperty(scheme + ".proxyHost");
        String port = System.getProperty(scheme + ".proxyPort");
        String user = System.getProperty(scheme + ".proxyUser");
        String password = System.getProperty(scheme + ".proxyPassword");
        if (host == null || host.isEmpty()) {
            String env = firstEnv(scheme + "_proxy", scheme.toUpperCase() + "_PROXY",
                    "all_proxy", "ALL_PROXY");
            if (env == null) return null;
            try {
                URI uri = URI.create(env.contains("://") ? env : "http://" + env);
                host = uri.getHost();
                port = uri.getPort() > 0 ? String.valueOf(uri.getPort()) : "3128";
                String userInfo = uri.getUserInfo();
                if (userInfo != null) {
                    int colon = userInfo.indexOf(':');
                    user = colon >= 0 ? userInfo.substring(0, colon) : userInfo;
                    password = colon >= 0 ? userInfo.substring(colon + 1) : "";
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        if (host == null || host.isEmpty()) return null;
        int proxyPort;
        try {
            proxyPort = Integer.parseInt(port);
        } catch (Exception ignored) {
            proxyPort = 3128;
        }
        if (user != null && !user.isEmpty()) {
            final String proxyUser = user;
            final char[] proxyPassword =
                    (password == null ? "" : password).toCharArray();
            // HTTPS tunnel auth is disabled by default since JDK 8u111.
            System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
            Authenticator.setDefault(new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    if (getRequestorType() == RequestorType.PROXY) {
                        return new PasswordAuthentication(proxyUser, proxyPassword);
                    }
                    return null;
                }
            });
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, proxyPort));
    }

    private static String firstEnv(String... names) {
        for (String name : names) {
            String value = System.getenv(name);
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return null;
    }

    private static byte[] readAll(InputStream in, long maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) throw new IllegalStateException("download too large");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String sha1(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    // ------------------------------------------------------------------
    // Operator-visible swap log: logs/package-swap.log in the server
    // folder, so the panel file manager shows exactly why a swap failed.
    // ------------------------------------------------------------------

    private static void swapLog(String line) {
        // Diagnostics off: swap outcomes/failures never reach the
        // console; full detail stays in logs/package-swap.log (and
        // logs/service.log via StatusLog below).
        try {
            Path log = Paths.get("logs", "package-swap.log");
            Files.createDirectories(log.getParent());
            Files.write(log, (Instant.now() + " " + line + "\n")
                            .getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // Logging must never break the swap itself.
        }
        StatusLog.info("package-swap", line);
    }

    private static String describe(Throwable error) {
        StringBuilder out = new StringBuilder();
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (out.length() > 0) out.append(" <- ");
            out.append(current.getClass().getSimpleName());
            if (current.getMessage() != null && !current.getMessage().isEmpty()) {
                out.append(": ").append(current.getMessage());
            }
            if (current.getCause() == current) break;
        }
        return out.toString();
    }
}
