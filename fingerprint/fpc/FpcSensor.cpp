/* SPDX-License-Identifier: Apache-2.0 */
/* yoshino FPC1145 後端：以 sonyxperiadev r-mr1 的 FPC 程式實作 sensor::Sensor */

#include <string.h>
#include <sys/eventfd.h>
#include <unistd.h>

#include <atomic>
#include <mutex>
#include <string>

#include "fpc/UInput.h"
extern "C" {
#include "fpc/common.h"
#include "fpc/fpc_imp.h"
}

#include "sensor/Sensor.h"
#include "sensor/TemplateDir.h"

#define LOG_TAG FP_LOG_TAG("FPC")
#include "util/Log.h"

namespace fpc {

namespace {

// fpc_capture_image() 的特殊回傳值
constexpr int kCaptureGood = 0;
constexpr int kCaptureTooFast = 5;
constexpr int kCaptureFingerStillOn = 1000;

sensor::Acquired ToAcquired(int status) {
    switch (status) {
        case 0:
            return sensor::Acquired::kGood;
        case 1:
            return sensor::Acquired::kPartial;
        case 3:
            return sensor::Acquired::kDirty;
        case 5:
            return sensor::Acquired::kTooFast;
        default:
            return sensor::Acquired::kInsufficient;
    }
}

class FpcSensor : public sensor::Sensor {
   public:
    FpcSensor() : mIdleFd(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)) {
        if (fpc_init(&mFpc, mIdleFd) < 0)
            LOG(FATAL) << "Could not init FPC device";
    }

    std::string GetHardwareVersion() const override {
        return "FPC1145";
    }

    void SetSkipLiftWait(bool skip) override {
        mSkipLift = skip;
    }

    sensor::Outcome Enroll(int32_t userId, const hw_auth_token_t &hat,
                           sensor::SensorListener &listener,
                           sensor::CancelToken &token) override {
        std::lock_guard lock(mMutex);
        if (Load(userId))
            return sensor::Outcome::kFailed;

        fpc_fingerprint_index_t prints{};
        if (!fpc_get_print_index(mFpc, &prints) && prints.print_count >= MAX_FINGERPRINTS)
            return sensor::Outcome::kNoSpace;

        hw_auth_token_t copy = hat;
        if (fpc_verify_auth_challenge(mFpc, &copy, sizeof(copy)))
            return sensor::Outcome::kFailed;

        if (!Begin(token))
            return sensor::Outcome::kFailed;
        if (fpc_enroll_start(mFpc, 0) < 0)
            return End(sensor::Outcome::kFailed);

        while (!token.IsCanceled()) {
            const int status = fpc_capture_image(mFpc, true);
            if (status < 0)
                return End(sensor::Outcome::kFailed);
            if (token.IsCanceled())
                break;
            if (status > kCaptureTooFast)
                continue;

            listener.OnAcquired(ToAcquired(status));
            if (status != kCaptureGood)
                continue;

            uint32_t remaining = 0;
            const int step = fpc_enroll_step(mFpc, &remaining);
            if (step < 0)
                return End(sensor::Outcome::kFailed);
            if (step > 0) {
                if (remaining > 0)
                    listener.OnEnrollProgress(0, remaining);
                continue;
            }

            uint32_t fid = 0;
            if (fpc_enroll_end(mFpc, &fid) < 0 || Store())
                return End(sensor::Outcome::kFailed);
            listener.OnEnrollProgress(fid, 0);
            return End(sensor::Outcome::kDone);
        }

        return End(sensor::Outcome::kCanceled);
    }

    sensor::Outcome Authenticate(int32_t userId, uint64_t operationId,
                                 sensor::SensorListener &listener,
                                 sensor::CancelToken &token) override {
        std::lock_guard lock(mMutex);
        if (Load(userId) || fpc_set_auth_challenge(mFpc, operationId) < 0 || !Begin(token))
            return sensor::Outcome::kFailed;

        fpc_auth_start(mFpc);

        // 只有第一次取像可以略過等待抬手
        bool first = true;
        while (!token.IsCanceled()) {
            const bool skip = first && mSkipLift.exchange(false);
            const int status = fpc_capture_image(mFpc, !skip);
            // 手指還沒抬起時仍算第一次，讓稍後才到的喚醒通知可以生效
            if (status != kCaptureFingerStillOn)
                first = false;
            if (status < 0)
                return End(sensor::Outcome::kFailed);
            if (token.IsCanceled())
                break;
            if (status > kCaptureTooFast)
                continue;

            listener.OnAcquired(ToAcquired(status));
            if (status != kCaptureGood)
                continue;

            uint32_t fid = 0;
            const int step = fpc_auth_step(mFpc, &fid);
            // 安全晶片出錯不是指紋不符：和上游 HIDL 版一樣重新初始化後繼續等手指
            if (step < 0 && step != -EAGAIN) {
                LOGE("auth step failed: {}, reinitializing the TZ app", step);
                if (!Reinit(userId) || fpc_set_auth_challenge(mFpc, operationId) < 0 ||
                    !Begin(token))
                    return End(sensor::Outcome::kFailed);
                continue;
            }
            // 比對不符也要呼叫：TA 在這裡結束本次辨識，略過的話之後可能一直回錯誤
            if (step >= 0) {
                const int changed = fpc_update_template(mFpc);
                if (changed < 0)
                    LOGE("Error updating template: {}", changed);
                else if (changed && Store())
                    LOGE("Error storing database");
            }

            if (step < 0 || fid == 0) {
                listener.OnAuthRejected();
                continue;
            }

            hw_auth_token_t hat;
            memset(&hat, 0, sizeof(hat));
            if (operationId)
                fpc_get_hw_auth_obj(mFpc, &hat, sizeof(hat));
            listener.OnAuthAccepted(fid, hat);
            return End(sensor::Outcome::kDone);
        }

        return End(sensor::Outcome::kCanceled);
    }

    int Enumerate(int32_t userId, std::vector<uint32_t> &fids) override {
        std::lock_guard lock(mMutex);
        fpc_fingerprint_index_t prints{};
        if (Load(userId) || fpc_get_print_index(mFpc, &prints))
            return -EIO;

        fids.assign(prints.prints, prints.prints + prints.print_count);
        return 0;
    }

    int Remove(int32_t userId, uint32_t fid) override {
        std::lock_guard lock(mMutex);
        if (Load(userId) || fpc_del_print_id(mFpc, fid))
            return -EIO;

        return Store();
    }

    uint64_t GetAuthenticatorId(int32_t userId) override {
        std::lock_guard lock(mMutex);
        return Load(userId) ? 0 : static_cast<uint64_t>(fpc_load_db_id(mFpc));
    }

    int GenerateChallenge(int64_t &challenge) override {
        std::lock_guard lock(mMutex);
        challenge = fpc_load_auth_challenge(mFpc);
        return challenge ? 0 : -EIO;
    }

   private:
    bool Begin(sensor::CancelToken &token) {
        // 讓等待手指的 epoll 能被這次操作的取消訊號叫醒
        if (fpc_event_set_fd(&mFpc->event, token.GetFd()))
            return false;

        return fpc_set_power(&mFpc->event, FPC_PWRON) >= 0;
    }

    sensor::Outcome End(sensor::Outcome outcome) {
        if (fpc_set_power(&mFpc->event, FPC_PWROFF) < 0)
            LOGE("Error stopping device");
        fpc_event_set_fd(&mFpc->event, mIdleFd);
        return outcome;
    }

    /** 把使用者的指紋資料庫載入 TZ app；沒有就建立空的。 */
    int Load(int32_t userId) {
        if (userId == mUserId)
            return 0;

        const std::string dir = sensor::TemplateDir(userId);
        sensor::EnsureTemplateDir(dir);
        mPath = dir + "/user.db";

        const bool exists = !access(mPath.c_str(), F_OK);
        int rc = exists ? fpc_load_user_db(mFpc, mPath.data()) : fpc_load_empty_db(mFpc);
        if (!rc)
            rc = fpc_set_gid(mFpc, userId);
        if (!rc && !exists && !(rc = Store()))
            rc = fpc_load_user_db(mFpc, mPath.data());
        if (rc) {
            LOGE("Failed to load {}: {}", mPath, rc);
            return rc;
        }

        LOGI("Loaded {}", mPath);
        mUserId = userId;
        return 0;
    }

    bool Reinit(int32_t userId) {
        if (fpc_close(&mFpc) < 0)
            LOG(FATAL) << "Could not close FPC device";
        sleep(1);
        if (fpc_init(&mFpc, mIdleFd) < 0)
            LOG(FATAL) << "Could not init FPC device";
        mUserId = -1;
        return !Load(userId);
    }

    int Store() {
        return fpc_store_user_db(mFpc, mPath.data());
    }

    std::mutex mMutex;
    fpc_imp_data *mFpc = nullptr;
    int mIdleFd;
    int32_t mUserId = -1;
    std::string mPath;
    std::atomic<bool> mSkipLift{false};
};

}  // namespace

std::shared_ptr<sensor::Sensor> Probe() {
    if (access("/dev/fingerprint", F_OK))
        return nullptr;

    return std::make_shared<FpcSensor>();
}

}  // namespace fpc
