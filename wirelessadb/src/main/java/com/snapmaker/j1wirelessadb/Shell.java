package com.snapmaker.j1wirelessadb;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Map;

/**
 * Runs short shell commands, as this app's own uid or as root.
 *
 * <p>Every command is bounded by a wall-clock timeout and a captured-output cap, because a
 * command that hangs (or an adbd that crash-loops) must not wedge the UI thread.</p>
 *
 * <p>Root is requested three ways, because Android su implementations disagree: {@code su -c
 * <command>} for the Superuser/Magisk family, a bare {@code su} with the command written to
 * its stdin for the shim the stock J1 app itself uses, and {@code sudo -n sh -c <command>}
 * for a display that has sudo instead of a working su. The first binary that answers uid 0
 * is remembered. Magisk caches the grant, so later calls run without a prompt.</p>
 */
final class Shell {
    static final int MAX_OUTPUT_CHARS = 16 * 1024;
    /** Long enough for a first-time su approval prompt on the printer screen. */
    static final int ROOT_PROBE_TIMEOUT_MS = 8000;

    private static final int POLL_MS = 50;
    private static final int READER_JOIN_MS = 1000;
    private static final String PATH =
            "/sbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin";
    private static final String[] SH_CANDIDATES = {"/system/bin/sh", "/system/xbin/sh", "sh"};
    private static final String[] SU_CANDIDATES =
            {"/system/xbin/su", "/system/bin/su", "su", "sudo"};

    /** One finished command. */
    static final class Result {
        final int exitCode;
        final String stdout;
        final String stderr;
        final boolean timedOut;

        Result(int exitCode, String stdout, String stderr, boolean timedOut) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.timedOut = timedOut;
        }

        boolean ok() {
            return !timedOut && exitCode == 0;
        }

        String output() {
            if (stdout.isEmpty()) return stderr;
            if (stderr.isEmpty()) return stdout;
            return stdout + stderr;
        }

        /** One line for the log pane: exit status plus the first output line. */
        String summary() {
            StringBuilder text = new StringBuilder("exit ")
                    .append(timedOut ? "timeout" : String.valueOf(exitCode));
            String out = output().trim();
            if (!out.isEmpty()) {
                int cut = out.indexOf('\n');
                text.append(": ").append(cut < 0 ? out : out.substring(0, cut));
            }
            return text.toString();
        }
    }

    /**
     * The su answer for the whole process, not for one Shell object. The boot step and the screen
     * live in the same process, and the boot step already asked su; a per-object cache made the
     * screen ask again and show a fresh denial while adbd was running as root.
     */
    private static volatile Boolean root;
    private static volatile String suPath = SU_CANDIDATES[0];

    /** {@code sh -c <command>} as this app's own uid. */
    Result sh(String command, int timeoutMs) {
        return run(new String[]{SH_CANDIDATES[0], "-c", command}, null, timeoutMs);
    }

    /** The command as uid 0. A real denial is not retried, so a refused prompt asks once. */
    Result root(String command, int timeoutMs) {
        if (Boolean.FALSE.equals(root)) {
            return new Result(-1, "", "no root: su/sudo did not answer uid 0", false);
        }
        return runRoot(suPath, command, timeoutMs);
    }

    /** The cached answer for this process; probes once when it is not known yet. */
    boolean hasRoot() {
        Boolean known = root;
        if (known != null) return known;
        return requestRoot(ROOT_PROBE_TIMEOUT_MS);
    }

    /**
     * Asks su again and replaces the cached answer. A Check uses this, because a denial that was
     * recorded before the app was reinstalled (or before the operator tapped Allow) would other-
     * wise stick for the life of the process.
     */
    boolean recheckRoot() {
        return requestRoot(ROOT_PROBE_TIMEOUT_MS);
    }

    /** The su binary that answered, for status output. */
    String suPath() {
        return suPath;
    }

    /**
     * Asks every su candidate for {@code id}. The {@code -c} form runs first; a shim that
     * ignores {@code -c} is retried with the command on stdin.
     */
    private static synchronized boolean requestRoot(int timeoutMs) {
        for (String candidate : SU_CANDIDATES) {
            Result result = probe(candidate, timeoutMs);
            if (result != null && result.ok() && result.stdout.contains("uid=0")) {
                suPath = candidate;
                root = true;
                return true;
            }
        }
        for (String candidate : SU_CANDIDATES) {
            if (isSudo(candidate)) continue;
            Result scripted = run(new String[]{candidate}, "id\nexit\n", timeoutMs);
            if (scripted != null && scripted.ok() && scripted.stdout.contains("uid=0")) {
                suPath = candidate;
                root = true;
                return true;
            }
        }
        suPath = SU_CANDIDATES[0];
        root = false;
        return false;
    }

    /** The cached answer only, for callers that must not prompt. */
    boolean rootAnswered() {
        return Boolean.TRUE.equals(root);
    }

    private static Result probe(String binary, int timeoutMs) {
        if (isSudo(binary)) {
            return run(new String[]{binary, "-n", SH_CANDIDATES[0], "-c", "id"}, null, timeoutMs);
        }
        return run(new String[]{binary, "-c", "id"}, null, timeoutMs);
    }

    private Result runRoot(String binary, String command, int timeoutMs) {
        if (isSudo(binary)) {
            // sudo has no -c; -n makes a password prompt fail instead of blocking.
            return run(new String[]{binary, "-n", SH_CANDIDATES[0], "-c", command},
                    null, timeoutMs);
        }
        Result direct = run(new String[]{binary, "-c", command}, null, timeoutMs);
        if (!unusableSuInvocation(direct)) return direct;

        Result scripted = run(new String[]{binary}, command + "\nexit\n", timeoutMs);
        if (scripted != null && !scripted.timedOut
                && (scripted.ok() || !scripted.output().trim().isEmpty())) {
            return scripted;
        }
        return direct;
    }

    private static boolean isSudo(String binary) {
        return binary != null && (binary.equals("sudo") || binary.endsWith("/sudo"));
    }

    /** True when su did not accept {@code -c} (or never returned), so the stdin form is tried. */
    private static boolean unusableSuInvocation(Result result) {
        if (result == null) return true;
        if (result.timedOut) return true;
        if (result.ok()) return false;
        String out = result.output().toLowerCase(Locale.US);
        return out.trim().isEmpty()
                || out.contains("usage")
                || out.contains("unknown option")
                || out.contains("invalid option")
                || out.contains("unrecognized option")
                || out.contains("not found");
    }

    /** Real process execution, bounded by polling {@code exitValue} (API 25-safe). */
    private static Result run(String[] command, String stdin, int timeoutMs) {
        Process process = null;
        StreamReader out = null;
        StreamReader err = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(false);
            Map<String, String> env = builder.environment();
            env.put("PATH", PATH);
            process = builder.start();
            out = new StreamReader(process.getInputStream());
            err = new StreamReader(process.getErrorStream());
            out.start();
            err.start();

            // Always close stdin: an su that waits for input fails fast instead of eating
            // the whole timeout.
            try {
                OutputStream input = process.getOutputStream();
                if (stdin != null && !stdin.isEmpty()) {
                    input.write(stdin.getBytes("UTF-8"));
                    input.flush();
                }
                input.close();
            } catch (Throwable ignored) {
            }

            long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
            while (System.currentTimeMillis() < deadline) {
                try {
                    int code = process.exitValue();
                    out.join(READER_JOIN_MS);
                    err.join(READER_JOIN_MS);
                    return new Result(code, out.text(), err.text(), false);
                } catch (IllegalThreadStateException running) {
                    Thread.sleep(POLL_MS);
                }
            }
            return new Result(-1, out.text(), err.text(), true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Result(-1, out == null ? "" : out.text(),
                    err == null ? "" : err.text(), true);
        } catch (Throwable error) {
            return new Result(-1, out == null ? "" : out.text(),
                    err == null ? "" : err.text(), false);
        } finally {
            if (process != null) process.destroy();
        }
    }

    /** Drains one stream on its own thread, keeping a bounded amount of text. */
    private static final class StreamReader extends Thread {
        private final InputStream input;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final int maxBytes = MAX_OUTPUT_CHARS * 4;

        StreamReader(InputStream input) {
            this.input = input;
            setDaemon(true);
        }

        @Override
        public void run() {
            try {
                byte[] chunk = new byte[4096];
                int count;
                while ((count = input.read(chunk)) != -1) {
                    if (buffer.size() >= maxBytes) continue;
                    buffer.write(chunk, 0, Math.min(count, maxBytes - buffer.size()));
                }
            } catch (Throwable ignored) {
                // A killed process closes the pipe; the bytes already captured still count.
            } finally {
                try {
                    input.close();
                } catch (Throwable ignored) {
                }
            }
        }

        String text() {
            try {
                String value = buffer.toString("UTF-8");
                return value.length() > MAX_OUTPUT_CHARS
                        ? value.substring(0, MAX_OUTPUT_CHARS) : value;
            } catch (Throwable ignored) {
                return "";
            }
        }
    }
}
