package com.sonymobile.customizationselector;

import android.app.Application;
import android.provider.Settings;

/**
 * Persistent application entry point ensuring the kernel sim_detect tray
 * observer stays active from early boot without being evicted by LMKD.
 */
public class CustomizationSelectorApplication extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        SimTrayObserver.ensureStarted(this);
        ImsSnrThreshold.checkAtBoot(this);
        // 開機時 IMS 的網路要求常常很晚才提出，VoLTE 因此很慢出現
        if (Settings.System.getInt(getContentResolver(), "cs_ims", 1) != 0) {
            ModemHotApplier.ensureImsAfterBoot(this);
        }
    }
}
