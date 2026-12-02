/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <atomic>
#include <thread>
#include <vector>

#include <media/nbaio/MonoPipe.h>
#include <media/nbaio/MonoPipeReader.h>

#include <android-base/properties.h>

#include "StreamAlsaBase.h"

namespace aidl::android::hardware::audio::core {

// Extends StreamAlsaBase with a MonoPipe + dedicated I/O thread per device.
// The worker thread communicates with ALSA via a pipe, allowing the main
// transfer() call to be decoupled from the ALSA read/write latency.
// Used by StreamPrimary (and any other implementation that needs the pipe path).
class StreamAlsaMonoPipe : public StreamAlsaBase {
  public:
    StreamAlsaMonoPipe(StreamContext* context, const Metadata& metadata, int readWriteRetries);
    ~StreamAlsaMonoPipe();

    // Methods of 'DriverInterface'.
    ::android::status_t standby() override;
    ::android::status_t start() override;
    ::android::status_t transfer(void* buffer, size_t frameCount, size_t* actualFrameCount,
                                 int32_t* latencyMs) override;
    void shutdown() override;

  protected:
    // ALSA channel count for output streams; 0 keeps the stream's channel count.
    // When larger than a stereo stream, the stereo signal is copied to every channel pair
    // and a gain per pair is applied (set by the CarSoundSettings app):
    //   pair 0 (ch 1/2)  cab front   fader   vendor.audio.asiks.fader  (-1 rear .. +1 front)
    //   pair 1 (ch 3/4)  cab rear    fader
    //   pair 2+ (5/6, 7/8) living area     vendor.audio.asiks.living (0 .. 1)
    virtual unsigned getOutputHwChannelCount() { return 0; }

  private:
    void expandToHwChannels(const void* src, void* dst, size_t frames);
    void updateTargetGains();

    ::android::NBAIO_Format getPipeFormat() const;
    ::android::sp<::android::MonoPipe> makeSink(bool writeCanBlock);
    ::android::sp<::android::MonoPipeReader> makeSource(::android::MonoPipe* pipe);
    void inputIoThread(size_t idx);
    void outputIoThread(size_t idx);
    void teardownIo();

    // All fields below are only used on the worker thread.
    // Only 'libnbaio_mono' is vendor-accessible, thus no access to the multi-reader Pipe.
    std::vector<::android::sp<::android::MonoPipe>> mSinks;
    std::vector<::android::sp<::android::MonoPipeReader>> mSources;
    std::vector<std::thread> mIoThreads;
    std::atomic<bool> mIoThreadIsRunning = false;  // used by all threads

    // Channel expansion, set up in start() and used on the output I/O thread only.
    unsigned mHwChannels = 0;  // 0 = no expansion
    size_t mHwFrameSizeBytes = 0;
    ::android::base::CachedProperty mFaderProp{"vendor.audio.asiks.fader"};
    ::android::base::CachedProperty mLivingProp{"vendor.audio.asiks.living"};
    float mFader = 0.f;
    float mLiving = 1.f;
    // Linear gain per zone: 0 = cab front, 1 = cab rear, 2 = living area. Ramped per buffer.
    float mTargetGains[3] = {1.f, 1.f, 1.f};
    float mCurrentGains[3] = {1.f, 1.f, 1.f};
};

}  // namespace aidl::android::hardware::audio::core
