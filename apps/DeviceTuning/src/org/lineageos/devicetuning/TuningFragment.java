package org.lineageos.devicetuning;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.net.Uri;
import android.os.CountDownTimer;
import android.util.Log;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceScreen;
import androidx.preference.SwitchPreferenceCompat;

import com.android.settingslib.widget.LayoutPreference;
import com.android.settingslib.widget.SelectorWithWidgetPreference;
import com.android.settingslib.widget.SettingsBasePreferenceFragment;

import org.json.JSONException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class TuningFragment extends SettingsBasePreferenceFragment {
    private static final int CONFIRM_SECONDS = 15;
    private static final int[] TITLES = {R.string.cpu_little, R.string.cpu_big, R.string.gpu};

    private final List<List<Tuning.Point>> mCurves = new ArrayList<>();
    private final List<CurveView> mViews = new ArrayList<>();
    private CountDownTimer mTimer;
    private final ActivityResultLauncher<String> mExport = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/json"), this::exportTo);
    private final ActivityResultLauncher<String[]> mImport = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), this::importFrom);

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        build();
    }

    private void build() {
        Context context = getPreferenceManager().getContext();
        PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(context);
        int cpu = Tuning.cpuProfile(context);
        int gpu = Tuning.gpuProfile(context);
        SharedPreferences prefs = Tuning.prefs(context);

        PreferenceCategory cpuProfiles = category(screen, R.string.profile_cpu);
        addProfiles(cpuProfiles, Tuning.KEY_CPU, cpu, new int[][] {
            {Tuning.PROFILE_STOCK, R.string.profile_stock, R.string.profile_stock_summary},
            {Tuning.PROFILE_UV, R.string.profile_uv, R.string.profile_uv_summary},
            {Tuning.PROFILE_FB48, R.string.profile_fb48, R.string.profile_fb48_summary},
            {Tuning.PROFILE_CUSTOM, R.string.profile_custom, R.string.profile_custom_summary},
        });

        SwitchPreferenceCompat oc = new SwitchPreferenceCompat(context);
        oc.setTitle(R.string.overclock);
        oc.setSummary(R.string.overclock_summary);
        oc.setPersistent(false);
        oc.setChecked(Tuning.overclock());
        oc.setEnabled(cpu == Tuning.PROFILE_CUSTOM);
        oc.setOnPreferenceChangeListener((p, value) -> {
            change(prefs.edit().putBoolean("overclock", (Boolean) value));
            return true;
        });
        cpuProfiles.addPreference(oc);

        PreferenceCategory gpuProfiles = category(screen, R.string.profile_gpu);
        addProfiles(gpuProfiles, Tuning.KEY_GPU, gpu, new int[][] {
            {Tuning.PROFILE_STOCK, R.string.profile_stock, R.string.profile_stock_summary},
            {Tuning.PROFILE_UV, R.string.profile_gpu_uv, R.string.profile_uv_summary},
            {Tuning.PROFILE_CUSTOM, R.string.profile_custom, R.string.profile_custom_summary},
        });

        PreferenceCategory chart = category(screen, R.string.chart);
        addLineSwitch(chart, Tuning.SHOW_CURRENT, R.string.line_current);
        addLineSwitch(chart, Tuning.SHOW_STOCK, R.string.line_stock);
        addLineSwitch(chart, Tuning.SHOW_SAVING, R.string.line_saving);

        mCurves.clear();
        mViews.clear();
        for (int domain = Tuning.LITTLE; domain <= Tuning.GPU; domain++) {
            addDomain(screen, domain, domain == Tuning.GPU ? gpu : cpu);
        }
        updateShown();

        Preference apply = new Preference(context);
        apply.setTitle(R.string.apply);
        apply.setEnabled(cpu == Tuning.PROFILE_CUSTOM || gpu == Tuning.PROFILE_CUSTOM);
        apply.setOnPreferenceClickListener(p -> {
            SharedPreferences.Editor editor = prefs.edit();
            for (int d = Tuning.LITTLE; d <= Tuning.GPU; d++) {
                if ((d == Tuning.GPU ? gpu : cpu) != Tuning.PROFILE_CUSTOM) {
                    continue;
                }
                StringBuilder values = new StringBuilder();
                for (Tuning.Point point : mCurves.get(d)) {
                    values.append(point.current).append(' ');
                }
                if (values.length() > 0) {
                    editor.putString("curve" + d, values.toString().trim());
                }
            }
            change(editor);
            return true;
        });
        screen.addPreference(apply);

        PreferenceCategory backup = category(screen, R.string.backup);
        Preference export = new Preference(context);
        export.setTitle(R.string.export_state);
        export.setSummary(R.string.export_summary);
        export.setOnPreferenceClickListener(p -> {
            mExport.launch("device-tuning.json");
            return true;
        });
        backup.addPreference(export);
        Preference restore = new Preference(context);
        restore.setTitle(R.string.import_state);
        restore.setSummary(R.string.import_summary);
        restore.setOnPreferenceClickListener(p -> {
            mImport.launch(new String[] {"application/json", "application/octet-stream",
                    "text/plain"});
            return true;
        });
        backup.addPreference(restore);

        setPreferenceScreen(screen);
    }

    private void addProfiles(PreferenceCategory category, String key, int selected,
            int[][] rows) {
        for (int[] row : rows) {
            final int choice = row[0];
            SelectorWithWidgetPreference radio =
                    new SelectorWithWidgetPreference(category.getContext());
            radio.setTitle(row[1]);
            radio.setSummary(row[2]);
            radio.setChecked(selected == choice);
            radio.setPersistent(false);
            radio.setOnClickListener(p -> select(key, choice));
            category.addPreference(radio);
        }
    }

    private void addLineSwitch(PreferenceCategory category, String line, int title) {
        Context context = category.getContext();
        SwitchPreferenceCompat toggle = new SwitchPreferenceCompat(context);
        toggle.setTitle(title);
        toggle.setPersistent(false);
        toggle.setChecked(Tuning.shownCurves(context).contains(line));
        toggle.setOnPreferenceChangeListener((p, value) -> {
            Set<String> shown = Tuning.shownCurves(context);
            if ((Boolean) value) {
                shown.add(line);
            } else {
                shown.remove(line);
            }
            Tuning.prefs(context).edit().putStringSet("show_curves", shown).apply();
            // 只更新圖表，保留尚未套用的拖曳結果
            updateShown();
            return true;
        });
        category.addPreference(toggle);
    }

    private void updateShown() {
        Context context = requireContext();
        Set<String> shown = Tuning.shownCurves(context);
        boolean current = shown.contains(Tuning.SHOW_CURRENT);
        for (int d = 0; d < mViews.size(); d++) {
            CurveView view = mViews.get(d);
            if (view == null) {
                continue;
            }
            int profile = d == Tuning.GPU
                    ? Tuning.gpuProfile(context) : Tuning.cpuProfile(context);
            // 和實線完全重合的參考線不重複畫
            boolean stock = shown.contains(Tuning.SHOW_STOCK)
                    && !(current && profile == Tuning.PROFILE_STOCK);
            boolean saving = shown.contains(Tuning.SHOW_SAVING)
                    && !(current && (profile == Tuning.PROFILE_UV
                            || profile == Tuning.PROFILE_FB48));
            view.setShown(current, stock, saving);
        }
    }

    private void exportTo(Uri uri) {
        if (uri == null) {
            return;
        }
        Context context = requireContext();
        try (OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
            out.write(Tuning.exportState(context).getBytes(StandardCharsets.UTF_8));
            toast(R.string.export_done);
        } catch (IOException | JSONException | RuntimeException e) {
            Log.e("DeviceTuning", "export failed", e);
            toast(R.string.export_failed);
        }
    }

    private void importFrom(Uri uri) {
        if (uri == null) {
            return;
        }
        Context context = requireContext();
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            byte[] data = in.readNBytes(64 * 1024);
            change(Tuning.importState(context, new String(data, StandardCharsets.UTF_8)));
        } catch (IOException | JSONException | RuntimeException e) {
            Log.e("DeviceTuning", "import failed", e);
            toast(R.string.import_failed);
        }
    }

    private void toast(int message) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show();
    }

    private PreferenceCategory category(PreferenceScreen screen, int title) {
        PreferenceCategory category = new PreferenceCategory(screen.getContext());
        category.setTitle(title);
        screen.addPreference(category);
        return category;
    }

    private void addDomain(PreferenceScreen screen, int domain, int profile) {
        boolean custom = profile == Tuning.PROFILE_CUSTOM;
        Context context = screen.getContext();
        PreferenceCategory category = category(screen, TITLES[domain]);
        List<Tuning.Point> points = Tuning.curve(domain);
        mCurves.add(points);
        if (points.isEmpty()) {
            Preference none = new Preference(context);
            none.setTitle(R.string.unavailable);
            none.setSelectable(false);
            category.addPreference(none);
            mViews.add(null);
            return;
        }

        LayoutPreference graph = new LayoutPreference(context, R.layout.curve);
        CurveView view = graph.findViewById(R.id.curve);
        TextView label = graph.findViewById(R.id.point);
        view.setEnabled(custom);
        // 預設檔位直接顯示該檔的值，不依賴核心當下回報
        if (profile != Tuning.PROFILE_CUSTOM) {
            for (Tuning.Point p : points) {
                p.current = profile == Tuning.PROFILE_FB48 || profile == Tuning.PROFILE_UV ? p.fb48 : p.stock;
            }
        }
        view.setPoints(points, i -> {
            Tuning.Point p = points.get(i);
            label.setText(getString(R.string.curve_point, p.mhz, p.current / 1000,
                    p.stock / 1000));
        });
        category.addPreference(graph);
        mViews.add(view);

        List<Long> freqs = Tuning.frequencies(domain);
        CharSequence[] entries = new CharSequence[freqs.size() + 1];
        CharSequence[] values = new CharSequence[freqs.size() + 1];
        entries[0] = getString(R.string.no_limit);
        values[0] = "0";
        for (int i = 0; i < freqs.size(); i++) {
            long f = freqs.get(freqs.size() - 1 - i);
            entries[i + 1] = (f / (domain == Tuning.GPU ? 1000000 : 1000)) + " MHz";
            values[i + 1] = Long.toString(f);
        }
        ListPreference max = new ListPreference(context);
        max.setKey("max_list" + domain);
        max.setPersistent(false);
        max.setTitle(R.string.max_freq);
        max.setDialogTitle(R.string.max_freq);
        max.setEntries(entries);
        max.setEntryValues(values);
        max.setValue(Long.toString(Tuning.prefs(context).getLong("max" + domain, 0)));
        max.setSummary(max.getEntry() != null ? max.getEntry() : entries[0]);
        max.setEnabled(custom);
        max.setOnPreferenceChangeListener((p, value) -> {
            change(Tuning.prefs(context).edit()
                    .putLong("max" + domain, Long.parseLong((String) value)));
            return true;
        });
        category.addPreference(max);
    }

    private void select(String key, int profile) {
        Context context = requireContext();
        // 先把舊版的共用檔位拆成兩個，另一邊才不會被預設值蓋掉
        change(Tuning.prefs(context).edit()
                .putInt(Tuning.KEY_CPU, Tuning.cpuProfile(context))
                .putInt(Tuning.KEY_GPU, Tuning.gpuProfile(context))
                .putInt(key, profile));
    }

    /** 儲存並套用；原廠以外的設定要在時限內確認，否則回到原廠。 */
    private void change(SharedPreferences.Editor editor) {
        Context context = requireContext();
        editor.putBoolean("pending", true).commit();
        if (!Tuning.apply(context)) {
            Toast.makeText(context, R.string.apply_failed, Toast.LENGTH_LONG).show();
        }
        if (Tuning.isStock(context)) {
            Tuning.prefs(context).edit().putBoolean("pending", false).commit();
            refresh();
            return;
        }
        confirm(context);
    }

    private void confirm(Context context) {
        DialogInterface.OnClickListener keep = (d, w) -> {
            mTimer.cancel();
            Tuning.prefs(context).edit().putBoolean("pending", false).commit();
            refresh();
        };
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(R.string.keep_title)
                .setMessage(getString(R.string.keep_message, CONFIRM_SECONDS))
                .setCancelable(false)
                .setPositiveButton(R.string.keep, keep)
                .setNegativeButton(R.string.revert, (d, w) -> {
                    mTimer.cancel();
                    Tuning.revertToStock(context);
                    refresh();
                })
                .show();
        mTimer = new CountDownTimer(CONFIRM_SECONDS * 1000, 1000) {
            @Override
            public void onTick(long left) {
                dialog.setMessage(context.getString(R.string.keep_message, (int) (left / 1000)));
            }

            @Override
            public void onFinish() {
                dialog.dismiss();
                Tuning.revertToStock(context);
                refresh();
            }
        }.start();
    }

    private void refresh() {
        // 超頻切換會改變可用頻率，整頁重建
        if (isAdded()) {
            getListView().post(this::build);
        }
    }
}
