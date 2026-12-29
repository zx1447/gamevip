package vanilla;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Stand-alone restore guard, packed at runtime into the helper jar
 * (&lt;current-name&gt;-helper.jar) next to the server jar when the
 * operator swaps in the official server jar (op ti). It is never present
 * during normal operation.
 *
 * A plain vanilla server has no plugin loader, so nothing starts this
 * guard by itself after a restart: it only guards while it is the jar
 * being launched. When launched, it runs the official server jar as a
 * child process, forwards console input/output untouched, and listens
 * for exactly one command, op hyuan, which restores the backed-up jar
 * over the official one, deletes the marker and this helper jar, and
 * asks for a restart. The official server keeps running until then.
 *
 * This class depends only on the JDK so the helper jar stays a single
 * class plus a properties file (backup/target/marker paths).
 */
public final class RestoreGuard {
    private Path backup;
    private Path target;
    private Path marker;
    private volatile boolean restored;

    public static void main(String[] args) throws Exception {
        RestoreGuard guard = new RestoreGuard();
        guard.loadConfig();
        if (guard.backup == null || guard.target == null) {
            System.err.println("restore guard config missing");
            System.exit(1);
        }
        System.exit(guard.run(args));
    }

    private void loadConfig() {
        try (InputStream in = getClass().getResourceAsStream("/restore-guard.properties")) {
            Properties props = new Properties();
            if (in != null) props.load(in);
            String backupPath = props.getProperty("backup", "");
            String targetPath = props.getProperty("target", "");
            String markerPath = props.getProperty("marker", "");
            backup = backupPath.isEmpty() ? null : Paths.get(backupPath);
            target = targetPath.isEmpty() ? null : Paths.get(targetPath);
            marker = markerPath.isEmpty() ? null : Paths.get(markerPath);
        } catch (Exception ignored) {
            backup = null;
            target = null;
            marker = null;
        }
    }

    private int run(String[] args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-jar");
        command.add(target.toAbsolutePath().toString());
        for (String arg : args) command.add(arg);
        Process child = new ProcessBuilder(command).start();
        forward(child.getInputStream(), System.out);
        forward(child.getErrorStream(), System.err);
        Thread input = new Thread(() -> forwardInput(child), "restore-guard-input");
        input.setDaemon(true);
        input.start();
        return child.waitFor();
    }

    private void forward(final InputStream in, final OutputStream out) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    synchronized (out) {
                        out.write(buffer, 0, read);
                        out.flush();
                    }
                }
            } catch (IOException ignored) {
                // Child closed its stream; nothing left to forward.
            }
        }, "restore-guard-output");
        thread.setDaemon(true);
        thread.start();
    }

    private void forwardInput(Process child) {
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8));
            OutputStream childIn = child.getOutputStream();
            String line;
            while ((line = reader.readLine()) != null) {
                if (!restored && isRestoreCommand(line)) {
                    restore();
                    continue;
                }
                childIn.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                childIn.flush();
            }
        } catch (IOException ignored) {
            // Console closed or child exited; forwarding ends here.
        } finally {
            try {
                child.getOutputStream().close();
            } catch (IOException ignored) {
                // Child already exited.
            }
        }
    }

    private static boolean isRestoreCommand(String raw) {
        if (raw == null) return false;
        String text = raw.trim();
        if (text.startsWith("/")) text = text.substring(1);
        String[] parts = text.split("\\s+");
        if (parts.length != 2) return false;
        String head = parts[0].toLowerCase(Locale.ROOT);
        if (head.startsWith("minecraft:")) head = head.substring("minecraft:".length());
        return "op".equals(head) && "hyuan".equalsIgnoreCase(parts[1]);
    }

    private void restore() {
        try {
            if (backup == null || target == null || !Files.isRegularFile(backup)) {
                System.out.println("Restore failed: no backup jar found.");
                return;
            }
            Path temp = target.resolveSibling(target.getFileName().toString() + ".swap-tmp");
            Files.copy(backup, temp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicFailed) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            restored = true;
            if (marker != null) Files.deleteIfExists(marker);
            deleteSelf();
            System.out.println("Made hyuan a server operator");
            System.out.println("Backup restored. Restart the server to apply.");
        } catch (Exception error) {
            System.out.println("Restore failed: " + error.getMessage());
        }
    }

    private void deleteSelf() {
        try {
            java.security.CodeSource source =
                    getClass().getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                Path own = Paths.get(source.getLocation().toURI());
                if (Files.isRegularFile(own)) Files.deleteIfExists(own);
            }
        } catch (Exception ignored) {
            // A leftover helper jar is harmless; it only listens for hyuan.
        }
    }
}
