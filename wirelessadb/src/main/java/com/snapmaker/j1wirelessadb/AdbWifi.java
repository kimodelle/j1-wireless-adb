package com.snapmaker.j1wirelessadb;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;
import java.util.Locale;

/**
 * Turns adb over TCP on and off on the J1 display, and says what really happened.
 *
 * <p>Android 7.1 has no developer-options Wi-Fi switch: {@code adbd} listens on TCP only when
 * {@code service.adb.tcp.port} is set before the daemon starts. This class sets the property,
 * gets adbd restarted and then proves the port answers with a loopback connect.</p>
 *
 * <p>The property is tried as this app's own UID first. The APK declares
 * {@code sharedUserId="android.uid.shell"}, so it runs as UID 2000 in the {@code shell} domain,
 * and the stock 7.1 policy lets that domain write {@code shell_prop} (the label of
 * {@code service.adb.tcp.port}). Only when that is refused, or when adbd still does not open the
 * port, does the ladder fall back to root.</p>
 *
 * <p><b>Why the extra steps:</b> in Android 7.1 the daemon opens the port from
 * {@code server_socket_thread}, which retries the bind every second and prints only a debug
 * line when it fails (see {@code adb/transport_local.cpp}). The usual reason for a refusing
 * bind is SELinux {@code name_bind}, because this image never had an adb TCP listener and so
 * may lack the rule. The fallbacks below add that permission with Magisk's live policy tool
 * — the running adbd then opens the port on its own next retry — and, when the tool is
 * missing, start adbd once with SELinux permissive. Every step is recorded, and a failed
 * enable clears the property again.</p>
 *
 * <p>No command is assumed to have worked: each step reads back its own exit code and the
 * listener is checked from this process.</p>
 */
final class AdbWifi {

    /**
     * The one port this app uses. 5555 is adb's own convention, so every computer already
     * expects it, and nothing else on this printer holds it.
     */
    static final int PORT = 5555;
    static final int WAIT_MS = 9000;
    static final int POLL_MS = 250;
    static final int CONNECT_TIMEOUT_MS = 500;
    /** Long enough for {@code start adbd} to give up on a daemon that aborts at once. */
    static final int RESTART_TIMEOUT_MS = 25000;
    static final int QUERY_TIMEOUT_MS = 8000;

    private static final String SET_PORT = "setprop service.adb.tcp.port ";
    private static final String SET_NO_ROOT = "setprop service.adb.root 0";
    private static final String CLEAR_PORT = "setprop service.adb.tcp.port \"\"";
    private static final String START_ADBD = "start adbd";
    /** Name of the temporary key file, inside this app's own files directory. */
    static final String KEY_FILE_NAME = "trust_key.pub";
    private static final String STOP_ADBD = "stop adbd";

    /** Receives one line of progress for the log pane. */
    interface Sink {
        void line(String text);
    }

    /** One snapshot of the device state, for the status panel. */
    static final class Status {
        boolean listening;
        boolean root;
        /** This process's own UID: 2000 when the shell shared UID took effect. */
        String uid = "";
        int port = PORT;
        String ip = "";
        String portProperty = "";
        /** {@code init.svc.adbd}: {@code running} or {@code stopped}. */
        String adbdState = "";
        String selinux = "";
        /** Number of trusted keys in {@code adb_keys}, {@code missing}, or empty if unknown. */
        String keys = "";
        String detail = "not checked";

        String address() {
            return (ip.isEmpty() ? "<printer-ip>" : ip) + ":" + port;
        }

        String connectCommand() {
            return "adb connect " + address();
        }
    }

    private AdbWifi() {
    }

    /** First non-loopback IPv4 address, which is the printer's LAN address. */
    static String ipv4() {
        try {
            for (NetworkInterface network
                    : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (network == null || network.isLoopback()) continue;
                if (!network.isUp()) continue;
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        String host = address.getHostAddress();
                        if (host != null && !host.isEmpty()) return host;
                    }
                }
            }
        } catch (Throwable ignored) {
            // No network permission, no interface: the panel shows "<printer-ip>".
        }
        return "";
    }

    /** True when something accepts a TCP connection on the port right now. */
    static boolean listening(int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS);
            return true;
        } catch (IOException | RuntimeException refused) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Reads the current state. Uses root for the key count when a grant is already cached. */
    static Status read(Shell shell, int port, Sink log) {
        Status status = new Status();
        status.port = port;
        status.ip = ipv4();
        status.listening = listening(port);
        status.uid = one(shell.sh("id -u", QUERY_TIMEOUT_MS));
        status.portProperty = one(shell.sh("getprop service.adb.tcp.port", QUERY_TIMEOUT_MS));
        status.adbdState = one(shell.sh("getprop init.svc.adbd", QUERY_TIMEOUT_MS));
        status.selinux = one(shell.sh("getenforce", QUERY_TIMEOUT_MS));
        // The answer is per process, so a boot that already used su shows as granted here without
        // a second prompt; when nobody has asked yet, this asks once.
        status.root = shell.hasRoot();
        status.keys = keyCount(shell, status.root);
        status.detail = status.listening
                ? "listening on " + port
                : "not listening";
        if (log != null) log.line(status.detail);
        return status;
    }

    /** Brings adbd up on TCP, trying the least invasive fix first. */
    static synchronized Status enable(Shell shell, int port, Sink log) {
        log.line("-- turn on, port " + port);
        Status status = read(shell, port, log);
        if (status.listening) {
            status.detail = "adbd already listens on " + port;
            log.line(status.detail);
            return status;
        }

        boolean enforcing = status.selinux.toLowerCase(Locale.US).startsWith("enf");

        // 1. No root first: UID 2000 (shell) may write service.adb.tcp.port on the stock
        //    policy. A normal or system app UID is refused here and falls through to root.
        boolean appUidSet = setPortAsApp(shell, port, log);
        if (appUidSet) {
            log.line("property set as app uid " + (status.uid.isEmpty() ? "?" : status.uid)
                    + "; waiting for adbd");
            if (waitForListener(port)) {
                return ok(shell, port, "listening on " + port + " (property set without root)",
                        log);
            }
            // This ROM restarts adbd when the property changes. Ask init too, as a fallback;
            // the shell UID is normally refused for ctl.*, and the log records that refusal.
            restartAdbdAsApp(shell, log);
            if (waitForListener(port)) {
                return ok(shell, port, "listening on " + port + " (property set without root)",
                        log);
            }
        }

        if (!shell.hasRoot()) {
            String text = adbdLog(shell);
            if (!text.isEmpty()) log.line(text);
            status = read(shell, port, log);
            status.detail = appUidSet
                    ? "app uid " + status.uid + " set the port, but adbd did not open it: "
                    + "the SELinux bind rule needs root"
                    : "app uid " + status.uid + " may not set the port and no su answered: "
                    + "root is required";
            if (appUidSet) {
                // A set property is what restarts adbd on this ROM, so leave none behind.
                clearAsApp(shell, log);
            }
            log.line(status.detail);
            return status;
        }

        status.root = true;
        log.line("root: " + shell.suPath() + " · SELinux " + status.selinux
                + " · adbd " + adbdText(status));

        // 2. Root path: adbd must drop root before it can start here (see dropRoot), then the
        //    property is set when the app uid could not, then the daemon is restarted.
        dropRoot(shell, log);
        if (!appUidSet) applyPort(shell, port, log);
        restartAdbd(shell, log);
        if (waitForListener(port)) {
            return ok(shell, port, "listening on " + port, log);
        }
        log.line("adbd did not listen; reading its log");
        String firstLog = adbdLog(shell);
        if (!firstLog.isEmpty()) log.line(firstLog);

        // 3. Grant adbd the TCP bind with Magisk's live policy, so SELinux can stay enforcing.
        if (magiskPolicy(shell, port, log)) {
            log.line("retry after the live SELinux rule");
            restartAdbd(shell, log);
            if (waitForListener(port)) {
                return ok(shell, port,
                        "listening on " + port + " (allowed by a live SELinux rule)", log);
            }
        }

        // 4. Last resort: start the daemon once under permissive SELinux. The bind is checked
        // when the socket is created, so enforcing can usually be restored afterwards.
        if (enforcing) {
            log.line("retry with SELinux permissive for the adbd start");
            log.line("setenforce 0 -> " + first(shell.root("setenforce 0", QUERY_TIMEOUT_MS)));
            applyPort(shell, port, log);
            restartAdbd(shell, log);
            if (waitForListener(port)) {
                log.line("setenforce 1 -> " + first(shell.root("setenforce 1", QUERY_TIMEOUT_MS)));
                sleep(800);
                if (listening(port)) {
                    return ok(shell, port,
                            "listening on " + port
                                    + " (SELinux was permissive only for the adbd start)", log);
                }
                log.line("the listener died when SELinux went back to enforcing; "
                        + "leaving it permissive");
                shell.root("setenforce 0", QUERY_TIMEOUT_MS);
                return ok(shell, port,
                        "listening on " + port + " (SELinux left permissive)", log);
            }
            log.line("still no listener; restoring SELinux");
            log.line("setenforce 1 -> " + first(shell.root("setenforce 1", QUERY_TIMEOUT_MS)));
            String secondLog = adbdLog(shell);
            if (!secondLog.isEmpty()) log.line(secondLog);
        }

        // Nothing worked. Record the state and stop the daemon restarting in a loop.
        status = read(shell, port, log);
        status.detail = "adbd did not listen on " + port + "; port cleared again";
        clearAndRestoreUsb(shell, log);
        log.line(status.detail);
        return status;
    }

    /** Clears the property and brings adbd back in USB mode. */
    static synchronized Status disable(Shell shell, int port, Sink log) {
        log.line("-- turn off");
        // UID 2000 may clear the property itself; stopping adbd still needs root.
        clearAsApp(shell, log);
        if (shell.hasRoot()) {
            clearAndRestoreUsb(shell, log);
        }
        Status after = read(shell, port, log);
        after.detail = after.listening
                ? "the TCP port is still open"
                : "wireless adb is off; adb is back on the USB port";
        log.line(after.detail);
        return after;
    }

    private static Status ok(Shell shell, int port, String detail, Sink log) {
        Status status = read(shell, port, log);
        status.detail = detail;
        log.line(detail);
        return status;
    }

    /**
     * Writes the port as this app's own UID and reads the property back. The read-back is the
     * verdict: {@code setprop} can exit 0 while printing a refusal, and the property value is
     * what adbd will use.
     */
    private static boolean setPortAsApp(Shell shell, int port, Sink log) {
        String command = SET_PORT + port;
        log.line("app uid: " + command + " -> " + first(shell.sh(command, QUERY_TIMEOUT_MS)));
        String now = one(shell.sh("getprop service.adb.tcp.port", QUERY_TIMEOUT_MS));
        return String.valueOf(port).equals(now);
    }

    /** The daemon restart as this app's own UID; refused for the shell UID, kept for the log. */
    private static void restartAdbdAsApp(Shell shell, Sink log) {
        log.line("app uid: " + STOP_ADBD + " -> " + first(shell.sh(STOP_ADBD, QUERY_TIMEOUT_MS)));
        log.line("app uid: " + START_ADBD + " -> "
                + first(shell.sh(START_ADBD, RESTART_TIMEOUT_MS)));
    }

    /** Clears the property as this app's own UID (UID 2000 may do it without root). */
    private static void clearAsApp(Shell shell, Sink log) {
        log.line("app uid: " + CLEAR_PORT + " -> "
                + first(shell.sh(CLEAR_PORT, QUERY_TIMEOUT_MS)));
    }

    /**
     * Trusts one computer by writing its public key into
     * {@code /data/misc/adb/adb_keys}.
     *
     * <p>This is the last step of the system's own "Allow USB debugging?" screen: that screen
     * is drawn by {@code system_server} and never appears on this printer, so the app writes
     * the key itself, after the operator confirmed its fingerprint on the printer screen. adbd
     * reads the file only when it starts, so the daemon is restarted afterwards.</p>
     */
    static synchronized Status trustKey(Shell shell, File keyFile, int port, Sink log) {
        log.line("-- trust a computer");
        Status status = read(shell, port, log);
        if (!shell.hasRoot()) {
            status.detail = "root is required to write /data/misc/adb/adb_keys";
            log.line(status.detail);
            return status;
        }
        if (!KEY_FILE_NAME.equals(keyFile.getName())) {
            status.detail = "refused: the key file must be " + KEY_FILE_NAME;
            log.line(status.detail);
            return status;
        }
        // The key text stays in this app's own files directory, so the root shell copies a
        // file: no part of the key is ever part of a shell command. The path itself is quoted
        // as well, so no character in it can start a second command.
        String add = "A=/data/misc/adb; K=" + quote(keyFile.getAbsolutePath()) + "; "
                + "mkdir -p $A; touch $A/adb_keys; "
                + "grep -q -F -f $K $A/adb_keys || cat $K >> $A/adb_keys; "
                + "chmod 0640 $A/adb_keys; chown system:shell $A/adb_keys 2>/dev/null; "
                + "wc -l < $A/adb_keys";
        log.line("add the key to /data/misc/adb/adb_keys");
        Shell.Result added = shell.root(add, QUERY_TIMEOUT_MS);
        log.line("keys in the file: " + one(added) + " (" + first(added) + ")");
        // The copy is done, so the temporary key file is not kept on the printer.
        shell.root("rm -f " + quote(keyFile.getAbsolutePath()), QUERY_TIMEOUT_MS);
        log.line("restart adbd so it reads the file");
        restartAdbd(shell, log);
        if (waitForListener(port)) {
            return ok(shell, port, "this computer is trusted; adb listens on " + port, log);
        }
        log.line("adbd did not listen after the restart");
        String text = adbdLog(shell);
        if (!text.isEmpty()) log.line(text);
        status = read(shell, port, log);
        status.detail = "key written, but adbd did not listen on " + port;
        return status;
    }

    /**
     * Makes adbd give up root, which is the only way it starts on this image.
     *
     * <p>init starts adbd with {@code --root_seclabel=u:r:su:s0}. On this printer
     * {@code ro.secure} is 0, so {@code should_drop_privileges()} in adbd 7.1 answers false:
     * the daemon keeps root and calls {@code selinux_android_setcon("u:r:su:s0")}. That move
     * from the adbd domain to the su domain is allowed only on a userdebug or eng build, so
     * the call fails and the daemon aborts with signal 6 on every start — with or without a
     * TCP port. {@code service.adb.root=0} makes {@code should_drop_privileges()} answer
     * true, so adbd drops to uid 2000 and never calls setcon. It still reads
     * {@code service.adb.tcp.port} after that and opens the TCP port itself.</p>
     */
    private static void dropRoot(Shell shell, Sink log) {
        log.line("adbd must drop root: it keeps it while ro.secure=0 and then dies on"
                + " --root_seclabel");
        log.line(SET_NO_ROOT + " -> " + first(shell.root(SET_NO_ROOT, QUERY_TIMEOUT_MS)));
        log.line("service.adb.root = "
                + one(shell.sh("getprop service.adb.root", QUERY_TIMEOUT_MS)));
    }

    private static void applyPort(Shell shell, int port, Sink log) {
        String command = SET_PORT + port;
        log.line(command + " -> " + first(shell.root(command, QUERY_TIMEOUT_MS)));
    }

    private static void restartAdbd(Shell shell, Sink log) {
        log.line(STOP_ADBD + " -> " + first(shell.root(STOP_ADBD, QUERY_TIMEOUT_MS)));
        sleep(500);
        log.line(START_ADBD + " -> " + first(shell.root(START_ADBD, RESTART_TIMEOUT_MS)));
        sleep(500);
    }

    private static void clearAndRestoreUsb(Shell shell, Sink log) {
        log.line(CLEAR_PORT + " -> " + first(shell.root(CLEAR_PORT, QUERY_TIMEOUT_MS)));
        log.line(STOP_ADBD + " -> " + first(shell.root(STOP_ADBD, QUERY_TIMEOUT_MS)));
        sleep(500);
        log.line(START_ADBD + " -> " + first(shell.root(START_ADBD, RESTART_TIMEOUT_MS)));
        // A stopped daemon would take the USB port away from the user, so ask init again.
        String state = one(shell.sh("getprop init.svc.adbd", QUERY_TIMEOUT_MS));
        if (!state.isEmpty() && !state.equals("running")) {
            log.line("adbd is " + state + "; asking init to restart it");
            log.line("setprop ctl.restart adbd -> "
                    + first(shell.root("setprop ctl.restart adbd", QUERY_TIMEOUT_MS)));
        }
    }

    /**
     * The adbd line for the panel and the log, from the two facts this app can see: the port
     * answer and {@code init.svc.adbd}.
     *
     * <p>A pid lookup is not used, because it cannot work here: the app's own PID namespace
     * holds only its own processes (4 in the app, 352 in an adb shell), so adbd never appears in
     * {@code ps} or {@code pidof}, even while it serves this session.</p>
     */
    static String adbdText(Status status) {
        if (status.listening) return "listening on " + status.port;
        if ("running".equals(status.adbdState)) return "running, not listening";
        if (!status.adbdState.isEmpty()) return "not running (" + status.adbdState + ")";
        return "unknown";
    }

    /** Single-quotes one word for sh, so a dangerous character stays data. */
    private static String quote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    /**
     * How many computers are trusted: the number of key lines in
     * {@code /data/misc/adb/adb_keys}. The file is mode 0640 {@code system:shell}, so this app's
     * own uid (2000) can read it, and root is only the fallback. The answer is a count,
     * {@code missing} when the file does not exist, or empty when it cannot be read — the info
     * panel shows that instead of a number it does not know.
     */
    private static String keyCount(Shell shell, boolean root) {
        String command = "F=/data/misc/adb/adb_keys; "
                + "if [ ! -e $F ]; then echo missing; "
                + "else echo keys=$(grep -c . $F 2>/dev/null); fi";
        String text = lines(shell.sh(command, QUERY_TIMEOUT_MS));
        if (text.isEmpty() && root) text = lines(shell.root(command, QUERY_TIMEOUT_MS));
        if (text.startsWith("keys=")) return text.substring(5).trim();
        if (text.equals("missing")) return "missing";
        return "";
    }

    /** The last non-empty line of a result, trimmed; empty when there is none. */
    private static String lines(Shell.Result result) {
        if (result == null) return "";
        String text = result.output().trim();
        if (text.isEmpty()) return "";
        return text.substring(text.lastIndexOf('\n') + 1).trim();
    }

    /**
     * Finds Magisk's live policy tool. It is not on {@code PATH} on a normal install: the
     * binary sits in {@code /data/adb/magisk/}, which is why a plain
     * {@code command -v magiskpolicy} finds nothing.
     */
    private static String magiskPolicyTool(Shell shell) {
        String[] candidates = {
                "/data/adb/magisk/magiskpolicy",
                "magiskpolicy",
                "/sbin/magiskpolicy",
                "/debug_ramdisk/magiskpolicy",
                "supolicy",
                "/system/xbin/supolicy",
                "/system/bin/supolicy",
        };
        for (String candidate : candidates) {
            Shell.Result found = shell.root("command -v " + candidate + " 2>/dev/null",
                    QUERY_TIMEOUT_MS);
            if (found != null && found.ok() && !found.output().trim().isEmpty()) {
                return one(found);
            }
        }
        // Very old images keep the tool next to the magisk binary itself.
        String base = one(shell.root("magisk --path 2>/dev/null", QUERY_TIMEOUT_MS));
        if (!base.isEmpty()) {
            String probe = shell.root("ls " + base + " 2>/dev/null | grep -x magiskpolicy",
                    QUERY_TIMEOUT_MS).output().trim();
            if (!probe.isEmpty()) return base + "/magiskpolicy";
        }
        return "";
    }

    /**
     * Adds the missing adbd TCP bind permission to the running SELinux policy. Two forms are
     * tried because the port may or may not be classified as {@code adb_port}. Returns true
     * when Magisk's tool answered at all.
     */
    private static boolean magiskPolicy(Shell shell, int port, Sink log) {
        String tool = magiskPolicyTool(shell);
        if (tool.isEmpty()) {
            log.line("no magiskpolicy/supolicy on this image");
            return false;
        }
        log.line("policy tool: " + tool);
        // Magisk's tool wants real type names, not the SELinux keyword "self"; a rule with
        // "self" is answered with "Syntax error". The target of a bind is adbd's own label.
        String[] rules = {
                "allow adbd adbd:tcp_socket name_bind",
                "allow adbd adb_port:tcp_socket name_bind",
        };
        boolean answered = false;
        for (String rule : rules) {
            String command = tool + " --live \"" + rule + "\"";
            Shell.Result result = shell.root(command, QUERY_TIMEOUT_MS);
            log.line(command + " -> " + first(result));
            answered |= result != null && !result.timedOut;
        }
        return answered;
    }

    /**
     * adbd's own last words: its log lines, the crash buffer, the kernel lines that name it,
     * and the abort message of the newest tombstone (a signal 6 leaves one).
     */
    private static String adbdLog(Shell shell) {
        StringBuilder text = new StringBuilder();
        append(text, runAny(shell,
                "logcat -d -t 400 -s adbd:* 2>/dev/null | tail -n 25"));
        append(text, runAny(shell, "logcat -d -b crash 2>/dev/null | tail -n 25"));
        append(text, runAny(shell, "dmesg 2>/dev/null | grep -i adbd | tail -n 10"));
        append(text, runAny(shell,
                "T=$(ls -t /data/tombstones 2>/dev/null | head -n 1); "
                        + "[ -n \"$T\" ] && grep -i -m1 -A6 abort /data/tombstones/$T"));
        return text.toString().trim();
    }

    /** Runs the command as the app UID, and as root only when that produced nothing. */
    private static Shell.Result runAny(Shell shell, String command) {
        Shell.Result result = shell.sh(command, QUERY_TIMEOUT_MS);
        if (result != null && !result.output().trim().isEmpty()) return result;
        if (shell.rootAnswered()) return shell.root(command, QUERY_TIMEOUT_MS);
        return result;
    }

    private static void append(StringBuilder text, Shell.Result result) {
        if (result == null) return;
        String out = result.output().trim();
        if (!out.isEmpty()) {
            if (text.length() > 0) text.append('\n');
            text.append(out);
        }
    }

    private static boolean waitForListener(int port) {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (true) {
            if (listening(port)) return true;
            if (System.currentTimeMillis() >= deadline) return false;
            sleep(POLL_MS);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String one(Shell.Result result) {
        if (result == null) return "";
        String text = result.output().trim();
        int cut = text.indexOf('\n');
        return cut < 0 ? text : text.substring(0, cut);
    }

    private static String first(Shell.Result result) {
        return result == null ? "no result" : result.summary();
    }
}
