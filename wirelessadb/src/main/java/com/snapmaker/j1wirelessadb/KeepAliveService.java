package com.snapmaker.j1wirelessadb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Keeps the TCP port open and keeps the app in the notification panel.
 *
 * <p>The J1 screen is a kiosk, and Android can kill a plain background app at any time. This
 * service is a foreground service, so its notification is always in the panel, the app is not
 * killed, and the operator can see the state and switch the port off from the panel.</p>
 *
 * <p>Every {@link #CHECK_MS} the service connects to the port itself. When the port does not
 * answer — a reboot, an adbd restart, the laptop reconnecting — it runs the same enable ladder
 * as the On button and says so in the notification. A failed attempt is not repeated before
 * {@link #RETRY_MS}, so a printer that cannot be fixed is not restarted in a fast loop.</p>
 */
public final class KeepAliveService extends Service implements AdbWifi.Sink {
    static final String ACTION_START = "com.snapmaker.j1wirelessadb.KEEPALIVE_START";
    static final String ACTION_STOP = "com.snapmaker.j1wirelessadb.KEEPALIVE_STOP";

    private static final String TAG = "J1WirelessAdb";
    private static final int NOTIFICATION_ID = 4100;
    private static final String CHANNEL_ID = "wirelessadb";
    private static final long CHECK_MS = 10000L;
    private static final long RETRY_MS = 30000L;

    private final Shell shell = new Shell();
    private volatile boolean running = true;
    private volatile String lastLine = "";
    private Thread worker;

    /** Starts the service, and does nothing when it already runs. */
    static void start(Context context) {
        Intent intent = new Intent(context, KeepAliveService.class);
        intent.setAction(ACTION_START);
        try {
            context.startService(intent);
        } catch (Throwable error) {
            Log.e(TAG, "keepalive: could not start the service", error);
        }
    }

    /** Switches the port off and removes the notification. */
    static void stop(Context context) {
        Intent intent = new Intent(context, KeepAliveService.class);
        intent.setAction(ACTION_STOP);
        try {
            context.startService(intent);
        } catch (Throwable error) {
            Log.e(TAG, "keepalive: could not stop the service", error);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIFICATION_ID, notification("starting…"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            running = false;
            stopForeground(true);
            stopSelf();
            turnOff();
            return START_NOT_STICKY;
        }
        if (worker == null) {
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "wirelessadb-keepalive");
            worker.start();
        }
        // A restart after a low-memory kill reopens the port without a touch on the screen.
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** The check loop: keep the notification current and the port open. */
    private void loop() {
        Log.i(TAG, "keepalive: started");
        while (running) {
            int port = AdbWifi.PORT;
            if (AdbWifi.listening(port)) {
                update("on · " + AdbWifi.ipv4() + ":" + port);
                sleep(CHECK_MS);
                continue;
            }
            Log.i(TAG, "keepalive: port " + port + " is closed, turning it on");
            update("port " + port + " closed — turning it on");
            AdbWifi.Status status = null;
            try {
                status = AdbWifi.enable(shell, port, this);
            } catch (Throwable error) {
                Log.e(TAG, "keepalive: enable failed", error);
                update("enable failed: " + error);
            }
            if (status != null && status.listening) {
                update("on · " + AdbWifi.ipv4() + ":" + port);
                sleep(CHECK_MS);
            } else {
                update("could not open port " + port + " — retrying");
                sleep(RETRY_MS);
            }
        }
        Log.i(TAG, "keepalive: stopped");
    }

    /** The off action from the notification: clear the port, keep adb on USB. */
    private void turnOff() {
        final int port = AdbWifi.PORT;
        Log.i(TAG, "keepalive: turn off from the notification");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    AdbWifi.disable(new Shell(), port, new AdbWifi.Sink() {
                        @Override
                        public void line(String text) {
                            Log.i(TAG, text);
                        }
                    });
                } catch (Throwable error) {
                    Log.e(TAG, "keepalive: disable failed", error);
                }
            }
        }, "wirelessadb-keepalive-off").start();
    }

    /** One progress line from the enable ladder; the last one goes to the notification. */
    @Override
    public void line(String message) {
        Log.i(TAG, message);
        lastLine = message;
    }

    private void update(String text) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, notification(text));
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT);

        Intent off = new Intent(this, KeepAliveService.class);
        off.setAction(ACTION_STOP);
        PendingIntent offIntent = PendingIntent.getService(this, 1, off,
                PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_adb)
                .setContentTitle("Wireless ADB")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(content);
        if (Build.VERSION.SDK_INT < 26) builder.setPriority(Notification.PRIORITY_LOW);
        builder.addAction(new Notification.Action.Builder(0, "Turn off", offIntent).build());
        if (lastLine != null && !lastLine.isEmpty()) {
            builder.setStyle(new Notification.BigTextStyle().bigText(text + "\n" + lastLine));
        }
        return builder.build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Wireless ADB",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Shows the wireless adb state and keeps it on");
        manager.createNotificationChannel(channel);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
