package com.sonymobile.customizationselector;

import android.app.AlertDialog;
import android.content.Context;
import android.os.PowerManager;
import android.view.WindowManager;

import java.io.IOException;

public class ImsSwitcher {

    private static final String TAG = "IMS_Switcher";

    private final Context context;

    public ImsSwitcher(Context context) {
        this.context = context;
    }

    public void switchOffIMS() {
        CSLog.d(TAG, "switching IMS OFF");
        try {
            String currentModem = ModemSwitcher.getCurrentModemConfig().replace(ModemSwitcher.MODEM_FS_PATH, "");
            if (CommonUtil.isModemDefault(currentModem)) {
                AlertDialog.Builder builder = new AlertDialog.Builder(context, R.style.AppDialog);
                builder.setMessage("Your modem is already default, no reboot required");
                builder.setPositiveButton("OK", (dialogInterface, i) -> dialogInterface.dismiss());
                AlertDialog dialog = builder.create();
                dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG);
                if (!dialog.isShowing()) {
                    dialog.show();
                }
            } else {
                applyModem(OperatorMcc.defaultModemFile());
            }
        } catch (IOException e) {
            CSLog.e(TAG, "ERROR: ", e);
        }
    }

    private void applyModem(String modem) {
        CSLog.d(TAG, "Turning to default to: " + modem);

        String path = ModemSwitcher.MODEM_FS_PATH + modem;
        if (!new ModemSwitcher().setModemConfiguration(path)) {
            return;
        }
        if (!ModemHotApplier.canHotApply(context)) {
            reboot();
            return;
        }
        ModemHotApplier.applyAsync(context, path, success -> {
            if (!success) {
                reboot();
            }
        });
    }

    private void reboot() {
        context.getSystemService(PowerManager.class).reboot(context.getString(R.string.reboot_reason_modem_debug));
    }
}
