/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * Wrapper around the Qualcomm keymaster 3.0 HAL (impl-qti).
 *
 * The legacy Qualcomm implementation clamps the input of finish() to 16 KiB
 * and silently drops the rest, although IKeymasterDevice requires finish()
 * to consume all input or fail with INVALID_INPUT_LENGTH. Signing anything
 * larger (e.g. the odsign digest list) therefore yields a signature over the
 * first 16 KiB only.
 *
 * update() reports how much input it consumed and works correctly, so large
 * finish() input is fed through update() first, the same way the AOSP
 * keymaster1 passthrough does. All other calls are forwarded unchanged.
 */

#define LOG_TAG "android.hardware.keymaster@3.0-service.yoshino"

#include <dlfcn.h>

#include <algorithm>

#include <vector>

#include <android-base/logging.h>
#include <android/hardware/keymaster/3.0/IKeymasterDevice.h>
#include <hidl/HidlTransportSupport.h>

using ::android::OK;
using ::android::sp;
using ::android::hardware::configureRpcThreadpool;
using ::android::hardware::hidl_string;
using ::android::hardware::hidl_vec;
using ::android::hardware::joinRpcThreadpool;
using ::android::hardware::Return;
using ::android::hardware::keymaster::V3_0::ErrorCode;
using ::android::hardware::keymaster::V3_0::IKeymasterDevice;
using ::android::hardware::keymaster::V3_0::KeyCharacteristics;
using ::android::hardware::keymaster::V3_0::KeyFormat;
using ::android::hardware::keymaster::V3_0::KeyParameter;
using ::android::hardware::keymaster::V3_0::KeyPurpose;
using ::android::hardware::keymaster::V3_0::Tag;

namespace {

constexpr char kImplLib[] = "/vendor/lib64/hw/android.hardware.keymaster@3.0-impl-qti.so";

// Largest input the Qualcomm finish() handles in one call.
constexpr size_t kMaxFinishInput = 16384;

class KeymasterDevice : public IKeymasterDevice {
  public:
    explicit KeymasterDevice(const sp<IKeymasterDevice>& dev) : mDev(dev) {}

    Return<void> getHardwareFeatures(getHardwareFeatures_cb cb) override {
        return mDev->getHardwareFeatures(cb);
    }
    Return<ErrorCode> addRngEntropy(const hidl_vec<uint8_t>& data) override {
        return mDev->addRngEntropy(data);
    }
    Return<void> generateKey(const hidl_vec<KeyParameter>& keyParams,
                             generateKey_cb cb) override {
        return mDev->generateKey(keyParams, cb);
    }
    Return<void> getKeyCharacteristics(const hidl_vec<uint8_t>& keyBlob,
                                       const hidl_vec<uint8_t>& clientId,
                                       const hidl_vec<uint8_t>& appData,
                                       getKeyCharacteristics_cb cb) override {
        return mDev->getKeyCharacteristics(keyBlob, clientId, appData, cb);
    }
    Return<void> importKey(const hidl_vec<KeyParameter>& params, KeyFormat keyFormat,
                           const hidl_vec<uint8_t>& keyData, importKey_cb cb) override {
        return mDev->importKey(params, keyFormat, keyData, cb);
    }
    Return<void> exportKey(KeyFormat keyFormat, const hidl_vec<uint8_t>& keyBlob,
                           const hidl_vec<uint8_t>& clientId, const hidl_vec<uint8_t>& appData,
                           exportKey_cb cb) override {
        return mDev->exportKey(keyFormat, keyBlob, clientId, appData, cb);
    }
    Return<void> attestKey(const hidl_vec<uint8_t>& keyToAttest,
                           const hidl_vec<KeyParameter>& attestParams,
                           attestKey_cb cb) override {
        return mDev->attestKey(keyToAttest, attestParams, cb);
    }
    Return<void> upgradeKey(const hidl_vec<uint8_t>& keyBlobToUpgrade,
                            const hidl_vec<KeyParameter>& upgradeParams,
                            upgradeKey_cb cb) override {
        return mDev->upgradeKey(keyBlobToUpgrade, upgradeParams, cb);
    }
    Return<ErrorCode> deleteKey(const hidl_vec<uint8_t>& keyBlob) override {
        return mDev->deleteKey(keyBlob);
    }
    Return<ErrorCode> deleteAllKeys() override { return mDev->deleteAllKeys(); }
    Return<ErrorCode> destroyAttestationIds() override { return mDev->destroyAttestationIds(); }
    Return<void> begin(KeyPurpose purpose, const hidl_vec<uint8_t>& key,
                       const hidl_vec<KeyParameter>& inParams, begin_cb cb) override {
        return mDev->begin(purpose, key, inParams, cb);
    }
    Return<void> update(uint64_t operationHandle, const hidl_vec<KeyParameter>& inParams,
                        const hidl_vec<uint8_t>& input, update_cb cb) override {
        return mDev->update(operationHandle, inParams, input, cb);
    }
    Return<ErrorCode> abort(uint64_t operationHandle) override {
        return mDev->abort(operationHandle);
    }

    Return<void> finish(uint64_t operationHandle, const hidl_vec<KeyParameter>& inParams,
                        const hidl_vec<uint8_t>& input, const hidl_vec<uint8_t>& signature,
                        finish_cb cb) override {
        if (input.size() <= kMaxFinishInput) {
            return mDev->finish(operationHandle, inParams, input, signature, cb);
        }
        return chunkedFinish(operationHandle, inParams, input, signature, cb);
    }

  private:
    Return<void> chunkedFinish(uint64_t operationHandle, const hidl_vec<KeyParameter>& inParams,
                               const hidl_vec<uint8_t>& input,
                               const hidl_vec<uint8_t>& signature, finish_cb cb) {
        std::vector<KeyParameter> params(inParams.begin(), inParams.end());
        std::vector<KeyParameter> outParams;
        std::vector<uint8_t> output;
        size_t offset = 0;

        while (offset < input.size()) {
            hidl_vec<uint8_t> chunk;
            chunk.setToExternal(const_cast<uint8_t*>(input.data()) + offset,
                                input.size() - offset);

            ErrorCode error = ErrorCode::UNKNOWN_ERROR;
            uint32_t consumed = 0;
            auto ret = mDev->update(
                    operationHandle, params, chunk,
                    [&](ErrorCode e, uint32_t c, const hidl_vec<KeyParameter>& op,
                        const hidl_vec<uint8_t>& out) {
                        error = e;
                        consumed = c;
                        if (e != ErrorCode::OK) return;
                        outParams.insert(outParams.end(), op.begin(), op.end());
                        output.insert(output.end(), out.begin(), out.end());
                    });
            if (!ret.isOk()) return ret;
            if (error != ErrorCode::OK) {
                cb(error, {}, {});
                return Return<void>();
            }

            // Associated data may only be supplied once.
            params.erase(std::remove_if(params.begin(), params.end(),
                                        [](const KeyParameter& p) {
                                            return p.tag == Tag::ASSOCIATED_DATA;
                                        }),
                         params.end());

            if (consumed == 0 || consumed > input.size() - offset) {
                LOG(ERROR) << "update() consumed " << consumed << " of "
                           << input.size() - offset << " bytes";
                mDev->abort(operationHandle);
                cb(ErrorCode::INVALID_INPUT_LENGTH, {}, {});
                return Return<void>();
            }
            offset += consumed;
        }

        return mDev->finish(operationHandle, params, hidl_vec<uint8_t>(), signature,
                            [&](ErrorCode e, const hidl_vec<KeyParameter>& op,
                                const hidl_vec<uint8_t>& out) {
                                if (e != ErrorCode::OK) {
                                    cb(e, {}, {});
                                    return;
                                }
                                outParams.insert(outParams.end(), op.begin(), op.end());
                                output.insert(output.end(), out.begin(), out.end());
                                cb(e, outParams, output);
                            });
    }

    sp<IKeymasterDevice> mDev;
};

}  // namespace

int main() {
    void* handle = dlopen(kImplLib, RTLD_NOW);
    if (!handle) {
        LOG(FATAL) << "Failed to load " << kImplLib << ": " << dlerror();
    }
    auto fetch = reinterpret_cast<IKeymasterDevice* (*)(const char*)>(
            dlsym(handle, "HIDL_FETCH_IKeymasterDevice"));
    if (!fetch) {
        LOG(FATAL) << "HIDL_FETCH_IKeymasterDevice not found: " << dlerror();
    }
    sp<IKeymasterDevice> impl = fetch("default");
    if (!impl) {
        LOG(FATAL) << "Failed to get the Qualcomm keymaster device";
    }

    configureRpcThreadpool(1, true /* callerWillJoin */);

    sp<IKeymasterDevice> device = new KeymasterDevice(impl);
    if (device->registerAsService() != OK) {
        LOG(FATAL) << "Failed to register the keymaster service";
    }

    joinRpcThreadpool();
    return 1;  // joinRpcThreadpool() should never return
}
