package com.snapmaker.j1wirelessadb;

/**
 * Collects the evidence for a failed adbd start, on the printer itself.
 *
 * <p>The printer can be in another room, so this must not need a second adb session. Every
 * command runs as root from this app, and the answer goes to the log pane.</p>
 *
 * <p>What it does, in order:</p>
 * <ol>
 *   <li>reads the build flags that decide how adbd starts ({@code ro.secure},
 *       {@code ro.debuggable}, {@code service.adb.root}, the USB config);</li>
 *   <li>lists the adbd binary and the init service definition;</li>
 *   <li>reads the crash buffer, the adbd lines of the main log, and the kernel lines. This image
 *       writes no tombstone files, so the kernel log is where adbd's exit stays: init logs
 *       "Service 'adbd' ... killed by signal 6" there.</li>
 * </ol>
 *
 * <p>Every step only reads. Nothing here stops adbd, sets a property or starts a daemon, so a
 * Diagnose never ends the adb session it was started from, and the port stays as it was. A
 * hand-run daemon could not reproduce the init {@code --root_seclabel} abort anyway, because
 * that argument comes from init; the init line in the report and adbd's exit line in the
 * kernel log are the evidence for it.</p>
 */
final class Diagnose {
    private static final int QUERY_MS = 12000;

    private Diagnose() {
    }

    /** Runs every step and prints each result line by line. */
    static void run(Shell shell, AdbWifi.Sink log) {
        log.line("===== diagnose, port " + AdbWifi.PORT + " =====");
        if (!shell.hasRoot()) {
            log.line("no root: su did not answer, so adbd's own message cannot be read");
            return;
        }
        log.line("su: " + shell.suPath());

        log.line("--- flags ---");
        String[] props = {"ro.secure", "ro.debuggable", "service.adb.root", "init.svc.adbd",
                "sys.usb.config", "persist.adb.tcp.port", "ro.kernel.qemu"};
        for (String prop : props) {
            log.line(prop + " = " + value(shell, "getprop " + prop));
        }
        log.line("selinux = " + value(shell, "getenforce"));

        log.line("--- adbd binary ---");
        say(log, shell.root("A=/sbin/adbd; [ -x $A ] || A=/system/bin/adbd; echo $A; ls -l $A 2>&1",
                QUERY_MS));

        // The definition is in /init.usb.rc on this image, so match every /init*.rc and not
        // only /init.rc: that line carries the --root_seclabel argument of the abort.
        log.line("--- adbd service definition in init ---");
        say(log, shell.root("grep -h -A6 'service adbd' /init*.rc /system/etc/init/*.rc"
                + " /vendor/etc/init/*.rc 2>/dev/null | head -n 24", QUERY_MS));

        log.line("--- crash buffer ---");
        say(log, shell.root("logcat -d -b crash 2>/dev/null | tail -n 40", QUERY_MS));

        // This app logs every pane line, so drop its own tag or the section repeats itself.
        log.line("--- adbd lines in the main log ---");
        say(log, shell.root("logcat -d -t 400 2>/dev/null | grep -i -E 'adbd|abort|signal 6'"
                + " | grep -v J1WirelessAdb | tail -n 20", QUERY_MS));

        // The abort evidence lives here: this image writes no tombstones, and init reports the
        // daemon's exit ("killed by signal 6") in the kernel log.
        log.line("--- kernel ---");
        say(log, shell.root("dmesg 2>/dev/null | grep -i adbd | tail -n 8", QUERY_MS));

        log.line("===== diagnose end =====");
    }

    /** A value from this app's own UID, one line. */
    private static String value(Shell shell, String command) {
        Shell.Result result = shell.sh(command, QUERY_MS);
        if (result == null) return "?";
        String text = result.output().trim();
        if (text.isEmpty()) return "-";
        int cut = text.indexOf('\n');
        return cut < 0 ? text : text.substring(0, cut);
    }

    /** Prints one finished command, line by line, so the log pane can be read and copied. */
    private static void say(AdbWifi.Sink log, Shell.Result result) {
        if (result == null) {
            log.line("(no result)");
            return;
        }
        String text = result.output().trim();
        if (text.isEmpty()) {
            log.line("(nothing) " + result.summary());
        } else {
            for (String line : text.split("\n")) log.line(line);
        }
        if (result.timedOut) log.line("(timed out)");
    }
}
