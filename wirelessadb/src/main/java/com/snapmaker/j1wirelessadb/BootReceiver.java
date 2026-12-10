package com.snapmaker.j1wirelessadb;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Starts the enable attempt after a reboot when the switch was left on.
 *
 * <p>The app does not set {@code persist.adb.tcp.port}: if the ROM's adbd aborts on TCP, that
 * property would make init restart it in a loop before this receiver can act. Running the
 * same ladder here instead keeps the recovery path intact.</p>
 */
public final class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "J1WirelessAdb";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        if (!EnableService.onBoot(context)) {
            Log.i(TAG, "boot: wireless adb is switched off");
            return;
        }
        Log.i(TAG, "boot: wireless adb is switched on, starting adbd on TCP");
        EnableService.request(context, true);
    }
}
