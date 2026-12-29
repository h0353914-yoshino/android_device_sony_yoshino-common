package com.sonymobile.customizationselector;

import android.content.Context;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.provider.Settings;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基頻要 LTE SNR（單位約 0.1 dB）達到 /ims/imshandoverconfig 的 LTEDLSNRSrcLow 才建立 IMS 連線，
 * 原值 95 在訊號偏弱時會讓 VoLTE 出不來。開機時檢查，和設定值不同就改寫，下次開機生效。
 * 不熱重啟基頻：實測熱重啟後 IMS 沒有註冊，要重開機才恢復。
 * 切換電信設定可能蓋掉這個檔案，下次開機會再套用。
 */
final class ImsSnrThreshold {

    private static final String TAG = "ImsSnrThreshold";
    private static final String PATH = "/ims/imshandoverconfig";
    private static final String KEY_VALUE = "ims_snr_low";
    static final int DEFAULT_VALUE = 50;
    static final int MAX_VALUE = 200;
    // High 與 Low 的差距（實測過 50／60）
    private static final int HIGH_OFFSET = 10;
    // 基頻要隔一段時間才會把寫入的 EFS 落檔
    private static final long SETTLE_MS = 65000;
    private static final long BOOT_DELAY_MS = 30000;
    private static final Pattern LOW = Pattern.compile("(LTEDLSNRSrcLow\\s*=\\s*)(-?\\d+)");
    private static final Pattern HIGH = Pattern.compile("(LTEDLSNRSrcHigh\\s*=\\s*)(-?\\d+)");

    private ImsSnrThreshold() {}

    static int get(Context context) {
        return EfsSwitcher.prefs(context).getInt(KEY_VALUE, DEFAULT_VALUE);
    }

    static void set(Context context, int value) {
        EfsSwitcher.prefs(context).edit().putInt(KEY_VALUE, value).apply();
    }

    /** 每次開機檢查一次（App 行程重啟不重做）。 */
    static void checkAtBoot(Context context) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            while (!"1".equals(SystemProperties.get("sys.boot_completed", "0"))) {
                SystemClock.sleep(2000);
            }
            SystemClock.sleep(BOOT_DELAY_MS);
            int boot = Settings.Global.getInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
            String key = "ims_snr_checked_boot";
            if (boot >= 0 && EfsSwitcher.prefs(app).getInt(key, -1) == boot) {
                return;
            }
            EfsSwitcher.prefs(app).edit().putInt(key, boot).apply();
            apply(app);
        }, "ims-snr-check").start();
    }

    /**
     * 和設定值不同才寫入，寫入後等基頻落檔才返回。不可在主執行緒呼叫。
     * 回傳 false 代表讀寫失敗；沒有這個檔案或值相同回傳 true。
     */
    static synchronized boolean apply(Context context) {
        File local = new File(context.getFilesDir(), "ims_snr.bin");
        File absent = new File(local.getPath() + ".absent");
        try {
            local.delete();
            absent.delete();
            String result = EfsSwitcher.run(context, "backup " + PATH + " " + local.getPath() + "\n");
            if (absent.exists()) {
                CSLog.d(TAG, PATH + " not present, skipped");
                return true;
            }
            if (result.contains("FAIL") || !local.exists()) {
                CSLog.e(TAG, "read failed: " + result);
                return false;
            }
            // ISO_8859_1 逐位元組對應，其他內容原樣保留
            String text = new String(Files.readAllBytes(local.toPath()), StandardCharsets.ISO_8859_1);
            Matcher low = LOW.matcher(text);
            Matcher high = HIGH.matcher(text);
            if (!low.find() || !high.find()) {
                CSLog.w(TAG, "threshold keys not found, skipped");
                return true;
            }
            int value = get(context);
            String current = low.group(2) + "/" + high.group(2);
            String wanted = value + "/" + (value + HIGH_OFFSET);
            if (current.equals(wanted)) {
                CSLog.d(TAG, "threshold already " + current);
                return true;
            }
            text = LOW.matcher(text).replaceFirst("$1" + value);
            text = HIGH.matcher(text).replaceFirst("$1" + (value + HIGH_OFFSET));
            Files.write(local.toPath(), text.getBytes(StandardCharsets.ISO_8859_1));
            result = EfsSwitcher.run(context, "write " + PATH + " " + local.getPath() + "\n");
            if (result.isEmpty() || result.contains("FAIL")) {
                CSLog.e(TAG, "write failed: " + result);
                return false;
            }
            CSLog.i(TAG, "threshold " + current + " -> " + wanted + ", takes effect after reboot");
            // 太早重開機寫入會遺失
            SystemClock.sleep(SETTLE_MS);
            return true;
        } catch (IOException | RuntimeException e) {
            CSLog.e(TAG, "apply failed", e);
            return false;
        } finally {
            local.delete();
            absent.delete();
        }
    }
}
