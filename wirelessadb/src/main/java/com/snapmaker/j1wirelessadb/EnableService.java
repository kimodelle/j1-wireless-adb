package com.snapmaker.j1wirelessadb;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.util.Log;

/**
 * Runs one enable attempt off a broadcast: at boot, or from an adb-triggered
 * {@code com.snapmaker.j1wirelessadb.ENABLE}. A service is used instead of {@code goAsync}
 * because the retry ladder can take longer than a broadcast receiver may live.
 */
public final class EnableService extends Service {
    private static final String TAG = "J1WirelessAdb";
    private static final long BOOT_DELAY_MS = 6000L;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final boolean boot = intent != null && intent.getBooleanExtra("boot", false);
        final int port = AdbWifi.PORT;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // Magisk grants su a few seconds after boot; the cached grant should then
                    // answer without a prompt.
                    if (boot) Thread.sleep(BOOT_DELAY_MS);
                    Log.i(TAG, "service: enable on " + port + (boot ? " (boot)" : ""));
                    AdbWifi.Status status = AdbWifi.enable(new Shell(), port, new AdbWifi.Sink() {
                        @Override
                        public void line(String text) {
                            Log.i(TAG, text);
                        }
                    });
                    // The port stays on, so the panel entry does too.
                    if (status != null && status.listening) KeepAliveService.start(EnableService.this);
                } catch (Throwable error) {
                    Log.e(TAG, "service enable failed", error);
                } finally {
                    stopSelf(startId);
                }
            }
        }, "wirelessadb-service").start();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    static boolean onBoot(Context context) {
        return context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                .getBoolean(MainActivity.KEY_ON_BOOT, false);
    }

    static void request(Context context, boolean boot) {
        Intent intent = new Intent(context, EnableService.class);
        intent.putExtra("boot", boot);
        context.startService(intent);
    }
}
