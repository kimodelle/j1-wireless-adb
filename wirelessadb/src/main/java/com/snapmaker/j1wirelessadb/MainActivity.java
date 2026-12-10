package com.snapmaker.j1wirelessadb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.EventLog;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;

/**
 * The switch screen: current state, the connect command, and a log of every command the app
 * ran with its real result.
 *
 * <p>The log is the important part. adbd's own reason for a failed start appears in it, so a
 * failure can be diagnosed without a second adb session.</p>
 */
public final class MainActivity extends Activity implements AdbWifi.Sink {
    static final String PREFS = "wirelessadb";
    static final String KEY_ON_BOOT = "onBoot";
    private static final String TAG = "J1WirelessAdb";

    private static final int BACKGROUND = 0xFF14181B;
    private static final int PANEL = 0xFF1C2126;
    private static final int TEXT = 0xFFEDF1F4;
    private static final int MUTED = 0xFFAAB4BE;
    private static final int ON = 0xFF4CD07D;
    private static final int OFF = 0xFFFF8A00;
    private static final int MAX_LOG_CHARS = 40000;
    /**
     * Event log tag for the trust step.
     *
     * <p>{@code /system/etc/event-log-tags} ends with "the range 1000000-2000000 is reserved
     * for partners and others who want to define their own log tags without conflicting with
     * the core platform", so this code is taken from that range and not from the space the
     * platform itself uses. Lower numbers would sit among tags that AOSP may assign later.
     * The number ends in 5555 so it is easy to recognise next to this app's port.</p>
     *
     * <p>The name is looked up first, so the record decodes by name on an image that lists it
     * in {@code event-log-tags}; this image does not, which is why the name is also written as
     * the first field of the record.</p>
     */
    private static final int TRUST_EVENT_TAG = 1005555;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Shell shell = new Shell();
    private final StringBuilder logBuffer = new StringBuilder();

    private TextView stateView;
    private TextView infoView;
    private TextView logView;
    private ScrollView logScroll;
    private CheckBox bootView;
    private Button onButton;
    private Button offButton;
    private Button refreshButton;
    private Button diagnoseButton;
    private Button trustButton;
    private SharedPreferences prefs;
    /** The one trust attempt that may be waiting for a key from a computer. */
    private volatile KeyReceiver keyReceiver;
    /** True between onResume and onPause: the only time a key may be accepted. */
    private volatile boolean inFront;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        setContentView(buildUi());
        bootView.setChecked(prefs.getBoolean(KEY_ON_BOOT, false));
        bootView.setOnCheckedChangeListener(new CheckBox.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                prefs.edit().putBoolean(KEY_ON_BOOT, checked).apply();
            }
        });
        onButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startEnable();
            }
        });
        offButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startDisable();
            }
        });
        refreshButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                // A Check asks su again: the old answer can be a denial from before a reinstall.
                startRefresh(true);
            }
        });
        diagnoseButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startDiagnose();
            }
        });
        trustButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startTrust();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        inFront = true;
        startRefresh(false);
    }

    /**
     * The key listener only lives while this screen is in front. A receiver that kept
     * listening behind another window would accept a key that nobody is looking at, and the
     * confirmation window could then be missed.
     */
    @Override
    protected void onPause() {
        inFront = false;
        stopKeyReceiver();
        super.onPause();
    }

    /** Closes the listener of a trust attempt, if one is open. */
    private void stopKeyReceiver() {
        KeyReceiver open = keyReceiver;
        keyReceiver = null;
        if (open != null) {
            open.stop();
            line("key listener closed: this screen is no longer in front");
        }
    }

    /**
     * Two panes side by side: controls on the left, log on the right. The J1 screen is only
     * 480x272, so a single column pushed the log off the bottom and a finger had nothing to
     * scroll. Each pane scrolls on its own, at any system font size.
     */
    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setPadding(dp(8), dp(6), dp(8), dp(6));
        root.setBackgroundColor(BACKGROUND);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setPadding(0, 0, dp(8), 0);

        // The version sits beside the title, in the same font and colour, so a photo or a
        // screenshot names the build it came from. It is read from the installed package.
        left.addView(text("WIRELESS ADB  " + versionName(), 11, MUTED, true));

        stateView = text("checking…", 22, OFF, true);
        left.addView(stateView);

        infoView = text("", 10, MUTED, false);
        infoView.setTypeface(Typeface.MONOSPACE);
        left.addView(infoView);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);

        onButton = button("On", ON);
        offButton = button("Off", OFF);
        refreshButton = button("Check", MUTED);
        row.addView(onButton, weight());
        row.addView(offButton, weight());
        row.addView(refreshButton, weight());
        left.addView(row);

        bootView = new CheckBox(this);
        bootView.setText("On after reboot");
        bootView.setTextColor(TEXT);
        bootView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        bootView.setButtonTintList(null);
        left.addView(bootView);

        // Reads adbd's flags, init line, crash log and kernel lines on the printer itself, for
        // the times when the printer has no adb link at all.
        diagnoseButton = button("Diagnose", MUTED);
        LinearLayout.LayoutParams diagnoseParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        diagnoseParams.topMargin = dp(4);
        left.addView(diagnoseButton, diagnoseParams);

        // Receives this computer's adb key over the network, because the system's own
        // "Allow USB debugging?" screen does not appear on this printer.
        trustButton = button("Trust PC", MUTED);
        LinearLayout.LayoutParams trustParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        trustParams.topMargin = dp(4);
        left.addView(trustButton, trustParams);

        ScrollView leftScroll = new ScrollView(this);
        leftScroll.addView(left);
        LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.05f);
        root.addView(leftScroll, leftParams);

        logView = text("", 10, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        // Kept in a field so a new line can follow itself: a long Diagnose run is taller than
        // this pane, and a ScrollView that is never told to move shows only its first lines.
        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(PANEL);
        logScroll.setPadding(dp(6), dp(6), dp(6), dp(6));
        logScroll.setFillViewport(true);
        logScroll.addView(logView);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        root.addView(logScroll, scrollParams);
        return root;
    }

    /** The version name of the installed package, or a plain answer when it cannot be read. */
    private String versionName() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (name == null || name.trim().isEmpty()) return "version unknown";
            return name;
        } catch (Throwable error) {
            return "version unknown";
        }
    }

    private TextView text(String value, float sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.START);
        return view;
    }

    private Button button(String label, int accent) {
        Button view = new Button(this);
        view.setText(label);
        view.setTextColor(accent);
        view.setAllCaps(false);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setMinHeight(dp(32));
        view.setMinimumHeight(dp(32));
        view.setPadding(dp(2), 0, dp(2), 0);
        return view;
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        params.leftMargin = dp(2);
        params.rightMargin = dp(2);
        return params;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }

    private void startEnable() {
        setBusy(true);
        line("button: turn on " + AdbWifi.PORT);
        new Thread(new Runnable() {
            @Override
            public void run() {
                AdbWifi.Status status;
                try {
                    status = AdbWifi.enable(shell, AdbWifi.PORT, MainActivity.this);
                } catch (Throwable error) {
                    line("enable failed: " + error);
                    setBusy(false);
                    return;
                }
                // The port is up: the foreground notification now keeps it that way.
                if (status.listening) KeepAliveService.start(MainActivity.this);
                show(status);
            }
        }, "wirelessadb-enable").start();
    }

    private void startDisable() {
        setBusy(true);
        line("button: turn off");
        new Thread(new Runnable() {
            @Override
            public void run() {
                AdbWifi.Status status;
                try {
                    status = AdbWifi.disable(shell, AdbWifi.PORT, MainActivity.this);
                } catch (Throwable error) {
                    line("disable failed: " + error);
                    setBusy(false);
                    return;
                }
                KeepAliveService.stop(MainActivity.this);
                show(status);
            }
        }, "wirelessadb-disable").start();
    }

    /**
     * Reads the device state for the panel. A Check ({@code recheckRoot}) also asks su again, so
     * a stale denial cannot keep the panel on "root not granted" after a reinstall.
     */
    private void startRefresh(final boolean recheckRoot) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                AdbWifi.Status status;
                try {
                    if (recheckRoot) shell.recheckRoot();
                    status = AdbWifi.read(shell, AdbWifi.PORT, MainActivity.this);
                } catch (Throwable error) {
                    line("refresh failed: " + error);
                    return;
                }
                // A port that answers should have its panel entry, even after a reboot of the
                // app or a start by another tool.
                if (status.listening) KeepAliveService.start(MainActivity.this);
                show(status);
            }
        }, "wirelessadb-refresh").start();
    }

    /** Collects adbd's crash evidence on the device, then refreshes the panel. */
    private void startDiagnose() {
        setBusy(true);
        line("button: diagnose");
        new Thread(new Runnable() {
            @Override
            public void run() {
                AdbWifi.Status status;
                try {
                    Diagnose.run(shell, MainActivity.this);
                    status = AdbWifi.read(shell, AdbWifi.PORT, MainActivity.this);
                } catch (Throwable error) {
                    line("diagnose failed: " + error);
                    setBusy(false);
                    return;
                }
                show(status);
            }
        }, "wirelessadb-diagnose").start();
    }

    /**
     * Waits for a public key from a computer, then asks for a confirmation on this screen. The
     * printer has no system adb confirmation window, so this replaces it.
     */
    private void startTrust() {
        final String host = AdbWifi.ipv4();
        stopKeyReceiver();
        line("button: trust a computer");
        line("waiting up to 5 minutes on port " + KeyReceiver.PORT);
        line("on the computer run: curl --data-binary @~/.android/adbkey.pub http://"
                + (host.isEmpty() ? "<printer-ip>" : host) + ":" + KeyReceiver.PORT + "/key");
        final KeyReceiver receiver = new KeyReceiver();
        keyReceiver = receiver;
        receiver.start(new KeyReceiver.Callback() {
            @Override
            public void onKey(final String key, final String from) {
                // The listener takes one key and then stops, so it is no longer open now.
                keyReceiver = null;
                if (!inFront) return;
                // No key text and no fingerprint in the debug log: the fingerprint is shown
                // on this screen only, and the trust itself goes to the system event log.
                line("key received from " + from
                        + "; check the fingerprint and the address on this screen");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!inFront) return;
                        confirmTrust(key, from);
                    }
                });
            }

            @Override
            public void onError(final String text) {
                line(text);
            }
        });
    }

    /**
     * Shows the key fingerprint, the computer name and the address the key came from, so the
     * wrong key is not trusted. The address is the last check before the button is pressed.
     */
    private void confirmTrust(final String key, final String from) {
        if (isFinishing()) return;
        String comment = KeyReceiver.comment(key);
        StringBuilder message = new StringBuilder(KeyReceiver.fingerprint(key));
        message.append("\n\nfrom ").append(from);
        if (!comment.isEmpty()) message.append("\n").append(comment);
        new AlertDialog.Builder(this)
                .setTitle("Trust this computer?")
                .setMessage(message.toString())
                .setPositiveButton("Trust", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startTrustWrite(key, from);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Writes the confirmed key as root, restarts adbd and refreshes the panel. */
    private void startTrustWrite(final String key, final String from) {
        // The key was checked once by the listener, before this window was shown.
        final File file = new File(getFilesDir(), AdbWifi.KEY_FILE_NAME);
        try {
            FileOutputStream out = new FileOutputStream(file);
            out.write((key + "\n").getBytes("UTF-8"));
            out.close();
        } catch (Throwable error) {
            line("could not save the key: " + error);
            return;
        }
        setBusy(true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                AdbWifi.Status status;
                try {
                    status = AdbWifi.trustKey(shell, file, AdbWifi.PORT, MainActivity.this);
                } catch (Throwable error) {
                    line("trust failed: " + error);
                    setBusy(false);
                    return;
                }
                logTrustEvent(status.listening ? "trusted" : "failed", key, from, status.detail);
                if (status.listening) KeepAliveService.start(MainActivity.this);
                show(status);
            }
        }, "wirelessadb-trust").start();
    }

    /**
     * Writes the trust step to the system event log (logcat {@code -b events}).
     *
     * <p>The framework is not told about this trust: {@code system_server}'s own
     * {@code UsbDebuggingManager} only records a key when its confirmation screen was used,
     * and that screen never appears here. So the audit record is written by this app. The key
     * text is never logged; the record holds the outcome, a short fingerprint, the computer
     * name, the address the key came from and the reason.</p>
     */
    private static void logTrustEvent(String outcome, String key, String from, String detail) {
        try {
            String fingerprint = KeyReceiver.fingerprint(key);
            String shortPrint = fingerprint.length() > 23 ? fingerprint.substring(0, 23) : fingerprint;
            String comment = KeyReceiver.comment(key);
            int tag = EventLog.getTagCode("j1_wirelessadb_trust");
            if (tag < 0) tag = TRUST_EVENT_TAG;
            // The name is the first field, so the record reads the same even when this image
            // has no name for the tag code.
            EventLog.writeEvent(tag, "j1_wirelessadb_trust", outcome, shortPrint, comment, from,
                    detail == null ? "" : detail);
        } catch (Throwable ignored) {
            // An event log that is not writable must not stop the trust step.
        }
    }

    private void show(final AdbWifi.Status status) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                render(status);
                setBusy(false);
            }
        });
    }

    private void render(AdbWifi.Status status) {
        stateView.setText(status.listening ? "ON · " + status.port : "OFF");
        stateView.setTextColor(status.listening ? ON : OFF);

        StringBuilder info = new StringBuilder();
        info.append("address   ").append(status.address()).append('\n');
        info.append("command   ").append(status.connectCommand()).append('\n');
        String uid = status.uid.isEmpty() ? "unknown" : status.uid;
        if ("2000".equals(status.uid)) uid = "2000 (shell — may set the adb port)";
        info.append("app uid   ").append(uid).append('\n');
        info.append("root      ").append(status.root ? "granted (" + shell.suPath() + ")" : "not granted")
                .append('\n');
        info.append("selinux   ").append(status.selinux.isEmpty() ? "unknown" : status.selinux)
                .append('\n');
        info.append("adbd      ").append(AdbWifi.adbdText(status)).append('\n');
        info.append("property  ").append(status.portProperty.isEmpty()
                ? "(empty)" : status.portProperty).append('\n');
        info.append("trust     ").append(trustText(status.keys)).append('\n');
        info.append("last      ").append(status.detail);
        infoView.setText(info.toString());
    }

    /**
     * The trust state for the info panel, from the count that {@code AdbWifi.read} found. It
     * uses no adb session, so it can be read when the port refuses every computer.
     *
     * <p>There is no separate "auth" line: {@code ro.adb.secure} reads 0 on this image while
     * adbd still refuses every computer that has no key in {@code adb_keys}, so that property
     * does not describe the real state. The number of stored keys does.</p>
     */
    private static String trustText(String keys) {
        if (keys == null || keys.isEmpty()) return "unknown — needs root";
        if ("missing".equals(keys)) return "no key file — no computer is trusted";
        if ("0".equals(keys)) return "no key stored — no computer is trusted";
        return keys + ("1".equals(keys) ? " key stored" : " keys stored");
    }

    private void setBusy(boolean busy) {
        onButton.setEnabled(!busy);
        offButton.setEnabled(!busy);
        refreshButton.setEnabled(!busy);
        diagnoseButton.setEnabled(!busy);
        trustButton.setEnabled(!busy);
    }

    /** One progress line; safe to call from any thread. */
    @Override
    public void line(String message) {
        Log.i(TAG, message);
        synchronized (logBuffer) {
            logBuffer.append(message).append('\n');
            if (logBuffer.length() > MAX_LOG_CHARS) {
                logBuffer.delete(0, logBuffer.length() - MAX_LOG_CHARS);
            }
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                // Follow the newest line, but only while the pane is already at its end: a
                // finger that scrolled back to read an older line keeps its place.
                boolean atEnd = logView.getBottom()
                        - (logScroll.getScrollY() + logScroll.getHeight()) <= dp(8);
                synchronized (logBuffer) {
                    logView.setText(logBuffer.toString());
                }
                if (atEnd) {
                    // The new text has no height until the next layout pass, so scroll after it.
                    logScroll.post(new Runnable() {
                        @Override
                        public void run() {
                            logScroll.fullScroll(View.FOCUS_DOWN);
                        }
                    });
                }
            }
        });
    }
}
