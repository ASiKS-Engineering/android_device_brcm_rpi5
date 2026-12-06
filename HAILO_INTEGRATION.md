# Hailo-8 Integration Plan for Raspberry Pi 5 AOSP 17

This document describes the intended integration layout for a Hailo-8 / Hailo-8L accelerator in this Raspberry Pi 5 Android device tree.

## Goal

Keep the AI accelerator stack out of the Android UI layer and split it into:

- kernel / boot-time hardware enablement
- vendor userspace runtime and daemon
- Android Car UI consuming only inference results

This keeps the system maintainable and lets the kernel tree and vendor userspace evolve independently.

## Recommended repository roles

### Local repository layout

This workspace now has four relevant repositories for Raspberry Pi 5 Android integration:

- `android_device_brcm_rpi5`: Android device tree, init, sepolicy, product definitions, native Android-facing service scaffold
- `android_device_brcm_rpi5-kernel`: packaged kernel artifacts copied into the Android build (`Image`, dtbs, overlays, modules)
- `android_kernel_manifest`: kernel repo manifest that pins the Raspberry Pi kernel fork and vendor repository
- `android_kernel_brcm_rpi`: external Raspberry Pi kernel fork where Hailo PCIe driver integration must happen
- `proprietary_vendor_brcm`: vendor firmware and model assets copied into `vendor.img`

### 1. Kernel / boot image
Use the Raspberry Pi kernel base and add the Hailo PCIe driver stack here.

In this project, the kernel image is produced from an external fork of `raspberrypi/linux` and copied into the device build as `device/brcm/rpi5-kernel/Image`.

Responsibilities:

- enable PCIe for the M.2 HAT+ path
- load or build in the Hailo PCIe driver
- expose the device to userspace
- support firmware loading for the accelerator
- keep very early boot logic minimal and robust

This is the place for:

- kernel config
- device tree / overlay changes
- Hailo kernel module or in-tree driver integration
- boot-time module loading if the driver is modular

Expected ownership split:

- external kernel fork: Hailo PCIe driver integration, kernel config, DT changes, module build
- this device tree: boot image packaging, vendor userspace packaging, init, sepolicy, Android-facing service integration

Current kernel packaging flow:

- build `//common:rpi5` in `android_kernel_brcm_rpi`
- export artifacts with `tools/rpi/export_android_rpi5_kernel.ps1` or `tools/rpi/export_android_rpi5_kernel.sh`
- consume the exported `Image`, DTBs, overlays, and modules from `android_device_brcm_rpi5-kernel`

### 2. Vendor image
Place the runtime, firmware, and service logic here.

Responsibilities:

- HailoRT runtime libraries
- Hailo CLI or validation tools
- Hailo firmware blobs
- a small native daemon for inference tasks
- init rc service definitions
- SELinux policy additions
- optional GStreamer plugins if used

This is the correct place for:

- vendor/bin/hailo daemon
- vendor/lib64/libhailort.so
- vendor/etc/init/*.rc
- vendor/etc/selinux or device sepolicy rules
- vendor firmware assets

### 3. System / product image
Keep Android UI, app-facing logic, and Car-related screens here.

Responsibilities:

- display warnings and camera summaries
- receive inference events from the vendor daemon
- render UI
- optionally forward events to CarService / app logic

This is the wrong place for the AI runtime itself.

## What belongs in boot

The boot image should contain only the parts needed to make the Hailo hardware visible early.

Suggested contents:

- Raspberry Pi kernel
- PCIe support
- Hailo kernel driver or module
- device tree / overlay adjustments
- early module load hook if required

Do not put these into boot:

- HailoRT runtime
- models
- Python examples
- Android app code

## What belongs in vendor

Vendor is the main Hailo execution layer.

Suggested contents:

- libhailort and related shared libraries
- hailortcli for debugging
- native Hailo daemon
- configuration files
- firmware files
- SELinux policy
- init rc service file

Suggested file locations:

- vendor/bin/hailo_service
- vendor/lib64/libhailort.so
- vendor/etc/init/hailo_service.rc
- vendor/firmware/hailo/*

Expected Hailo-8 firmware files from the imported kernel driver:

- `vendor/firmware/hailo/hailo8_fw.bin`
- `vendor/firmware/hailo/hailo8_board_cfg.bin`
- `vendor/firmware/hailo/hailo8_fw_cfg.bin`

`hailo8_fw.bin` is mandatory; the other two are optional. Fetch it with
`proprietary_vendor_brcm/rpi5/tools/fetch_hailo_firmware.ps1` (default version 4.24.0, SHA256 verified).
`rpi5-vendor.mk` packages whichever of these files exist. Firmware, HEF models and `libhailort.so` are git-ignored in
`proprietary_vendor_brcm`, so run the fetch script again in every fresh checkout.

The matching `hailo_pci.ko` must come from the same kernel build as `Image`: export the kernel artifacts (all modules,
DTBs, overlays) with `tools/rpi/export_android_rpi5_kernel.sh`, otherwise the module version check rejects the modules.

The kernel module is loaded at boot (`on boot` in `hailo_service.rc`). `hailo_service` probes
`/dev/hailo0` via ioctl and publishes its state in `vendor.hailo.status`
(`starting`, `fw_missing`, `waiting_device`, `fw_not_loaded`, `error`, `ready`, `stopped`).

`libhailort.so` (HailoRT 4.24.0, NDK r27c, API 34) is built with `proprietary_vendor_brcm/rpi5/tools/build_hailort_android.sh`
(run on Linux/WSL2 with `AOSP_TOP` pointing at the AOSP checkout, which provides CMake, Ninja and a host clang). The
result is written to `proprietary/vendor/lib64/` (git-ignored) and packaged to `/vendor/lib64` by `rpi5-vendor.mk` when
present. It only links against libc, libm, libdl and liblog, so it is allowed in `/vendor`. It was verified on the device:
vdevice creation, `hailo_identify` (firmware 4.24.0) and configuring a Model Zoo HEF all succeed.
`hailo_service` loads it with `dlopen`
after the driver reports ready, creates a vdevice, configures `default.hef` (fetch with `fetch_hailo_model.ps1 -Url <hef-url>`; the HEF must match HailoRT 4.24) and
publishes the outcome in `vendor.hailo.rt_status` (`ok`, `lib_missing`, `lib_error`, `device_error`, `model_missing`,
`model_error`). Because of the `dlopen`, the image builds and boots without the library.

Current scaffold in this repository:

- `hailo/Android.bp`
- `hailo/hailo_service.c`
- `hailo/hailo_service.rc`
- `hailo/hailo_service.conf`

Current vendor placeholder paths:

- `vendor/brcm/rpi5/proprietary/vendor/firmware/hailo/`
- `vendor/brcm/rpi5/proprietary/vendor/etc/hailo/models/`

## Suggested Android build targets

The build should be split into three visible layers:

### boot / kernel layer
- kernel image
- dtb / dtbo if needed
- Hailo PCIe driver

### vendor layer
- HailoRT libraries
- Hailo daemon
- firmware
- sepolicy

### product / system layer
- Car UI application
- client-side binder or socket bridge

## Minimal Hailo service design

The first version of the Android-side service should be small and resilient.

### Responsibilities

1. Initialize the device
   - detect Hailo hardware
   - load runtime state
   - verify firmware and model availability

2. Run inference
   - accept frames from camera pipeline
   - execute inference
   - post-process results

3. Publish results
   - detected object class
   - confidence
   - bounding boxes
   - warnings
   - timestamps

4. Handle errors
   - device disappearance
   - timeout
   - thermal or performance fallback
   - automatic restart via init

### IPC options

Recommended first choices:

- AIDL / Binder
- local socket
- lightweight native callback service

Keep the Android app as a consumer only.

## Suggested boot sequence

1. Bootloader loads the kernel
2. Kernel initializes PCIe and the Hailo driver
3. init starts the Hailo daemon from vendor
4. daemon opens the accelerator through HailoRT
5. daemon emits inference events
6. Android UI shows the result

## Suggested implementation order

### Phase 1
- kernel sees the Hailo device
- HailoRT can open it
- run a trivial test daemon

### Phase 2
- camera pipeline produces frames
- daemon performs one real model inference
- events reach Android

### Phase 3
- integrate Car UI and driver alerts
- add lane / object / DMS features

## Suggested integration points in this tree

This device tree already contains the relevant hooks:

- device configuration: `device.mk`
- board configuration: `BoardConfig.mk`
- early init / ramdisk: `ramdisk/`
- SELinux policy: `sepolicy/`
- vendor properties: `vendor.prop`

The Hailo integration should be wired into those existing locations instead of adding AI logic to the app layer.

## Camera and detection pipeline

```
CSI camera (Arducam IMX477, CAM/DISP 1)
  -> libcamera HAL (camera id 1000)
  -> HailoVision (priv-app, Camera2 ImageReader, YUV -> RGB888, <= 10 fps)
  -> vendor.asiks.hailo.IHailoDetector/default (AIDL, frame in a memfd)
  -> hailo_detector (vendor daemon, libhailort, yolov11s NMS_BY_CLASS)
  -> Detection[] (class, label, score, normalized box)
  -> broadcast com.asiks.hailovision.action.DETECTIONS + logcat tag HailoVision
```

- The camera is selected in `config.txt` with `dtoverlay=imx477,cam1` (`camera_auto_detect=0`).
- The CSI camera is reserved for HailoVision. The rear view app only uses the external USB capture device
  (`LENS_FACING_EXTERNAL`), the external provider never reports the CSI nodes.
- `hailo/aidl` is a frozen (V1) `@VintfStability` AIDL interface. It has to stay frozen, otherwise `assemble_vintf`
  drops the HAL from the manifest in the `cp2a` release configuration and `servicemanager` rejects the registration.
- `hailo_detector` is started by `persist.vendor.hailo.enabled=1` like `hailo_service`, publishes its state in
  `vendor.hailo.detector` (`starting`, `ready`, `lib_missing`, `model_missing`, ...) and retries until the runtime is up.
  It accepts any RGB888 frame size and letterboxes it to the model input.
- Bring-up tools: `hailo_detector --selftest [file.rgb width height]` runs the model without binder;
  `hailo_detector_test [file.rgb width height]` calls the AIDL service.
- HailoVision gets `CAMERA` through `default-permissions-com.asiks.hailovision.xml`. If it is missing after an update,
  `adb shell pm grant com.asiks.hailovision android.permission.CAMERA`.
- Measured on the device: yolov8n on the Hailo-8 reaches ~417 FPS pipelined (8 ms single frame); letterbox, inference and
  parsing take ~8.6 ms per frame. A COCO test image with a stop sign is detected with score 0.95.
- The default model is `yolov11s` from the Hailo Model Zoo v2.20.0
  (`fetch_hailo_model.ps1 -Url https://hailo-model-zoo.s3.eu-west-2.amazonaws.com/ModelZoo/Compiled/v2.20.0/hailo8/yolov11s.hef -Force`).
  It loads without detector changes; on the device the self test takes ~22 ms per frame (letterbox, inference, parsing)
  and HailoVision shows ~18 % NPU load at ~9 fps. Ultralytics weights are AGPL-3.0.
- yolov8n/yolov11s are COCO models, so they know `stop sign` and `traffic light` but no speed limit signs and no lanes. Those need
  their own models (see below).
- Class names of a custom model come from `<model>.labels` next to the HEF (UTF-8, one name per line, line = class id;
  written and deployed by `hailo_traffic_sign_trainer`). Without that file an 80 class model gets the COCO names, any other
  model `class_<id>`.
- Several models: `extra_models=a.hef,b.hef` in `hailo_service.conf` runs further HEFs on every frame next to
  `model_path` (e.g. the traffic sign model next to COCO yolov11s). They share the Hailo-8 through the HailoRT model
  scheduler (round robin); `detect()` returns the detections of all models, the class ids of each further model are
  offset by the class count of the models before it (COCO 0..79, then 80..). An extra model that is missing or does not
  load is logged and left out. NPU load and detector time add up per model (yolov11s alone ~60 % at 30 fps), so the
  frame rate drops with a second model of similar size.
- Speed limit signs (SLI): `SpeedSignTracker` in HailoVision matches labels by name (`Tempo 50` -> 50; `Ende Tempo 30`,
  `Ende Tempo 80`, `Ende aller Streckenverbote` -> 0 = end; MTSD names work too) and follows every sign through the picture
  (track). A track counts with >= 3 frames of its winning value (vote over all frames, score sum), mean score >= 0.6 and once a
  box height >= 3 % of the frame. It is decided when the sign has left the picture (or after 4 s in view, vehicle stopped).
  Position from the near views (median) with the standard sign diameter: lateral offset from the camera axis and height
  above the camera (no focal length needed), distance (needs the field of view); mount `overhead` (>= 2.5 m above the
  camera), else `left`/`right`. Signs ending within 1.2 s form one place; the one with the smallest lateral offset (own
  lane) is chosen. Within 5 s after a report a place whose sign stands clearly further from the own lane, or the same value
  at the same offset again (broken track), is not reported (logcat "speed limit not reported ...").
  Broadcast once per place: `com.asiks.hailovision.action.SPEED_LIMIT`, extras `speed` (int km/h, 0 = end), `score`,
  `label`, `timestamp`, `mount`, `lateral_m` (+ = right), `height_m`, `distance_m` of the chosen sign, and all signs of the
  place as arrays `cand_speed`, `cand_score`, `cand_label`, `cand_mount`, `cand_lateral_m`, `cand_height_m`,
  `cand_distance_m` (index 0 = chosen); logcat tag `HailoVision` ("speed limit ..."). Geometry defaults (until the camera
  is calibrated): vanishing point (0.5, 0.45), sign 0.75 m, field of view 55°, overridable with
  `debug.hailovision.sli.vp_x|vp_y|sign_m|hfov_deg|overhead_m` (read when the camera opens). Receivers require the
  sender permission `com.asiks.hailovision.permission.SEND_SPEED_LIMIT` (signature, held by HailoVision only).
- CamperNavigator shows the camera value instead of the map value (`max_speed`) and marks it with a camera icon. It stays valid
  until an end sign or another limit sign, a street change, a change of the map limit (both ignored for 150 m after the sign) or
  2 km without a repeat. Simulate a sign without a model (root bypasses the sender permission):
  `adb root; adb shell am broadcast -a com.asiks.hailovision.action.SPEED_LIMIT --ei speed 50` (`--ei speed 0` = end).
- `external/libcamera` comes from `ASiKS-Engineering/android_external_libcamera` (branch `android-17.0`, based on
  raspberry-vanilla's `android-17.0-v0.7.2`; the newer upstream tip is kept as `upstream-android-17.0`). It carries two fixes:
  - PiSP pipeline: without it the camera stops delivering frames after a few seconds up to minutes. A CFE job was
    created for the config buffer when that buffer completed after the image, stats and embedded buffers of its frame,
    `cfeJobComplete()` then stayed false and no request was ever processed again (found in all 13 observed stalls).
  - HAL: `freeReleaseFences()` deleted the input fence handle once per output buffer (double free), which made the
    provider abort with a scudo error after ~17 minutes.

  HailoVision additionally restarts the camera when no image arrives for 6 s.
- Frame rate: the camera HAL maps the AE target FPS range to `FrameDurationLimits` (libcamera commit "map the AE
  target FPS range"), HailoVision requests the highest fixed range ([30, 30]) and runs at 30 fps with yolov11s
  (5 ms YUV->RGB, ~22 ms detector, ~60 % NPU load). Before, the pipeline was limited to 9 fps by a 77 ms Java YUV
  conversion and to 15 fps by the auto exposure in dim light. The stats log line (every 5 s, tag `HailoVision`) shows
  camera fps and the time of each stage. Test overrides: `setprop debug.hailovision.size 1280x720`,
  `debug.hailovision.interval_ms`, `debug.hailovision.fps`.
- Resolution: 640x480 is the right size for the 640x640 model input. A larger frame is downscaled again by the detector
  (1280x720 becomes 640x360, i.e. fewer pixels than the 640x480 stream), costs more conversion time (12 ms at 1280x720,
  25 ms at 1920x1080, 19 fps at 1920x1080) and up to 2.9 GB of camera buffers. More resolution only helps with a region
  of interest cropped from the full-resolution frame (e.g. for distant signs) or a model compiled for a larger input.

## Practical recommendation

For this project, the cleanest stack is:

- Raspberry Pi kernel tree for boot and PCIe enablement
- Hailo PCIe driver in the kernel stack
- HailoRT in vendor userspace
- native daemon in vendor/bin
- Android Car UI as a thin consumer of inference events

This keeps the build maintainable and avoids coupling the AI pipeline to the UI layer.

## Test matrix

Use [HAILO_ADB_TEST_MATRIX.md](HAILO_ADB_TEST_MATRIX.md) to validate the kernel and vendor integration before adding any app layer.
