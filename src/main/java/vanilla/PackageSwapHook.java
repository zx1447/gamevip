package vanilla;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Manual package swap for the vanilla server jar itself.
 *
 * op ti: downloads the latest official release server jar from the
 * piston-meta version manifest, verifies its SHA-1 (and size) against
 * the manifest, backs the current jar up as &lt;current-name&gt;.bak.jar
 * under the runtime folder (/tmp/.mcchajian), leaves a restore-guard
 * helper jar (&lt;current-name&gt;-helper.jar) next to the server jar,
 * and replaces the current jar file (whatever its actual file name is)
 * with the official one. After the next restart the server is pure
 * official and this loader no longer starts.
 *
 * op hyuan: restores the backup over the current jar file and removes
 * the helper jar and marker. In the same session this is handled by the
 * console switch in Bootstrap; after a restart it is handled by the
 * helper jar when that jar is the one being launched (see RestoreGuard).
 *
 * Either way the running JVM is untouched; the change takes effect on
 * the next restart. Results go to the quiet log only.
 */
final class PackageSwapHook {
    private static final String MANIFEST_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final long MAX_JAR_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
    private static final int MAX_VERSION_BYTES = 4 * 1024 * 1024;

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
    // current jar's actual file name.
    static Path backupPath(Path own) {
        return RuntimePaths.base().resolve(stem(own) + ".bak.jar").toAbsolutePath();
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
        boolean helperInstalled = false;
        try {
            own = ownJar();
            stage = "find-official-release";
            String[] release = latestOfficialServer(); // [version, url, sha1, size]
            Path dir = RuntimePaths.base();
            Files.createDirectories(dir);
            Path staged = dir.resolve("official-staged.jar");
            stage = "download-official";
            download(release[1], staged);
            stage = "verify-official";
            long expectedSize = Long.parseLong(release[3]);
            if (expectedSize > 0 && Files.size(staged) != expectedSize) {
                Files.deleteIfExists(staged);
                throw new IllegalStateException("official jar size mismatch");
            }
            if (!release[2].equalsIgnoreCase(sha1(staged))) {
                Files.deleteIfExists(staged);
                throw new IllegalStateException("official jar sha1 mismatch");
            }
            verifyOfficialJar(staged);
            // Back up the current jar before touching it, then leave the
            // restore guard behind, and only then swap the official jar
            // in, so any failure before the swap leaves the current jar
            // exactly as it was.
            stage = "backup-own-jar";
            Path backup = backupPath(own);
            Files.createDirectories(backup.getParent());
            Files.copy(own, backup, StandardCopyOption.REPLACE_EXISTING);
            stage = "install-restore-guard";
            installRestoreGuard(own, backup);
            helperInstalled = true;
            stage = "swap-in-official";
            moveOver(staged, own);
            Files.deleteIfExists(staged);
            return release[0];
        } catch (Exception error) {
            if (helperInstalled && own != null) {
                // The swap did not complete; the guard must not linger.
                try { Files.deleteIfExists(guardJarPath(own)); } catch (Exception ignored) { }
                try { Files.deleteIfExists(guardMarkerPath(own)); } catch (Exception ignored) { }
            }
            throw new IllegalStateException("stage=" + stage + " " + error.getMessage(), error);
        }
    }

    /** Restores the backed-up jar over the current jar file. */
    static void restoreBackup() throws Exception {
        Path own = ownJar();
        Path backup = backupPath(own);
        if (!Files.isRegularFile(backup)) {
            throw new IllegalStateException("no backup jar found");
        }
        verifyOwnJar(backup);
        moveOver(backup, own);
        // Restored before restart: the guard is no longer needed.
        Files.deleteIfExists(guardJarPath(own));
        Files.deleteIfExists(guardMarkerPath(own));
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
     * The jar file the operator actually launches. Our classes live in
     * the inner server jar extracted by the official bundler, so the
     * code source points at that extracted copy, not at the outer
     * server.jar that must be swapped. The outer jar is the -jar entry
     * on java.class.path; fall back to the code source for plain
     * (non-bundler) layouts.
     */
    private static Path ownJar() throws Exception {
        String classPath = System.getProperty("java.class.path", "");
        for (String entry : classPath.split(java.io.File.pathSeparator)) {
            if (entry.trim().isEmpty()) continue;
            Path path = Paths.get(entry.trim());
            if (Files.isRegularFile(path) && isBundlerJar(path)) {
                return path.toAbsolutePath();
            }
        }
        java.security.CodeSource source =
                Bootstrap.class.getProtectionDomain().getCodeSource();
        if (source != null && source.getLocation() != null) {
            Path path = Paths.get(source.getLocation().toURI());
            if (Files.isRegularFile(path)) return path.toAbsolutePath();
        }
        throw new IllegalStateException("current server jar not found");
    }

    private static boolean isBundlerJar(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry("net/minecraft/bundler/Main.class") != null
                    || zip.getEntry("META-INF/main-class") != null;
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
     * Latest release from the piston-meta manifest:
     * [version id, server jar url, sha1, size].
     */
    private static String[] latestOfficialServer() throws Exception {
        String manifest = fetchText(MANIFEST_URL, MAX_MANIFEST_BYTES);
        Matcher latest = Pattern.compile(
                "\"latest\"\\s*:\\s*\\{[^}]*\"release\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(manifest);
        if (!latest.find()) throw new IllegalStateException("latest release not found");
        String version = latest.group(1);
        Matcher entry = Pattern.compile(
                "\"id\"\\s*:\\s*\"" + Pattern.quote(version)
                        + "\"[^}]*\"url\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(manifest);
        if (!entry.find()) throw new IllegalStateException("release entry not found");
        String versionJson = fetchText(entry.group(1), MAX_VERSION_BYTES);
        int downloads = versionJson.indexOf("\"downloads\"");
        int server = downloads < 0 ? -1 : versionJson.indexOf("\"server\"", downloads);
        if (server < 0) throw new IllegalStateException("server download not found");
        int end = versionJson.indexOf('}', server);
        String block = versionJson.substring(server, end < 0 ? versionJson.length() : end);
        String sha1 = field(block, "\"sha1\"\\s*:\\s*\"([0-9a-fA-F]{40})\"");
        String size = field(block, "\"size\"\\s*:\\s*(\\d+)");
        String url = field(block, "\"url\"\\s*:\\s*\"([^\"]+)\"");
        if (sha1 == null || url == null) {
            throw new IllegalStateException("server download fields missing");
        }
        return new String[]{version, url, sha1, size == null ? "0" : size};
    }

    private static String field(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        return matcher.find() ? matcher.group(1) : null;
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
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(String rawUrl) throws Exception {
        URL url = new URL(rawUrl);
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(60_000);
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
                throw new IllegalStateException("download HTTP " + code);
            }
            return conn;
        }
        throw new IllegalStateException("too many redirects");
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
}
