/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Test client for vendor.asiks.hailo.IHailoDetector.
 *
 *   hailo_detector_test                         status, input size, one gray frame
 *   hailo_detector_test <rgb888.raw> <w> <h>    run a raw RGB888 file through the detector
 */
#define LOG_TAG "hailo_detector_test"

#include <aidl/vendor/asiks/hailo/IHailoDetector.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <sys/mman.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

using aidl::vendor::asiks::hailo::Detection;
using aidl::vendor::asiks::hailo::IHailoDetector;

int main(int argc, char** argv) {
    const std::string name = std::string(IHailoDetector::descriptor) + "/default";
    ndk::SpAIBinder binder(AServiceManager_waitForService(name.c_str()));
    auto detector = IHailoDetector::fromBinder(binder);
    if (!detector) {
        printf("FAIL: service %s not found\n", name.c_str());
        return 1;
    }

    std::string status;
    detector->getStatus(&status);
    printf("status: %s\n", status.c_str());
    std::vector<int32_t> size;
    if (!detector->getInputSize(&size).isOk()) {
        printf("FAIL: getInputSize (not ready?)\n");
        return 1;
    }
    printf("input size: %dx%d\n", size[0], size[1]);

    int w = size[0], h = size[1];
    std::vector<uint8_t> pixels(static_cast<size_t>(w) * h * 3, 128);
    if (argc >= 4) {
        w = atoi(argv[2]);
        h = atoi(argv[3]);
        std::ifstream f(argv[1], std::ios::binary);
        pixels.assign(std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>());
        if (pixels.size() < static_cast<size_t>(w) * h * 3) {
            printf("FAIL: %s has %zu bytes, need %d\n", argv[1], pixels.size(), w * h * 3);
            return 1;
        }
    }

    int fd = memfd_create("frame", 0);
    if (fd < 0 || write(fd, pixels.data(), pixels.size()) != static_cast<ssize_t>(pixels.size())) {
        printf("FAIL: memfd\n");
        return 1;
    }

    const int runs = argc >= 4 ? 1 : 20;
    std::vector<Detection> detections;
    double total = 0;
    for (int i = 0; i < runs; i++) {
        auto t0 = std::chrono::steady_clock::now();
        auto st = detector->detect(ndk::ScopedFileDescriptor(dup(fd)), w, h, 0.3f, &detections);
        total += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        if (!st.isOk()) {
            printf("FAIL: detect: %s\n", st.getDescription().c_str());
            return 1;
        }
    }
    printf("%d call(s), avg %.1f ms per call incl. binder + fd\n", runs, total / runs);
    for (const auto& d : detections) {
        printf("  %-14s %.2f  [%.3f %.3f %.3f %.3f]\n", d.label.c_str(), d.score, d.left, d.top, d.right, d.bottom);
    }
    detector->getStatus(&status);
    printf("status: %s\nOK\n", status.c_str());
    return 0;
}
