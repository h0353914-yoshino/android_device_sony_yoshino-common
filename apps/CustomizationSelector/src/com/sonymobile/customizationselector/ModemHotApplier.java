package com.sonymobile.customizationselector;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.telephony.AccessNetworkConstants;
import android.telephony.NetworkRegistrationInfo;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.telephony.TelephonyRegistryManager;
import android.text.TextUtils;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Applies a queued Sony modem configuration live without rebooting Android,
 * without toggling Aeroplane Mode, and without disabling Wi-Fi or Bluetooth.
 *
 * Uses TelephonyRegistryManager.notifyCarrierNetworkChange so SystemUI
 * displays the smooth carrier-switching indicator instead of the '!' cutout
 * during hot swaps, and TelephonyRegistryManager.notifyActiveDataSubIdChanged
 * so SystemUI never gets stuck on a stale activeDataSubId (-1) after a swap.
 */
public final class ModemHotApplier {

    private static final String TAG = "ModemHotApplier";

    private static final String PROP_BOOT_COMPLETED = "sys.boot_completed";
    private static final String PROP_HOT_APPLY_REQ = "sys.somc.modem.hot_apply_req";
    private static final String PROP_HOT_APPLY_STATE = "vendor.somc.modem.hot_apply_state";
    private static final String STATE_IDLE = "idle";
    private static final String STATE_APPLY = "apply";
    private static final String STATE_DONE = "done";

    private static final long INIT_HOT_APPLY_TIMEOUT_MS = 15000;
    private static final long INIT_POLL_INTERVAL_MS = 100;
    private static final long MODEM_BOOT_SETTLE_MS = 1200;
    private static final long CARRIER_CHANGE_MIN_HOLD_MS = 3000;
    private static final long CARRIER_CHANGE_UI_TIMEOUT_MS = 35000;

    private static final AtomicBoolean sApplying = new AtomicBoolean(false);
    private static final AtomicBoolean sPendingEvaluation = new AtomicBoolean(false);
    private static final AtomicBoolean sCarrierChangeActive = new AtomicBoolean(false);

    private static final Object sUiLock = new Object();
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static TelephonyManager sRegisteredTm;
    private static ServiceStateMonitor sServiceStateMonitor;
    private static int sCarrierChangeSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID;
    private static long sCarrierChangeStartedAtMs;
    private static Runnable sCarrierChangeTimeoutRunnable;

    private static final class ServiceStateMonitor extends TelephonyCallback
            implements TelephonyCallback.ServiceStateListener {
        private final Context mAppContext;

        ServiceStateMonitor(Context appContext) {
            mAppContext = appContext;
        }

        @Override
        public void onServiceStateChanged(ServiceState serviceState) {
            if (!sCarrierChangeActive.get() || sApplying.get()) {
                return;
            }
            if ((SystemClock.elapsedRealtime() - sCarrierChangeStartedAtMs)
                    < CARRIER_CHANGE_MIN_HOLD_MS) {
                return;
            }
            if (isWwanRegistered(serviceState)) {
                CSLog.i(TAG, "WWAN registered after hot swap; clearing carrier-change indicator");
                syncActiveDataSubId(mAppContext, CommonUtil.getDefaultSubId(mAppContext));
                endCarrierNetworkChange(mAppContext);
            }
        }
    }

    public interface Callback {
        void onComplete(boolean success);
    }

    private ModemHotApplier() {
    }

    /** 換完 modem 後更新狀態通知與小工具。 */
    static void refreshStatus(Context context) {
        if (StatusInfo.notificationEnabled(context)) {
            StatusInfo.notify(context);
        }
        StatusWidget.updateAll(context);
    }

    public static boolean isApplying() {
        return sApplying.get();
    }

    public static void markPendingEvaluation() {
        sPendingEvaluation.set(true);
    }

    public static boolean isCarrierChangeActive() {
        return sCarrierChangeActive.get();
    }

    /**
     * Synchronises TelephonyRegistry's active data subscription ID after a SIM
     * hot swap. On legacy RadioConfig HAL 1.x devices, PhoneSwitcher's
     * SET_PREFERRED_DATA_MODEM fails and leaves TelephonyRegistry.mActiveDataSubId
     * at -1, causing SystemUI to display a permanent '!' on the signal icon even
     * when cellular data is connected and validated.
     */
    public static void syncActiveDataSubId(Context context, int subId) {
        if (context == null || !SubscriptionManager.isUsableSubIdValue(subId)) {
            return;
        }
        try {
            if (!CommonUtil.isDefaultDataSlot(context, subId)) {
                return;
            }
            TelephonyRegistryManager trm =
                    context.getSystemService(TelephonyRegistryManager.class);
            if (trm != null) {
                trm.notifyActiveDataSubIdChanged(subId);
                CSLog.d(TAG, "Synced TelephonyRegistry activeDataSubId=" + subId);
            }
        } catch (Exception e) {
            CSLog.w(TAG, "Failed to sync activeDataSubId: " + e);
        }
    }

    /**
     * Activates AOSP's carrier-network-change status-bar indicator so SystemUI
     * shows the smooth carrier-switching animation instead of '!' during a SIM
     * swap or modem reload. Automatically clears once WWAN registers or after
     * CARRIER_CHANGE_UI_TIMEOUT_MS.
     */
    public static void beginCarrierNetworkChange(Context context) {
        if (context == null) {
            return;
        }
        final Context appContext = context.getApplicationContext();
        sCarrierChangeStartedAtMs = SystemClock.elapsedRealtime();
        sCarrierChangeActive.set(true);
        int subId = CommonUtil.getDefaultSubId(appContext);
        updateCarrierNetworkChangeUi(appContext, subId, true);
    }

    /**
     * Re-asserts the carrier-network-change indicator for a newly loaded
     * subscription ID (e.g. after swapping SIMs changes subId 2 -> 3) and
     * binds the WWAN ServiceState listener to that subscription.
     */
    public static void refreshCarrierNetworkChange(Context context, int subId) {
        if (context == null || !sCarrierChangeActive.get()) {
            return;
        }
        updateCarrierNetworkChangeUi(context.getApplicationContext(), subId, true);
    }

    public static void endCarrierNetworkChange(Context context) {
        if (context == null) {
            return;
        }
        final Context appContext = context.getApplicationContext();
        if (!sCarrierChangeActive.getAndSet(false)) {
            return;
        }
        syncActiveDataSubId(appContext, CommonUtil.getDefaultSubId(appContext));
        synchronized (sUiLock) {
            unregisterServiceStateMonitorLocked();
            if (sCarrierChangeTimeoutRunnable != null) {
                sMainHandler.removeCallbacks(sCarrierChangeTimeoutRunnable);
                sCarrierChangeTimeoutRunnable = null;
            }
            int subId = sCarrierChangeSubId;
            sCarrierChangeSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID;
            notifyRegistryCarrierChange(appContext, subId, false);
        }
    }

    private static void updateCarrierNetworkChangeUi(Context appContext, int subId, boolean active) {
        synchronized (sUiLock) {
            if (!active) {
                endCarrierNetworkChange(appContext);
                return;
            }
            sCarrierChangeSubId = subId;
            notifyRegistryCarrierChange(appContext, subId, true);

            if (sCarrierChangeTimeoutRunnable != null) {
                sMainHandler.removeCallbacks(sCarrierChangeTimeoutRunnable);
            }
            sCarrierChangeTimeoutRunnable = () -> {
                CSLog.d(TAG, "Carrier-change UI timeout elapsed; clearing indicator");
                endCarrierNetworkChange(appContext);
            };
            sMainHandler.postDelayed(sCarrierChangeTimeoutRunnable, CARRIER_CHANGE_UI_TIMEOUT_MS);

            registerServiceStateMonitorLocked(appContext, subId);
        }
    }

    private static void notifyRegistryCarrierChange(Context appContext, int subId, boolean active) {
        try {
            TelephonyRegistryManager trm =
                    appContext.getSystemService(TelephonyRegistryManager.class);
            if (trm == null) {
                return;
            }
            TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
            int slotCount = (tm != null) ? Math.max(1, tm.getActiveModemCount()) : 1;
            SubscriptionManager sm = appContext.getSystemService(SubscriptionManager.class);
            List<SubscriptionInfo> activeSubs =
                    (sm != null) ? sm.getActiveSubscriptionInfoList() : null;

            boolean notifiedSpecific = false;
            if (activeSubs != null) {
                for (SubscriptionInfo info : activeSubs) {
                    int sId = info.getSubscriptionId();
                    int slot = info.getSimSlotIndex();
                    if (SubscriptionManager.isUsableSubIdValue(sId) && slot >= 0) {
                        trm.notifyCarrierNetworkChange(slot, sId, active);
                        notifiedSpecific = true;
                    }
                }
            }
            if (SubscriptionManager.isUsableSubIdValue(subId)) {
                int slot = SubscriptionManager.getSlotIndex(subId);
                if (slot < 0) {
                    slot = 0;
                }
                trm.notifyCarrierNetworkChange(slot, subId, active);
                notifiedSpecific = true;
            }
            if (!notifiedSpecific) {
                for (int slot = 0; slot < slotCount; slot++) {
                    trm.notifyCarrierNetworkChange(
                            slot, SubscriptionManager.INVALID_SUBSCRIPTION_ID, active);
                }
            }
            CSLog.d(TAG, "notifyCarrierNetworkChange(subId=" + subId + ", active=" + active + ")");
        } catch (Exception e) {
            CSLog.w(TAG, "notifyCarrierNetworkChange failed: " + e);
        }
    }

    private static void registerServiceStateMonitorLocked(Context appContext, int subId) {
        unregisterServiceStateMonitorLocked();
        TelephonyManager baseTm = appContext.getSystemService(TelephonyManager.class);
        if (baseTm == null) {
            return;
        }
        TelephonyManager targetTm = SubscriptionManager.isUsableSubIdValue(subId)
                ? baseTm.createForSubscriptionId(subId) : baseTm;
        ServiceStateMonitor monitor = new ServiceStateMonitor(appContext);
        try {
            targetTm.registerTelephonyCallback(sMainHandler::post, monitor);
            sRegisteredTm = targetTm;
            sServiceStateMonitor = monitor;
        } catch (Exception e) {
            CSLog.w(TAG, "Failed to register ServiceStateMonitor: " + e);
        }
    }

    private static void unregisterServiceStateMonitorLocked() {
        if (sRegisteredTm != null && sServiceStateMonitor != null) {
            try {
                sRegisteredTm.unregisterTelephonyCallback(sServiceStateMonitor);
            } catch (Exception ignored) {
            }
        }
        sRegisteredTm = null;
        sServiceStateMonitor = null;
    }

    private static boolean isWwanRegistered(ServiceState ss) {
        if (ss == null) {
            return false;
        }
        if (ss.getState() == ServiceState.STATE_IN_SERVICE) {
            return true;
        }
        NetworkRegistrationInfo psWwan = ss.getNetworkRegistrationInfo(
                NetworkRegistrationInfo.DOMAIN_PS, AccessNetworkConstants.TRANSPORT_TYPE_WWAN);
        if (psWwan != null && psWwan.isRegistered()) {
            return true;
        }
        NetworkRegistrationInfo csWwan = ss.getNetworkRegistrationInfo(
                NetworkRegistrationInfo.DOMAIN_CS, AccessNetworkConstants.TRANSPORT_TYPE_WWAN);
        return csWwan != null && csWwan.isRegistered();
    }

    private static void triggerPendingEvaluationIfNeeded(Context appContext) {
        if (sPendingEvaluation.getAndSet(false)) {
            CSLog.i(TAG, "Re-triggering deferred carrier bundle evaluation after modem operation");
            try {
                Intent service = new Intent(appContext, CustomizationSelectorService.class);
                service.setAction("evaluate_action");
                appContext.startService(service);
            } catch (Exception e) {
                CSLog.w(TAG, "Failed to start deferred carrier bundle evaluation: " + e);
            }
        }
    }

    public static boolean isCallActive(Context context) {
        TelephonyManager tm = context.getSystemService(TelephonyManager.class);
        return tm != null && tm.getCallState() != TelephonyManager.CALL_STATE_IDLE;
    }

    public static boolean canHotApply(Context context) {
        return "1".equals(SystemProperties.get(PROP_BOOT_COMPLETED, "0"))
                && !isCallActive(context);
    }

    public static void applyAsync(Context context, String expectedModemPath, Callback callback) {
        final Context appContext = context.getApplicationContext();
        new Thread(() -> {
            boolean result = applySync(appContext, expectedModemPath);
            if (callback != null) {
                sMainHandler.post(() -> callback.onComplete(result));
            }
        }, "ModemHotApplier").start();
    }

    /**
     * Synchronously hot-applies the modem configuration queued in MiscTA.
     * Must not be called on the main thread.
     *
     * Does not toggle Aeroplane Mode, Wi-Fi, or Bluetooth. Uses cellular-only
     * RADIO_POWER_REASON_CARRIER pre-detach so MPSS shuts down rapidly without
     * waiting for an active LTE detach timeout, and keeps SystemUI's carrier
     * network change indicator active until WWAN re-registers.
     *
     * @param context           application or service context
     * @param expectedModemPath optional full path expected in modem_switcher_status
     * @return true if modem_switcher succeeded and the modem was restarted cleanly
     */
    public static boolean applySync(Context context, String expectedModemPath) {
        if (!"1".equals(SystemProperties.get(PROP_BOOT_COMPLETED, "0"))) {
            CSLog.w(TAG, "System boot not complete; cannot hot-apply modem");
            return false;
        }
        if (isCallActive(context)) {
            CSLog.w(TAG, "Active voice call detected; deferring modem hot-apply");
            return false;
        }
        if (!sApplying.compareAndSet(false, true)) {
            CSLog.w(TAG, "Modem hot-apply already in progress");
            return false;
        }

        sPendingEvaluation.set(false);
        final Context appContext = context.getApplicationContext();
        boolean success = false;

        beginCarrierNetworkChange(appContext);

        try {
            CSLog.i(TAG, "Starting zero-reboot hot modem apply (no Aeroplane Mode / Wi-Fi / BT toggle)");

            // Reset request/state cleanly before issuing a new apply trigger so
            // init always observes a fresh transition to "apply".
            if (!STATE_IDLE.equals(SystemProperties.get(PROP_HOT_APPLY_REQ, STATE_IDLE))) {
                SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
                sleepUninterruptibly(INIT_POLL_INTERVAL_MS);
            }

            SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_APPLY);
            if (!waitForInitDone()) {
                CSLog.e(TAG, "Timed out waiting for init modem hot-apply completion (state="
                        + SystemProperties.get(PROP_HOT_APPLY_STATE, "") + ")");
                return false;
            }
            SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);

            success = verifyModemApplied(expectedModemPath);
            CSLog.i(TAG, "Init hot-apply completed; verification=" + success);

            sleepUninterruptibly(MODEM_BOOT_SETTLE_MS);
            return success;
        } catch (Exception e) {
            CSLog.e(TAG, "Exception during hot modem apply", e);
            return false;
        } finally {
            try {
                if (!STATE_IDLE.equals(SystemProperties.get(PROP_HOT_APPLY_REQ, STATE_IDLE))) {
                    SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
                }
            } catch (Exception e) {
                CSLog.w(TAG, "Failed to reset hot-apply request property to idle: " + e);
            }

            sApplying.set(false);
            if (success) {
                try {
                    refreshStatus(appContext);
                } catch (Exception e) {
                    CSLog.w(TAG, "Failed to update status notification: " + e);
                }
            } else {
                endCarrierNetworkChange(appContext);
            }
            triggerPendingEvaluationIfNeeded(appContext);
        }
    }

    private static boolean waitForInitDone() {
        long deadline = SystemClock.elapsedRealtime() + INIT_HOT_APPLY_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (STATE_DONE.equals(SystemProperties.get(PROP_HOT_APPLY_STATE, ""))) {
                return true;
            }
            sleepUninterruptibly(INIT_POLL_INTERVAL_MS);
        }
        return STATE_DONE.equals(SystemProperties.get(PROP_HOT_APPLY_STATE, ""));
    }

    private static boolean verifyModemApplied(String expectedModemPath) {
        ModemSwitcher switcher = new ModemSwitcher();
        if (!switcher.isModemStatusSuccess()) {
            CSLog.e(TAG, "modem_switcher_status did not report success");
            return false;
        }
        if (TextUtils.isEmpty(expectedModemPath)) {
            return true;
        }
        try {
            String current = ModemSwitcher.getCurrentModemConfig();
            boolean matches = expectedModemPath.equalsIgnoreCase(current);
            CSLog.d(TAG, "verifyModemApplied: expected=" + expectedModemPath + ", current=" + current);
            return matches;
        } catch (IOException e) {
            CSLog.e(TAG, "Unable to read current modem after hot-apply", e);
            return false;
        }
    }

    private static void sleepUninterruptibly(long millis) {
        long end = SystemClock.elapsedRealtime() + millis;
        while (true) {
            long remaining = end - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                return;
            }
            try {
                Thread.sleep(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
