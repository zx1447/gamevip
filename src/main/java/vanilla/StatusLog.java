package vanilla;

import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Stage status lines for the background services, one line per stage:
 * [status] stage=&lt;name&gt; result=ok|fail|info detail=...
 * Lines go to the private quiet log under /tmp and are mirrored to
 * logs/service.log in the server folder, so the panel file manager
 * shows why monitoring or a package swap did not start; the console
 * stays clean unless STATUS_CONSOLE=true is set in the environment or
 * the private .env file. Details are sanitized: dashboard addresses,
 * URLs, credentials and full UUIDs never reach either log.
 */
final class StatusLog {
    private static volatile boolean consoleEnabled = false;
    private static final Pattern URL = Pattern.compile("https?://\\S+");
    private static final Pattern HOSTPORT = Pattern.compile(
            "[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)+(:\\d+)?");
    private static final Pattern LONG_TOKEN = Pattern.compile("[A-Za-z0-9_\\-+/=]{24,}");

    private StatusLog() {
    }

    static void configure(boolean enabled) {
        consoleEnabled = enabled;
    }

    static void ok(String stage, String detail) {
        emit(stage, "ok", detail);
    }

    static void info(String stage, String detail) {
        emit(stage, "info", detail);
    }

    static void fail(String stage, String detail) {
        emit(stage, "fail", detail);
    }

    static void fail(String stage, Throwable error) {
        emit(stage, "fail", describe(error));
    }

    /**
     * Unsanitized line, only for values the operator must copy verbatim.
     * Console only, and only when STATUS_CONSOLE=true; the value itself is
     * never written to the quiet log file.
     */
    static void raw(String stage, String detail) {
        if (!consoleEnabled) return;
        try {
            System.out.println("[status] stage=" + stage + " result=ok detail=" + detail);
        } catch (Throwable ignored) {
            // Status lines must never affect the server lifecycle.
        }
    }

    private static void emit(String stage, String result, String detail) {
        try {
            String line = "[status] stage=" + stage + " result=" + result
                    + (detail == null || detail.trim().isEmpty() ? "" : " detail=" + sanitize(detail));
            Logger quiet = ServiceLog.logger();
            if ("fail".equals(result)) {
                quiet.warning(line);
            } else {
                quiet.info(line);
            }
            mirrorToServerLog(line);
            if (consoleEnabled) {
                // Diagnostics are off by default: nothing (including
                // failures) reaches the console unless the operator
                // opted in with STATUS_CONSOLE=true. Failures are
                // still in the quiet log and logs/service.log.
                System.out.println(line);
                System.out.flush();
            }
        } catch (Throwable ignored) {
            // Status lines must never affect the server lifecycle.
        }
    }

    /**
     * Exception class chain with every layer's sanitized message, so a
     * wrapper's context (e.g. package-swap stage=download-official) is
     * not lost behind the root cause.
     */
    static String describe(Throwable error) {
        if (error == null) return "unknown";
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (Throwable current = error;
             current != null && depth < 5;
             current = current.getCause(), depth++) {
            if (out.length() > 0) out.append(" <- ");
            out.append(current.getClass().getSimpleName());
            String message = current.getMessage();
            if (message != null && !message.trim().isEmpty()) {
                out.append(": ").append(sanitize(message.trim()));
            }
            if (current.getCause() == current) break;
        }
        return out.toString();
    }

    private static final long MAX_MIRROR_BYTES = 256L * 1024L;

    /** Appends the sanitized line to logs/service.log (size-capped). */
    private static synchronized void mirrorToServerLog(String line) {
        try {
            java.nio.file.Path log = java.nio.file.Paths.get("logs", "service.log");
            java.nio.file.Files.createDirectories(log.getParent());
            if (java.nio.file.Files.exists(log)
                    && java.nio.file.Files.size(log) > MAX_MIRROR_BYTES) {
                java.nio.file.Files.write(log, new byte[0]);
            }
            java.nio.file.Files.write(log,
                    (java.time.Instant.now() + " " + line + "\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // The mirror must never affect the server lifecycle.
        }
    }

    static String sanitize(String text) {
        String cleaned = URL.matcher(text).replaceAll("<url>");
        cleaned = HOSTPORT.matcher(cleaned).replaceAll("<host>");
        cleaned = LONG_TOKEN.matcher(cleaned).replaceAll("<token>");
        if (cleaned.length() > 200) cleaned = cleaned.substring(0, 200);
        return cleaned;
    }

    /** First 8 chars of a UUID, enough to match a dashboard probe. */
    static String maskUuid(String uuid) {
        if (uuid == null || uuid.length() < 8) return "<none>";
        return uuid.substring(0, 8) + "...";
    }
}
