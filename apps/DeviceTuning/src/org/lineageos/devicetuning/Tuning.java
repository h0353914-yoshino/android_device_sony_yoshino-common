package org.lineageos.devicetuning;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemProperties;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 讀寫核心節點與儲存使用者設定。 */
final class Tuning {
    private static final String TAG = "DeviceTuning";

    static final int PROFILE_STOCK = 0;
    static final int PROFILE_FB48 = 1;
    /** 只降壓、不超頻。 */
    static final int PROFILE_UV = 3;
    static final int PROFILE_CUSTOM = 2;

    static final int LITTLE = 0;
    static final int BIG = 1;
    static final int GPU = 2;

    private static final String[] CURVE = {
        // 179c8000 是小核（pwrcl），179c4000 是大核（perfcl）
        "/sys/devices/soc/179c8000.cprh-ctrl/cpu_curve",
        "/sys/devices/soc/179c4000.cprh-ctrl/cpu_curve",
        "/sys/devices/soc/5061000.cpr4-ctrl/gpu_curve",
    };
    private static final String[] UNDERVOLT = {
        "/sys/devices/soc/179c8000.cprh-ctrl/cpu_undervolt",
        "/sys/devices/soc/179c4000.cprh-ctrl/cpu_undervolt",
        "/sys/devices/soc/5061000.cpr4-ctrl/gpu_undervolt",
    };
    private static final String CPU_DIR = "/sys/devices/soc/179c0000.qcom,cpu-clock-8998/";
    private static final String OVERCLOCK = CPU_DIR + "cpu_overclock";
    private static final String FREQ_CAP = CPU_DIR + "cpu_freq_cap";
    private static final String GPU_MAX_PROP = "persist.sys.tune.gpu_max";

    /** GPU 各電壓檔對應的頻率（MHz），與 gpucc-msm8998 相同。 */
    static final int[] GPU_MHZ = {180, 257, 342, 414, 515, 596, 670, 710};

    /** 一個電壓檔，電壓單位為 µV。 */
    static final class Point {
        int mhz;
        int stock;
        int fb48;
        int current;
        int min;
    }

    private Tuning() {}

    static SharedPreferences prefs(Context context) {
        return context.createDeviceProtectedStorageContext()
                .getSharedPreferences("tuning", Context.MODE_PRIVATE);
    }

    private static String read(String path) {
        try {
            return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static boolean write(String path, String value) {
        Path node = Paths.get(path);
        if (!Files.exists(node)) {
            return false;
        }
        try {
            Files.write(node, value.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            Log.e(TAG, "write " + path + " failed", e);
            return false;
        }
    }

    static List<Point> curve(int domain) {
        List<Point> points = new ArrayList<>();
        for (String line : read(CURVE[domain]).split("\n")) {
            String[] f = line.trim().split(" ");
            if (f.length != 5) {
                continue;
            }
            Point p = new Point();
            p.mhz = domain == GPU
                    ? GPU_MHZ[Math.min(points.size(), GPU_MHZ.length - 1)]
                    : (int) (Long.parseLong(f[0]) / 1000000);
            p.stock = Integer.parseInt(f[1]);
            p.fb48 = Integer.parseInt(f[2]);
            p.current = Integer.parseInt(f[3]);
            p.min = Integer.parseInt(f[4]);
            points.add(p);
        }
        return points;
    }

    static boolean overclock() {
        return "1".equals(read(OVERCLOCK));
    }

    /** 可選的最高頻率：CPU 為 kHz，GPU 為 Hz。 */
    static List<Long> frequencies(int domain) {
        List<Long> list = new ArrayList<>();
        if (domain == GPU) {
            for (int mhz : GPU_MHZ) {
                if (mhz >= 257) {
                    list.add(mhz * 1000000L);
                }
            }
            return list;
        }
        String cpu = domain == LITTLE ? "cpu0" : "cpu4";
        for (String f : read("/sys/devices/system/cpu/" + cpu
                + "/cpufreq/scaling_available_frequencies").split(" ")) {
            if (!f.isEmpty()) {
                list.add(Long.parseLong(f));
            }
        }
        return list;
    }

    static final String KEY_CPU = "cpu_profile";
    static final String KEY_GPU = "gpu_profile";

    /**
     * 把檔位寫進設定。全新安裝用原廠；舊版安裝（設定檔已有內容但沒存過檔位）
     * 維持原本預設的降壓。
     */
    static void initProfiles(Context context) {
        SharedPreferences p = prefs(context);
        if (p.contains(KEY_CPU) && p.contains(KEY_GPU)) {
            return;
        }
        int fallback = p.getAll().isEmpty() ? PROFILE_STOCK : PROFILE_UV;
        int legacy = p.getInt("profile", fallback);
        p.edit()
                .putInt(KEY_CPU, p.getInt(KEY_CPU, legacy))
                .putInt(KEY_GPU, p.getInt(KEY_GPU, legacy == PROFILE_FB48 ? PROFILE_UV : legacy))
                .commit();
    }

    /** CPU 檔位；預設為原廠。 */
    static int cpuProfile(Context context) {
        return prefs(context).getInt(KEY_CPU, PROFILE_STOCK);
    }

    /** GPU 檔位；預設為原廠。 */
    static int gpuProfile(Context context) {
        return prefs(context).getInt(KEY_GPU, PROFILE_STOCK);
    }

    static boolean isStock(Context context) {
        return cpuProfile(context) == PROFILE_STOCK && gpuProfile(context) == PROFILE_STOCK;
    }

    /** 依儲存的設定寫入核心。 */
    static boolean apply(Context context) {
        SharedPreferences p = prefs(context);
        int cpu = cpuProfile(context);
        int gpu = gpuProfile(context);
        boolean oc = cpu == PROFILE_FB48
                || (cpu == PROFILE_CUSTOM && p.getBoolean("overclock", false));
        boolean ok = true;

        // 超頻節點只在有超頻檔的晶片上存在
        if (Files.exists(Paths.get(OVERCLOCK))) {
            ok &= write(OVERCLOCK, oc ? "1" : "0");
        }
        for (int d = LITTLE; d <= GPU; d++) {
            int profile = d == GPU ? gpu : cpu;
            String saved = p.getString("curve" + d, null);
            if (profile != PROFILE_CUSTOM) {
                ok &= write(UNDERVOLT[d], profile == PROFILE_STOCK ? "0" : "1");
            } else if (saved != null) {
                ok &= write(CURVE[d], saved);
            }
        }
        boolean customCpu = cpu == PROFILE_CUSTOM;
        long little = customCpu ? p.getLong("max" + LITTLE, 0) : 0;
        long big = customCpu ? p.getLong("max" + BIG, 0) : 0;
        long gpuMax = gpu == PROFILE_CUSTOM ? p.getLong("max" + GPU, 0) : 0;
        ok &= write(FREQ_CAP, little + " " + big);
        SystemProperties.set(GPU_MAX_PROP,
                Long.toString(gpuMax > 0 ? gpuMax : GPU_MHZ[GPU_MHZ.length - 1] * 1000000L));
        return ok;
    }

    /** 回到原廠設定並儲存。 */
    static void revertToStock(Context context) {
        prefs(context).edit()
                .putInt(KEY_CPU, PROFILE_STOCK)
                .putInt(KEY_GPU, PROFILE_STOCK)
                .putBoolean("pending", false).commit();
        apply(context);
    }

    /** 把整個設定轉成 JSON。 */
    static String exportState(Context context) throws JSONException {
        SharedPreferences p = prefs(context);
        JSONObject json = new JSONObject();
        json.put("version", 1);
        json.put(KEY_CPU, cpuProfile(context));
        json.put(KEY_GPU, gpuProfile(context));
        json.put("overclock", p.getBoolean("overclock", false));
        for (int d = LITTLE; d <= GPU; d++) {
            String curve = p.getString("curve" + d, null);
            if (curve != null) {
                json.put("curve" + d, curve);
            }
            json.put("max" + d, p.getLong("max" + d, 0));
        }
        json.put("show_curves", new JSONArray(shownCurves(context)));
        return json.toString(2);
    }

    /**
     * 解析匯出的 JSON，回傳尚未提交的設定。格式錯誤或曲線點數與這台晶片不同時丟出例外。
     */
    static SharedPreferences.Editor importState(Context context, String text)
            throws JSONException {
        JSONObject json = new JSONObject(text);
        if (json.getInt("version") != 1) {
            throw new JSONException("unsupported version");
        }
        int cpu = json.getInt(KEY_CPU);
        int gpu = json.getInt(KEY_GPU);
        if (cpu < PROFILE_STOCK || cpu > PROFILE_UV
                || (gpu != PROFILE_STOCK && gpu != PROFILE_UV && gpu != PROFILE_CUSTOM)) {
            throw new JSONException("bad profile");
        }
        SharedPreferences.Editor editor = prefs(context).edit()
                .putInt(KEY_CPU, cpu)
                .putInt(KEY_GPU, gpu)
                .putBoolean("overclock", json.getBoolean("overclock"));
        for (int d = LITTLE; d <= GPU; d++) {
            if (json.has("curve" + d)) {
                String[] values = json.getString("curve" + d).trim().split(" +");
                if (values.length != curve(d).size()) {
                    throw new JSONException("curve" + d + " does not match this chip");
                }
                for (String value : values) {
                    if (!value.matches("[0-9]{1,7}")) {
                        throw new JSONException("bad voltage");
                    }
                }
                editor.putString("curve" + d, String.join(" ", values));
            } else {
                editor.remove("curve" + d);
            }
            editor.putLong("max" + d, Math.max(0, json.getLong("max" + d)));
        }
        JSONArray shown = json.optJSONArray("show_curves");
        if (shown != null) {
            Set<String> set = new HashSet<>();
            for (int i = 0; i < shown.length(); i++) {
                set.add(shown.getString(i));
            }
            editor.putStringSet("show_curves", set);
        }
        return editor;
    }

    static final String SHOW_CURRENT = "current";
    static final String SHOW_STOCK = "stock";
    static final String SHOW_SAVING = "saving";

    /** 圖表上要畫的曲線。 */
    static Set<String> shownCurves(Context context) {
        return new HashSet<>(prefs(context).getStringSet("show_curves",
                Set.of(SHOW_CURRENT, SHOW_STOCK)));
    }
}
