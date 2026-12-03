/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * hailo_detector - AIDL service (vendor.asiks.hailo.IHailoDetector/default) that runs an object
 * detection model on the Hailo-8 through libhailort.
 *
 * libhailort is loaded with dlopen so the binary does not depend on it at build time. The runtime is
 * brought up in a background thread (the accelerator may not be ready when the service starts) and the
 * state is published in the property vendor.hailo.detector.
 *
 * The model must have an on-chip NMS post-process with the user output format NMS_BY_CLASS (float32),
 * which is what the Hailo Model Zoo yolov8 HEFs provide. Further models listed in extra_models
 * (hailo_service.conf) run on every frame too; detect() returns the detections of all models.
 */
#define LOG_TAG "hailo_detector"

#include <aidl/vendor/asiks/hailo/BnHailoDetector.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <android/log.h>
#include <dlfcn.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "hailo/hailort.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

using aidl::vendor::asiks::hailo::Detection;
using aidl::vendor::asiks::hailo::IHailoDetector;

namespace {

constexpr const char* kConfPath = "/vendor/etc/hailo/hailo_service.conf";
constexpr const char* kStateProp = "vendor.hailo.detector";
constexpr int kMaxFrameBytes = 64 * 1024 * 1024;

const char* const kCocoLabels[80] = {
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
    "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog",
    "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella",
    "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite",
    "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
    "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
    "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch", "potted plant",
    "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone",
    "microwave", "oven", "toaster", "sink", "refrigerator", "book", "clock", "vase", "scissors",
    "teddy bear", "hair drier", "toothbrush"};

void setState(const std::string& value) { __system_property_set(kStateProp, value.substr(0, 90).c_str()); }

// Model of every image (COCO); also the fallback when the configured model is not installed.
constexpr const char* kDefaultModel = "/vendor/etc/hailo/models/default.hef";

struct Config {
    std::string runtimeLibrary = "/vendor/lib64/libhailort.so";
    std::string modelPath = kDefaultModel;
    // Further models that run on every frame next to modelPath (e.g. a traffic sign model next to COCO).
    std::vector<std::string> extraModels;
};

std::vector<std::string> splitList(const std::string& value) {
    std::vector<std::string> items;
    size_t start = 0;
    while (start <= value.size()) {
        size_t end = value.find(',', start);
        if (end == std::string::npos) end = value.size();
        std::string item = value.substr(start, end - start);
        item.erase(0, item.find_first_not_of(' '));
        while (!item.empty() && item.back() == ' ') item.pop_back();
        if (!item.empty()) items.push_back(item);
        start = end + 1;
    }
    return items;
}

Config loadConfig() {
    Config cfg;
    std::ifstream in(kConfPath);
    std::string line;
    while (std::getline(in, line)) {
        if (line.empty() || line[0] == '#') continue;
        size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        std::string key = line.substr(0, eq), value = line.substr(eq + 1);
        while (!value.empty() && (value.back() == '\r' || value.back() == ' ')) value.pop_back();
        if (key == "runtime_library") cfg.runtimeLibrary = value;
        if (key == "model_path") cfg.modelPath = value;
        if (key == "extra_models") cfg.extraModels = splitList(value);
    }
    // The traffic sign HEF is git-ignored, so an image may be built without it: run the default model
    // then instead of no inference at all.
    if (access(cfg.modelPath.c_str(), R_OK) != 0 && cfg.modelPath != kDefaultModel &&
        access(kDefaultModel, R_OK) == 0) {
        LOGW("model %s not installed, using %s", cfg.modelPath.c_str(), kDefaultModel);
        cfg.modelPath = kDefaultModel;
    }
    return cfg;
}

struct HailoApi {
    decltype(&hailo_get_status_message) getStatusMessage = nullptr;
    decltype(&hailo_init_vdevice_params) initVdeviceParams = nullptr;
    decltype(&hailo_create_vdevice) createVdevice = nullptr;
    decltype(&hailo_release_vdevice) releaseVdevice = nullptr;
    decltype(&hailo_create_hef_file) createHefFile = nullptr;
    decltype(&hailo_release_hef) releaseHef = nullptr;
    decltype(&hailo_configure_vdevice) configureVdevice = nullptr;
    decltype(&hailo_make_input_vstream_params) makeInputParams = nullptr;
    decltype(&hailo_make_output_vstream_params) makeOutputParams = nullptr;
    decltype(&hailo_create_input_vstreams) createInputVstreams = nullptr;
    decltype(&hailo_create_output_vstreams) createOutputVstreams = nullptr;
    decltype(&hailo_get_input_vstream_frame_size) inputFrameSize = nullptr;
    decltype(&hailo_get_input_vstream_info) inputInfo = nullptr;
    decltype(&hailo_get_output_vstream_frame_size) outputFrameSize = nullptr;
    decltype(&hailo_get_output_vstream_info) outputInfo = nullptr;
    decltype(&hailo_vstream_write_raw_buffer) writeRaw = nullptr;
    decltype(&hailo_vstream_read_raw_buffer) readRaw = nullptr;
    decltype(&hailo_release_input_vstreams) releaseInputs = nullptr;
    decltype(&hailo_release_output_vstreams) releaseOutputs = nullptr;
};

template <typename T>
bool loadSymbol(void* lib, T& fn, const char* name) {
    fn = reinterpret_cast<T>(dlsym(lib, name));
    if (!fn) LOGE("symbol %s missing in libhailort", name);
    return fn != nullptr;
}

// One configured HEF with its vstreams, buffers and class names.
struct Model {
    std::string path;
    hailo_hef hef = nullptr;
    hailo_input_vstream in = nullptr;
    hailo_output_vstream out = nullptr;
    bool streamsCreated = false;
    size_t inSize = 0, outSize = 0;
    int inW = 0, inH = 0, numClasses = 0;
    int classOffset = 0;  // added to the class ids so the ids of all models stay unique
    std::vector<uint8_t> inBuf, outBuf;
    std::vector<std::string> labels;
    // Letterbox of the current frame (detect()).
    float scale = 1.0f;
    int padX = 0, padY = 0;
    const Model* sameInput = nullptr;  // earlier model with the same input size: its letterboxed frame is reused
};

// Owns the vdevice, the configured models and their vstreams. All methods are called with the
// HailoDetector mutex held. The first model is model_path, the others come from extra_models; all of
// them run on every frame and share the accelerator through the HailoRT model scheduler.
class Runtime {
  public:
    ~Runtime() { shutdown(); }

    // Returns an empty string on success, otherwise the failure reason. Only the first model is
    // mandatory; an extra model that does not load is logged and left out.
    std::string init(const Config& cfg) {
        shutdown();
        lib_ = dlopen(cfg.runtimeLibrary.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!lib_) return "lib_missing";
        bool ok = loadSymbol(lib_, api_.getStatusMessage, "hailo_get_status_message") &&
                  loadSymbol(lib_, api_.initVdeviceParams, "hailo_init_vdevice_params") &&
                  loadSymbol(lib_, api_.createVdevice, "hailo_create_vdevice") &&
                  loadSymbol(lib_, api_.releaseVdevice, "hailo_release_vdevice") &&
                  loadSymbol(lib_, api_.createHefFile, "hailo_create_hef_file") &&
                  loadSymbol(lib_, api_.releaseHef, "hailo_release_hef") &&
                  loadSymbol(lib_, api_.configureVdevice, "hailo_configure_vdevice") &&
                  loadSymbol(lib_, api_.makeInputParams, "hailo_make_input_vstream_params") &&
                  loadSymbol(lib_, api_.makeOutputParams, "hailo_make_output_vstream_params") &&
                  loadSymbol(lib_, api_.createInputVstreams, "hailo_create_input_vstreams") &&
                  loadSymbol(lib_, api_.createOutputVstreams, "hailo_create_output_vstreams") &&
                  loadSymbol(lib_, api_.inputFrameSize, "hailo_get_input_vstream_frame_size") &&
                  loadSymbol(lib_, api_.inputInfo, "hailo_get_input_vstream_info") &&
                  loadSymbol(lib_, api_.outputFrameSize, "hailo_get_output_vstream_frame_size") &&
                  loadSymbol(lib_, api_.outputInfo, "hailo_get_output_vstream_info") &&
                  loadSymbol(lib_, api_.writeRaw, "hailo_vstream_write_raw_buffer") &&
                  loadSymbol(lib_, api_.readRaw, "hailo_vstream_read_raw_buffer") &&
                  loadSymbol(lib_, api_.releaseInputs, "hailo_release_input_vstreams") &&
                  loadSymbol(lib_, api_.releaseOutputs, "hailo_release_output_vstreams");
        if (!ok) return "lib_error";

        if (access(cfg.modelPath.c_str(), R_OK) != 0) return "model_missing";

        // The model scheduler lets several configured network groups share the device without activating them.
        hailo_vdevice_params_t params;
        hailo_status s = api_.initVdeviceParams(&params);
        if (s != HAILO_SUCCESS) return fail("device_error", "init_vdevice_params", s);
        params.scheduling_algorithm = HAILO_SCHEDULING_ALGORITHM_ROUND_ROBIN;
        s = api_.createVdevice(&params, &vdevice_);
        if (s != HAILO_SUCCESS) return fail("device_error", "create_vdevice", s);

        models_.reserve(1 + cfg.extraModels.size());
        std::string err = addModel(cfg.modelPath);
        if (!err.empty()) return err;
        for (const std::string& path : cfg.extraModels) {
            if (access(path.c_str(), R_OK) != 0) {
                LOGE("extra model %s missing, left out", path.c_str());
                continue;
            }
            err = addModel(path);
            if (!err.empty()) LOGE("extra model %s: %s, left out", path.c_str(), err.c_str());
        }
        LOGI("%zu model(s) ready", models_.size());
        return "";
    }

    void shutdown() {
        for (Model& m : models_) releaseModel(m);
        models_.clear();
        if (vdevice_) api_.releaseVdevice(vdevice_), vdevice_ = nullptr;
        if (lib_) dlclose(lib_), lib_ = nullptr;
    }

    // Input size of the first model; frames of any size are letterboxed to every model's input.
    int inputWidth() const { return models_.empty() ? 0 : models_[0].inW; }
    int inputHeight() const { return models_.empty() ? 0 : models_[0].inH; }

    // Time the accelerator was busy with the last frame: from sending it to the first model until the
    // result of the last model was read, which is how HailoRT's own monitor defines device utilization.
    double lastInferMs() const { return lastInferMs_; }

    // Letterboxes an RGB888 frame into the input of every model, runs them and returns the detections
    // of all models.
    bool detect(const uint8_t* rgb, int w, int h, float minScore, std::vector<Detection>* out) {
        for (Model& m : models_) {
            if (!m.sameInput) letterbox(m, rgb, w, h);
        }

        // Send the frame to all models before reading, so the scheduler can switch to the next model
        // while the results of the previous one are read.
        const auto inferStart = std::chrono::steady_clock::now();
        for (Model& m : models_) {
            const Model& src = m.sameInput ? *m.sameInput : m;
            if (api_.writeRaw(m.in, src.inBuf.data(), m.inSize) != HAILO_SUCCESS) return false;
        }
        for (Model& m : models_) {
            if (api_.readRaw(m.out, m.outBuf.data(), m.outSize) != HAILO_SUCCESS) return false;
        }
        lastInferMs_ = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - inferStart).count();

        for (const Model& m : models_) parse(m.sameInput ? *m.sameInput : m, m, w, h, minScore, out);
        return true;
    }

  private:
    std::string fail(const char* reason, const char* what, hailo_status s) {
        LOGE("%s failed: %d (%s)", what, s, api_.getStatusMessage ? api_.getStatusMessage(s) : "?");
        return reason;
    }

    std::string addModel(const std::string& path) {
        models_.emplace_back();
        Model& m = models_.back();
        m.path = path;
        std::string err = configure(m);
        if (!err.empty()) {
            releaseModel(m);
            models_.pop_back();
            return err;
        }
        for (size_t i = 0; i + 1 < models_.size(); i++) {
            m.classOffset += models_[i].numClasses;
            if (!m.sameInput && models_[i].inW == m.inW && models_[i].inH == m.inH && !models_[i].sameInput) {
                m.sameInput = &models_[i];  // models_ is reserved, the pointer stays valid
            }
        }
        if (!m.sameInput) m.inBuf.assign(m.inSize, 0);
        LOGI("model ready: %s, input %dx%d, %d classes (ids %d..%d), output %zu bytes", path.c_str(), m.inW, m.inH,
             m.numClasses, m.classOffset, m.classOffset + m.numClasses - 1, m.outSize);
        return "";
    }

    std::string configure(Model& m) {
        hailo_status s = api_.createHefFile(&m.hef, m.path.c_str());
        if (s != HAILO_SUCCESS) return fail("model_error", "create_hef_file", s);
        hailo_configured_network_group groups[8];
        size_t groupCount = 8;
        s = api_.configureVdevice(vdevice_, m.hef, nullptr, groups, &groupCount);
        if (s != HAILO_SUCCESS || groupCount < 1) return fail("model_error", "configure_vdevice", s);

        hailo_input_vstream_params_by_name_t inParams[1];
        hailo_output_vstream_params_by_name_t outParams[1];
        size_t inCount = 1, outCount = 1;
        s = api_.makeInputParams(groups[0], false, HAILO_FORMAT_TYPE_AUTO, inParams, &inCount);
        if (s != HAILO_SUCCESS || inCount != 1) return fail("model_error", "single input expected", s);
        s = api_.makeOutputParams(groups[0], false, HAILO_FORMAT_TYPE_AUTO, outParams, &outCount);
        if (s != HAILO_SUCCESS || outCount != 1) return fail("model_error", "single output expected", s);
        s = api_.createInputVstreams(groups[0], inParams, 1, &m.in);
        if (s != HAILO_SUCCESS) return fail("model_error", "create_input_vstreams", s);
        s = api_.createOutputVstreams(groups[0], outParams, 1, &m.out);
        if (s != HAILO_SUCCESS) {
            api_.releaseInputs(&m.in, 1);
            return fail("model_error", "create_output_vstreams", s);
        }
        m.streamsCreated = true;

        hailo_vstream_info_t ii, oi;
        if (api_.inputFrameSize(m.in, &m.inSize) != HAILO_SUCCESS || api_.inputInfo(m.in, &ii) != HAILO_SUCCESS ||
            api_.outputFrameSize(m.out, &m.outSize) != HAILO_SUCCESS || api_.outputInfo(m.out, &oi) != HAILO_SUCCESS) {
            return "model_error";
        }
        m.inW = static_cast<int>(ii.shape.width);
        m.inH = static_cast<int>(ii.shape.height);
        if (ii.shape.features != 3 || m.inSize != static_cast<size_t>(m.inW) * m.inH * 3 ||
            ii.format.type != HAILO_FORMAT_TYPE_UINT8) {
            LOGE("unsupported input: %ux%ux%u, %zu bytes, type %d", ii.shape.width, ii.shape.height,
                 ii.shape.features, m.inSize, ii.format.type);
            return "model_unsupported";
        }
        if (oi.format.order != HAILO_FORMAT_ORDER_HAILO_NMS_BY_CLASS || oi.format.type != HAILO_FORMAT_TYPE_FLOAT32) {
            LOGE("unsupported output format: order %d type %d (need NMS_BY_CLASS/float32)", oi.format.order,
                 oi.format.type);
            return "model_unsupported";
        }
        m.numClasses = static_cast<int>(oi.nms_shape.number_of_classes);
        m.outBuf.assign(m.outSize, 0);
        loadLabels(m);
        return "";
    }

    void releaseModel(Model& m) {
        if (m.streamsCreated) {
            api_.releaseInputs(&m.in, 1);
            api_.releaseOutputs(&m.out, 1);
            m.streamsCreated = false;
        }
        if (m.hef) api_.releaseHef(m.hef), m.hef = nullptr;
    }

    // Class names of a custom model: "<model>.labels" next to the HEF, UTF-8, one name per line, line = class id
    // (written by the traffic sign trainer). Without it an 80 class model gets the COCO names.
    static void loadLabels(Model& m) {
        m.labels.clear();
        std::string path = m.path;
        const size_t dot = path.rfind('.');
        const size_t slash = path.rfind('/');
        if (dot != std::string::npos && (slash == std::string::npos || dot > slash)) path.resize(dot);
        path += ".labels";
        std::ifstream in(path);
        for (std::string line; std::getline(in, line);) {
            while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
            m.labels.push_back(line);
        }
        while (!m.labels.empty() && m.labels.back().empty()) m.labels.pop_back();
        if (!m.labels.empty()) {
            if (static_cast<int>(m.labels.size()) != m.numClasses) {
                LOGE("%s has %zu names, model has %d classes", path.c_str(), m.labels.size(), m.numClasses);
            }
            LOGI("labels: %s (%zu)", path.c_str(), m.labels.size());
        } else if (m.numClasses == 80) {
            m.labels.assign(std::begin(kCocoLabels), std::end(kCocoLabels));
        } else {
            LOGE("no labels for %d classes (%s missing)", m.numClasses, path.c_str());
        }
    }

    static void letterbox(Model& m, const uint8_t* rgb, int w, int h) {
        m.scale = std::min(static_cast<float>(m.inW) / w, static_cast<float>(m.inH) / h);
        const int nw = std::max(1, static_cast<int>(std::lround(w * m.scale)));
        const int nh = std::max(1, static_cast<int>(std::lround(h * m.scale)));
        m.padX = (m.inW - nw) / 2;
        m.padY = (m.inH - nh) / 2;

        std::fill(m.inBuf.begin(), m.inBuf.end(), static_cast<uint8_t>(114));
        for (int y = 0; y < nh; y++) {
            const int sy = std::min(h - 1, static_cast<int>(y / m.scale));
            const uint8_t* srcRow = rgb + static_cast<size_t>(sy) * w * 3;
            uint8_t* dstRow = m.inBuf.data() + (static_cast<size_t>(y + m.padY) * m.inW + m.padX) * 3;
            for (int x = 0; x < nw; x++) {
                const int sx = std::min(w - 1, static_cast<int>(x / m.scale));
                std::memcpy(dstRow + x * 3, srcRow + sx * 3, 3);
            }
        }
    }

    // NMS_BY_CLASS: per class a float32 count followed by that many hailo_bbox_float32_t.
    // lb holds the letterbox geometry (the model itself or the model whose input it shares).
    static void parse(const Model& lb, const Model& m, int w, int h, float minScore, std::vector<Detection>* out) {
        const float* p = reinterpret_cast<const float*>(m.outBuf.data());
        const float* end = p + m.outSize / sizeof(float);
        auto toSource = [&](float v, int inSize, int pad, int srcSize) {
            const float px = (v * inSize - pad) / lb.scale;
            return std::clamp(px / srcSize, 0.0f, 1.0f);
        };
        for (int c = 0; c < m.numClasses && p < end; c++) {
            const int count = static_cast<int>(p[0]);
            p++;
            if (count < 0 || p + static_cast<size_t>(count) * 5 > end) break;
            for (int i = 0; i < count; i++, p += 5) {
                const float score = p[4];
                if (score < minScore) continue;
                // bbox order: y_min, x_min, y_max, x_max (normalized to the model input).
                Detection d;
                d.classId = m.classOffset + c;
                d.label = c < static_cast<int>(m.labels.size()) ? m.labels[c] : "class_" + std::to_string(c);
                d.score = score;
                d.top = toSource(p[0], m.inH, lb.padY, h);
                d.left = toSource(p[1], m.inW, lb.padX, w);
                d.bottom = toSource(p[2], m.inH, lb.padY, h);
                d.right = toSource(p[3], m.inW, lb.padX, w);
                out->push_back(d);
            }
        }
    }

    void* lib_ = nullptr;
    HailoApi api_;
    hailo_vdevice vdevice_ = nullptr;
    std::vector<Model> models_;
    double lastInferMs_ = 0;
};

class HailoDetector : public aidl::vendor::asiks::hailo::BnHailoDetector {
  public:
    void startRuntime() {
        std::thread([this] {
            const Config cfg = loadConfig();
            std::string last;
            for (;;) {
                std::string err;
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    err = runtime_.init(cfg);
                    ready_ = err.empty();
                    status_ = ready_ ? "ready" : "error: " + err;
                }
                if (err.empty()) {
                    setState("ready");
                    LOGI("detector ready");
                    return;
                }
                if (err != last) LOGW("runtime not ready: %s (retrying)", err.c_str());
                last = err;
                setState(err);
                std::this_thread::sleep_for(std::chrono::seconds(5));
            }
        }).detach();
    }

    ndk::ScopedAStatus getStatus(std::string* _aidl_return) override {
        std::lock_guard<std::mutex> lock(mutex_);
        char buf[128];
        if (ready_ && frames_ > 0) {
            snprintf(buf, sizeof(buf), "ready frames=%llu avg_ms=%.1f npu=%.1f",
                     static_cast<unsigned long long>(frames_), totalMs_ / frames_, npuUtilizationLocked());
            *_aidl_return = buf;
        } else {
            *_aidl_return = status_;
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus getInputSize(std::vector<int32_t>* _aidl_return) override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!ready_) return notReady();
        *_aidl_return = {runtime_.inputWidth(), runtime_.inputHeight()};
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus detect(const ndk::ScopedFileDescriptor& frame, int32_t width, int32_t height, float minScore,
                              std::vector<Detection>* _aidl_return) override {
        if (width <= 0 || height <= 0 || static_cast<int64_t>(width) * height * 3 > kMaxFrameBytes) {
            return ndk::ScopedAStatus::fromExceptionCodeWithMessage(EX_ILLEGAL_ARGUMENT, "bad frame size");
        }
        const size_t bytes = static_cast<size_t>(width) * height * 3;
        struct stat st;
        if (frame.get() < 0 || fstat(frame.get(), &st) != 0 || static_cast<size_t>(st.st_size) < bytes) {
            return ndk::ScopedAStatus::fromExceptionCodeWithMessage(EX_ILLEGAL_ARGUMENT, "frame fd too small");
        }
        void* map = mmap(nullptr, bytes, PROT_READ, MAP_SHARED, frame.get(), 0);
        if (map == MAP_FAILED) {
            return ndk::ScopedAStatus::fromExceptionCodeWithMessage(EX_ILLEGAL_ARGUMENT, "mmap failed");
        }

        const auto t0 = std::chrono::steady_clock::now();
        bool ok;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (!ready_) {
                munmap(map, bytes);
                return notReady();
            }
            _aidl_return->clear();
            ok = runtime_.detect(static_cast<const uint8_t*>(map), width, height, minScore, _aidl_return);
            if (ok) {
                frames_++;
                totalMs_ += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
                recordBusyLocked(runtime_.lastInferMs());
            }
        }
        munmap(map, bytes);
        if (!ok) return ndk::ScopedAStatus::fromExceptionCodeWithMessage(EX_SERVICE_SPECIFIC, "inference failed");
        return ndk::ScopedAStatus::ok();
    }

  private:
    static ndk::ScopedAStatus notReady() {
        return ndk::ScopedAStatus::fromExceptionCodeWithMessage(EX_ILLEGAL_STATE, "detector not ready");
    }

    using Clock = std::chrono::steady_clock;

    // Busy time is summed over one second windows; the last complete window is the reported value.
    void recordBusyLocked(double busyMs) {
        const auto now = Clock::now();
        if (windowStart_ == Clock::time_point()) windowStart_ = now;
        busyMs_ += busyMs;
        lastFrameAt_ = now;
        const double windowMs = std::chrono::duration<double, std::milli>(now - windowStart_).count();
        if (windowMs >= 1000.0) {
            npuUtilization_ = std::min(100.0, busyMs_ * 100.0 / windowMs);
            busyMs_ = 0;
            windowStart_ = now;
        }
    }

    // 0 when no frame arrived for a while, otherwise the last complete window.
    double npuUtilizationLocked() const {
        if (Clock::now() - lastFrameAt_ > std::chrono::seconds(2)) return 0.0;
        return npuUtilization_;
    }

    std::mutex mutex_;
    Runtime runtime_;
    bool ready_ = false;
    std::string status_ = "starting";
    uint64_t frames_ = 0;
    double totalMs_ = 0;
    double busyMs_ = 0;
    double npuUtilization_ = 0;
    Clock::time_point windowStart_;
    Clock::time_point lastFrameAt_;
};

}  // namespace

// hailo_detector --selftest [file.rgb width height]: runs the model without binder, for bring-up.
static int selfTest(int argc, char** argv) {
    Runtime runtime;
    const std::string err = runtime.init(loadConfig());
    if (!err.empty()) {
        printf("init failed: %s\n", err.c_str());
        return 1;
    }
    int w = runtime.inputWidth(), h = runtime.inputHeight();
    std::vector<uint8_t> pixels;
    if (argc >= 5) {
        w = atoi(argv[3]);
        h = atoi(argv[4]);
        std::ifstream f(argv[2], std::ios::binary);
        pixels.assign(std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>());
        if (pixels.size() < static_cast<size_t>(w) * h * 3) {
            printf("file too small: %zu bytes, need %d\n", pixels.size(), w * h * 3);
            return 1;
        }
    } else {
        pixels.assign(static_cast<size_t>(w) * h * 3, 128);
    }
    std::vector<Detection> out;
    double total = 0;
    const int runs = 50;
    for (int i = 0; i < runs; i++) {
        out.clear();
        const auto t0 = std::chrono::steady_clock::now();
        if (!runtime.detect(pixels.data(), w, h, 0.3f, &out)) {
            printf("inference failed\n");
            return 1;
        }
        total += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    }
    printf("%d runs, avg %.2f ms (letterbox + inference + parse)\n", runs, total / runs);
    for (const auto& d : out) {
        printf("  %-14s %.2f  [%.3f %.3f %.3f %.3f]\n", d.label.c_str(), d.score, d.left, d.top, d.right, d.bottom);
    }
    return 0;
}

int main(int argc, char** argv) {
    if (argc >= 2 && std::string(argv[1]) == "--selftest") return selfTest(argc, argv);
    ABinderProcess_setThreadPoolMaxThreadCount(2);
    auto detector = ndk::SharedRefBase::make<HailoDetector>();
    const std::string name = std::string(IHailoDetector::descriptor) + "/default";
    if (AServiceManager_addService(detector->asBinder().get(), name.c_str()) != STATUS_OK) {
        LOGE("failed to register %s", name.c_str());
        return 1;
    }
    LOGI("registered %s", name.c_str());
    setState("starting");
    detector->startRuntime();
    ABinderProcess_joinThreadPool();
    return 1;
}
