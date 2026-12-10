package com.snapmaker.j1wirelessadb;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Lets an existing adb session control the switch, which matters because the J1 kiosk can
 * keep the app's own screen out of reach:
 *
 * <pre>
 * adb shell am start -n com.snapmaker.j1wirelessadb/.MainActivity
 * adb shell am broadcast -a com.snapmaker.j1wirelessadb.ENABLE
 * adb shell am broadcast -a com.snapmaker.j1wirelessadb.DISABLE
 * </pre>
 *
 * <p>Android does not deliver broadcasts to a freshly installed package until it has been
 * launched once, so the {@code am start} line comes first.</p>
 */
public final class ControlReceiver extends BroadcastReceiver {
    static final String ACTION_ENABLE = "com.snapmaker.j1wirelessadb.ENABLE";
    static final String ACTION_DISABLE = "com.snapmaker.j1wirelessadb.DISABLE";
    private static final String TAG = "J1WirelessAdb";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_ENABLE.equals(action)) {
            Log.i(TAG, "broadcast: enable on " + AdbWifi.PORT);
            EnableService.request(context, false);
            return;
        }
        if (!ACTION_DISABLE.equals(action)) return;

        // A disable also clears the boot switch, so the next reboot does not bring the port
        // back behind the operator's back.
        SharedPreferences prefs = context.getSharedPreferences(
                MainActivity.PREFS, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(MainActivity.KEY_ON_BOOT, false).apply();
        KeepAliveService.stop(context);
        final int port = AdbWifi.PORT;
        final PendingResult pending = goAsync();
        Log.i(TAG, "broadcast: disable");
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
                    Log.e(TAG, "broadcast disable failed", error);
                } finally {
                    pending.finish();
                }
            }
        }, "wirelessadb-broadcast").start();
    }
}
