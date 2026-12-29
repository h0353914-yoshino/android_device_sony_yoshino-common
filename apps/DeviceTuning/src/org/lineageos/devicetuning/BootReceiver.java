package org.lineageos.devicetuning;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * 開機套用設定。套用前先記下 pending，穩定運作兩分鐘後才清除；
 * 如果期間當機重開，下次開機就回到原廠。
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String ACTION_STABLE = "org.lineageos.devicetuning.STABLE";
    private static final long STABLE_DELAY_MS = 120_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (ACTION_STABLE.equals(intent.getAction())) {
            Tuning.prefs(context).edit().putBoolean("pending", false).commit();
            return;
        }
        if (!Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        // 要在寫入 pending 之前，才分得出是不是全新安裝
        Tuning.initProfiles(context);
        if (Tuning.prefs(context).getBoolean("pending", false)) {
            Tuning.revertToStock(context);
            return;
        }
        Tuning.prefs(context).edit().putBoolean("pending", true).commit();
        PendingIntent stable = PendingIntent.getBroadcast(context, 0,
                new Intent(context, BootReceiver.class).setAction(ACTION_STABLE),
                PendingIntent.FLAG_IMMUTABLE);
        context.getSystemService(AlarmManager.class).setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + STABLE_DELAY_MS, stable);
        Tuning.apply(context);
    }
}
