package com.sonymobile.customizationselector;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Applies a queued Sony modem configuration live without rebooting Android,
 * without toggling Aeroplane Mode, and without disabling Wi-Fi or Bluetooth.
 *
 * Uses TelephonyManager.setSimPowerStateForSlot for UICC-only SIM tray
 * reprobing, TelephonyRegistryManager.notifyCarrierNetworkChange so SystemUI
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
    private static final String STATE_REPROBE = "reprobe";
    private static final String STATE_DONE = "done";

    private static final long UICC_POWER_TIMEOUT_MS = 3500;
    private static final long UICC_POWER_OFF_HOLD_MS = 150;
    private static final long UICC_POWER_UP_INITIAL_DELAY_MS = 250;
    private static final long UICC_SETTLE_TIMEOUT_MS = 3000;
    private static final long UICC_SETTLE_POLL_MS = 150;
    private static final long INIT_HOT_APPLY_TIMEOUT_MS = 15000;
    private static final long INIT_POLL_INTERVAL_MS = 100;
    private static final long MODEM_BOOT_SETTLE_MS = 1200;
    private static final long REPROBE_SETTLE_MS = 400;
    private static final long CARRIER_CHANGE_MIN_HOLD_MS = 3000;
    private static final long CARRIER_CHANGE_UI_TIMEOUT_MS = 35000;
    private static final long RESTART_DETACH_DELAY_MS = 5000;
    private static final long RESTART_REGISTER_TIMEOUT_MS = 60000;
    private static final int DATA_RESTORE_ATTEMPTS = 4;
    private static final long DATA_RESTORE_DELAY_MS = 3000;
    private static final long DATA_RESTORE_WAIT_MS = 8000;
    private static final long IMS_CHECK_DELAY_MS = 10000;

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
    private static ConnectivityManager.NetworkCallback sImsNetworkCallback;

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
     * Reprobes the SIM slot after a physical tray insertion without rebooting
     * Android and without toggling Aeroplane Mode, Wi-Fi, or Bluetooth.
     */
    public static void reprobeSimAsync(Context context) {
        final Context appContext = context.getApplicationContext();
        new Thread(() -> reprobeSimSync(appContext), "ModemSimReprobe").start();
    }

    private static void reprobeSimSync(Context appContext) {
        if (!canHotApply(appContext)) {
            return;
        }
        if (!sApplying.compareAndSet(false, true)) {
            CSLog.w(TAG, "Modem operation already in progress; skipping SIM reprobe");
            return;
        }

        sPendingEvaluation.set(false);
        beginCarrierNetworkChange(appContext);

        try {
            if (tryUiccPowerCycle(appContext)) {
                CSLog.i(TAG, "Zero-disruption UICC power cycle succeeded");
                TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
                if (tm != null && tm.getSimState() == TelephonyManager.SIM_STATE_ABSENT) {
                    endCarrierNetworkChange(appContext);
                } else {
                    recoverAfterSimInsert(appContext);
                }
                return;
            }

            CSLog.i(TAG, "UICC power cycle did not settle; falling back to modem subsystem reprobe");
            if (!STATE_IDLE.equals(SystemProperties.get(PROP_HOT_APPLY_REQ, STATE_IDLE))) {
                SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
                sleepUninterruptibly(INIT_POLL_INTERVAL_MS);
            }
            SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_REPROBE);
            if (!waitForInitDone()) {
                CSLog.e(TAG, "Timed out waiting for init SIM reprobe completion (state="
                        + SystemProperties.get(PROP_HOT_APPLY_STATE, "") + ")");
            } else {
                CSLog.i(TAG, "Init SIM reprobe completed");
                recoverAfterSimInsert(appContext);
            }
            SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
            sleepUninterruptibly(REPROBE_SETTLE_MS);
        } catch (Exception e) {
            CSLog.e(TAG, "Exception during SIM reprobe", e);
        } finally {
            try {
                if (!STATE_IDLE.equals(SystemProperties.get(PROP_HOT_APPLY_REQ, STATE_IDLE))) {
                    SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
                }
            } catch (Exception ignored) {
            }
            sApplying.set(false);
            triggerPendingEvaluationIfNeeded(appContext);
        }
    }

    /**
     * 實際插回 SIM 後，IMS 的網路要求會在幾秒後被取消且不再提出，VoLTE 因此不會回來。
     * 恢復行動數據後若 IMS 仍未註冊，由本程式提出 IMS 網路要求並保留到下次拔卡。
     */
    private static void recoverAfterSimInsert(Context appContext) {
        restoreMobileData(appContext);
        requestImsIfUnregistered(appContext);
    }

    /**
     * 開機時等行動數據第一次連上，再比照插回 SIM 的做法處理。
     * 不可在行動數據連上前就提出 IMS 網路要求，否則基頻不會註冊 IMS。
     */
    static void ensureImsAfterBoot(Context context) {
        Context appContext = context.getApplicationContext();
        ConnectivityManager cm = appContext.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return;
        }
        NetworkRequest cellular = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        cm.registerNetworkCallback(cellular, new ConnectivityManager.NetworkCallback() {
            private boolean mHandled;

            @Override
            public void onAvailable(Network network) {
                if (mHandled) {
                    return;
                }
                mHandled = true;
                cm.unregisterNetworkCallback(this);
                new Thread(() -> requestImsIfUnregistered(appContext), "ImsBootCheck").start();
            }
        });
    }

    private static void requestImsIfUnregistered(Context appContext) {
        sleepUninterruptibly(IMS_CHECK_DELAY_MS);

        TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
        int subId = CommonUtil.getDefaultSubId(appContext);
        if (tm == null || !SubscriptionManager.isUsableSubIdValue(subId)) {
            return;
        }
        try {
            if (!tm.createForSubscriptionId(subId).isImsRegistered(subId)) {
                holdImsNetwork(appContext);
            }
        } catch (RuntimeException e) {
            CSLog.w(TAG, "Failed to request IMS network: " + e);
        }
    }

    private static synchronized void holdImsNetwork(Context appContext) {
        ConnectivityManager cm = appContext.getSystemService(ConnectivityManager.class);
        if (cm == null || sImsNetworkCallback != null) {
            return;
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_IMS)
                .build();
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                CSLog.i(TAG, "IMS network available: " + network);
            }
        };
        CSLog.i(TAG, "Requesting IMS network");
        cm.requestNetwork(request, callback);
        sImsNetworkCallback = callback;
    }

    /** 拔卡時釋放保留的 IMS 網路要求。 */
    static synchronized void releaseImsNetwork(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null || sImsNetworkCallback == null) {
            return;
        }
        CSLog.i(TAG, "Releasing IMS network request");
        cm.unregisterNetworkCallback(sImsNetworkCallback);
        sImsNetworkCallback = null;
    }

    /**
     * 單卡機插回 SIM 後，框架不一定會把原有的網路要求移回卡槽，行動數據要等到
     * 有新的要求才會建立。這裡提出一個行動網路要求，連上後立即釋放。
     */
    private static void restoreMobileDataAsync(Context appContext) {
        new Thread(() -> restoreMobileData(appContext), "ModemDataRestore").start();
    }

    private static void restoreMobileData(Context appContext) {
        ConnectivityManager cm = appContext.getSystemService(ConnectivityManager.class);
        TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
        if (cm == null || tm == null) {
            return;
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        // 預設數據卡要等 SIM 載入後才會選定，太早提出的要求不會生效，所以重試
        for (int attempt = 1; attempt <= DATA_RESTORE_ATTEMPTS; attempt++) {
            sleepUninterruptibly(DATA_RESTORE_DELAY_MS);
            int subId = SubscriptionManager.getDefaultDataSubscriptionId();
            if (SubscriptionManager.isUsableSubIdValue(subId)
                    && !tm.createForSubscriptionId(subId).isDataEnabled()) {
                return;
            }
            CountDownLatch latch = new CountDownLatch(1);
            ConnectivityManager.NetworkCallback callback =
                    new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onAvailable(Network network) {
                            latch.countDown();
                        }
                    };
            try {
                cm.requestNetwork(request, callback);
                try {
                    if (latch.await(DATA_RESTORE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                        CSLog.i(TAG, "Mobile data restored (attempt " + attempt + ")");
                        return;
                    }
                } finally {
                    cm.unregisterNetworkCallback(callback);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                CSLog.w(TAG, "Failed to request mobile network: " + e);
                return;
            }
        }
        CSLog.w(TAG, "Mobile data did not come back after SIM reprobe");
    }

    /**
     * Cycles UICC slot power via RIL setSimCardPower (qcril_qmi_uim_power_down /
     * qcril_qmi_uim_power_up) without restarting MPSS.
     */
    private static boolean tryUiccPowerCycle(Context appContext) {
        TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
        if (tm == null) {
            return false;
        }
        int slotCount = Math.max(1, tm.getActiveModemCount());
        boolean allSlotsSettled = true;

        for (int slot = 0; slot < slotCount; slot++) {
            int downResult = setSimPowerStateSync(tm, slot, TelephonyManager.CARD_POWER_DOWN);
            CSLog.d(TAG, "UICC slot " + slot + " CARD_POWER_DOWN result=" + downResult);
            if (downResult != TelephonyManager.SET_SIM_POWER_STATE_SUCCESS
                    && downResult != TelephonyManager.SET_SIM_POWER_STATE_ALREADY_IN_STATE) {
                allSlotsSettled = false;
                continue;
            }

            sleepUninterruptibly(UICC_POWER_OFF_HOLD_MS);

            int upResult = setSimPowerStateSync(tm, slot, TelephonyManager.CARD_POWER_UP);
            CSLog.d(TAG, "UICC slot " + slot + " CARD_POWER_UP result=" + upResult);
            if (upResult == TelephonyManager.SET_SIM_POWER_STATE_NOT_SUPPORTED
                    || upResult == TelephonyManager.SET_SIM_POWER_STATE_MODEM_ERROR
                    || upResult < 0) {
                allSlotsSettled = false;
                continue;
            }

            if (!waitForSlotSettled(tm, slot)) {
                CSLog.w(TAG, "UICC slot " + slot + " did not settle cleanly after power cycle"
                        + " (state=" + tm.getSimState(slot) + ")");
                allSlotsSettled = false;
            }
        }
        return allSlotsSettled;
    }

    private static int setSimPowerStateSync(TelephonyManager tm, int slotIndex, int powerState) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger result = new AtomicInteger(-1);
        try {
            tm.setSimPowerStateForSlot(slotIndex, powerState, Runnable::run, res -> {
                result.set(res != null ? res : -1);
                latch.countDown();
            });
            if (!latch.await(UICC_POWER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                CSLog.w(TAG, "Timed out waiting for setSimPowerStateForSlot("
                        + slotIndex + ", " + powerState + ")");
                return -1;
            }
            return result.get();
        } catch (Exception e) {
            CSLog.w(TAG, "setSimPowerStateForSlot failed: " + e);
            return -1;
        }
    }

    private static boolean waitForSlotSettled(TelephonyManager tm, int slotIndex) {
        sleepUninterruptibly(UICC_POWER_UP_INITIAL_DELAY_MS);
        long deadline = SystemClock.elapsedRealtime() + UICC_SETTLE_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            int state = tm.getSimState(slotIndex);
            if (isCardActiveSimState(state)) {
                CSLog.d(TAG, "UICC slot " + slotIndex + " settled to active state=" + state);
                return true;
            }
            sleepUninterruptibly(UICC_SETTLE_POLL_MS);
        }
        int finalState = tm.getSimState(slotIndex);
        boolean settled = isCardActiveSimState(finalState)
                || finalState == TelephonyManager.SIM_STATE_ABSENT;
        if (settled) {
            CSLog.d(TAG, "UICC slot " + slotIndex + " settled to final state=" + finalState);
        }
        return settled;
    }

    private static boolean isCardActiveSimState(int simState) {
        return simState == TelephonyManager.SIM_STATE_READY
                || simState == TelephonyManager.SIM_STATE_PIN_REQUIRED
                || simState == TelephonyManager.SIM_STATE_PUK_REQUIRED
                || simState == TelephonyManager.SIM_STATE_NETWORK_LOCKED;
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

    /**
     * 只重啟基頻子系統（不改寫 fsg、不重開 Android），讓寫進 EFS 的設定生效。
     * 不可在主執行緒呼叫。回傳 false 代表無法重啟，或有 SIM 卻沒有重新註冊。
     */
    static boolean restartModemSync(Context context) {
        if (!canHotApply(context) || !sApplying.compareAndSet(false, true)) {
            return false;
        }
        final Context appContext = context.getApplicationContext();
        sPendingEvaluation.set(false);
        beginCarrierNetworkChange(appContext);
        boolean success = false;
        try {
            TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
            boolean hasSim = tm != null && tm.getSimState() != TelephonyManager.SIM_STATE_ABSENT;
            if (!STATE_IDLE.equals(SystemProperties.get(PROP_HOT_APPLY_REQ, STATE_IDLE))) {
                SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
                sleepUninterruptibly(INIT_POLL_INTERVAL_MS);
            }
            SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_REPROBE);
            if (waitForInitDone()) {
                // 等舊的註冊狀態消失，再確認基頻重新註冊
                sleepUninterruptibly(RESTART_DETACH_DELAY_MS);
                success = !hasSim || waitForRegistration(appContext);
            }
            CSLog.i(TAG, "Modem restart finished; success=" + success);
        } catch (Exception e) {
            CSLog.e(TAG, "Exception during modem restart", e);
        } finally {
            SystemProperties.set(PROP_HOT_APPLY_REQ, STATE_IDLE);
            sApplying.set(false);
            if (success) {
                refreshStatus(appContext);
                restoreMobileDataAsync(appContext);
            }
            endCarrierNetworkChange(appContext);
            triggerPendingEvaluationIfNeeded(appContext);
        }
        return success;
    }

    private static boolean waitForRegistration(Context appContext) {
        long deadline = SystemClock.elapsedRealtime() + RESTART_REGISTER_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            TelephonyManager tm = appContext.getSystemService(TelephonyManager.class);
            int subId = SubscriptionManager.getDefaultDataSubscriptionId();
            if (SubscriptionManager.isUsableSubIdValue(subId)) {
                tm = tm.createForSubscriptionId(subId);
            }
            if (isWwanRegistered(tm.getServiceState())) {
                return true;
            }
            sleepUninterruptibly(UICC_SETTLE_POLL_MS);
        }
        return false;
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
