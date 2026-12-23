#
# Copyright (C) 2021-2023 KonstaKANG
#
# SPDX-License-Identifier: Apache-2.0
#

DEVICE_PATH := device/brcm/rpi5

# Inherit device configuration
$(call inherit-product, $(DEVICE_PATH)/device.mk)
$(call inherit-product-if-exists, vendor/brcm/rpi5/rpi5-vendor.mk)

PRODUCT_AAPT_CONFIG := normal mdpi hdpi
PRODUCT_AAPT_PREF_CONFIG := hdpi
PRODUCT_CHARACTERISTICS := automotive,nosdcard

$(call inherit-product, $(SRC_TARGET_DIR)/product/full_base.mk)

# Keep the classic CarLauncher/CarTaskView windowing. Since android-17.0.0_r2 car_product.mk and
# car_system_ext.mk enable the DEWD landscape config (ScalableUI, StubHome, *DewdRRO, feature
# splitscreen_multitasking), which our customized CarSystemUI and CarLauncher do not support:
# CarSystemUI and CarLauncher crash in a loop and the screen stays white.
FORCE_SKIP_DEWD_LANDSCAPE_CONFIG := true

$(call inherit-product, packages/services/Car/car_product/build/car_generic_system.mk)
$(call inherit-product, packages/services/Car/car_product/build/car_system_ext.mk)
$(call inherit-product, packages/services/Car/car_product/build/car_product.mk)
$(call inherit-product, packages/services/Car/car_product/build/car_vendor.mk)
$(call enforce-product-packages-exist,CarSystemUIDewdLandRRO OverviewApp WallpaperPicker android.hardware.wifi com.android.ranging pppd vendor_supplemental_security_patches.xml vendor_tracing_descriptors)

# Optional Files app; its launcher icon is controlled from Developer options.
PRODUCT_PACKAGES += \
    DocumentsUI

# Audio
PRODUCT_PACKAGES += \
    android.hardware.automotive.audiocontrol-service.example

PRODUCT_COPY_FILES += \
    $(DEVICE_PATH)/car/car_audio_configuration.xml:$(TARGET_COPY_OUT_VENDOR)/etc/car_audio_configuration.xml

# Bluetooth
PRODUCT_VENDOR_PROPERTIES += \
    bluetooth.device.class_of_device=38,4,8 \
    bluetooth.profile.asha.central.enabled=false \
    bluetooth.profile.bap.broadcast.assist.enabled=false \
    bluetooth.profile.bap.unicast.client.enabled=false \
    bluetooth.profile.bas.client.enabled=false \
    bluetooth.profile.ccp.server.enabled=false \
    bluetooth.profile.csip.set_coordinator.enabled=false \
    bluetooth.profile.hap.client.enabled=false \
    bluetooth.profile.hfp.ag.enabled=false \
    bluetooth.profile.hid.device.enabled=false \
    bluetooth.profile.hid.host.enabled=false \
    bluetooth.profile.map.server.enabled=false \
    bluetooth.profile.mcp.server.enabled=false \
    bluetooth.profile.opp.enabled=false \
    bluetooth.profile.pbap.server.enabled=false \
    bluetooth.profile.sap.server.enabled=false \
    bluetooth.profile.vcp.controller.enabled=false \
    bluetooth.hfp.hf.software_datapath.enabled=true

# HFP hands-free: the Bluetooth stack records the microphone itself (SCO over HCI)
PRODUCT_COPY_FILES += \
    $(DEVICE_PATH)/permissions/default-permissions-bluetooth.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/default-permissions/default-permissions-bluetooth.xml

# Broadcast radio
PRODUCT_PACKAGES += \
    android.hardware.broadcastradio-service.default

PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.hardware.broadcastradio.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.broadcastradio.xml

# Camera
ENABLE_CAMERA_SERVICE := true

# CAN
PRODUCT_PACKAGES += \
    android.hardware.automotive.can-service

# Display
PRODUCT_COPY_FILES += \
    $(DEVICE_PATH)/car/display_settings.xml:$(TARGET_COPY_OUT_VENDOR)/etc/display_settings.xml

# Keylayout
PRODUCT_PACKAGES += \
    generic_keylayout_rpi

$(call soong_config_set_bool,rpi_keylayout,use_generic_keylayout_rpi,true)

# Occupant awareness
PRODUCT_PACKAGES += \
    android.hardware.automotive.occupant_awareness@1.0-service

include packages/services/Car/car_product/occupant_awareness/OccupantAwareness.mk

# Overlays
# Manifest component availability must be resolved at build time, not by an RRO.
PRODUCT_PACKAGE_OVERLAYS += $(DEVICE_PATH)/car/overlay
PRODUCT_ENFORCE_RRO_EXCLUDED_OVERLAYS += $(DEVICE_PATH)/car/overlay

PRODUCT_PACKAGES += \
    AndroidCarRpiOverlay \
    BluetoothRpiOverlay \
    CarServiceRpiOverlay \
    SettingsProviderCarRpiOverlay \
    WifiRpiOverlay

# Permissions
PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.software.activities_on_secondary_displays.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.software.activities_on_secondary_displays.xml \
    frameworks/native/data/etc/car_core_hardware.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/car_core_hardware.xml

# OpenRearViewCamera
PRODUCT_PACKAGES += \
    OpenRearViewCamera \
    privapp-permissions-com.example.openrearviewcamera.xml

# Sound settings (equalizer, tone, balance, volumes; global effect on the output mix)
PRODUCT_PACKAGES += \
    CarSoundSettings

# Offline German TTS engine (navigation voice guidance; prebuilt via fetch_apk.sh)
PRODUCT_PACKAGES += \
    AsiksTts

# Telephony
TARGET_NO_TELEPHONY := true

# Vehicle
PRODUCT_PACKAGES += \
    android.hardware.automotive.vehicle@V4-default-service

# Device identifier. This must come after all inclusions.
PRODUCT_DEVICE := rpi5
PRODUCT_NAME := aosp_rpi5_car
PRODUCT_BRAND := Raspberry
PRODUCT_MODEL := Pi 5
PRODUCT_MANUFACTURER := Raspberry

PRODUCT_SYSTEM_DEVICE := rpi5
PRODUCT_SYSTEM_NAME := aosp_rpi5_car
PRODUCT_SYSTEM_BRAND := Raspberry
PRODUCT_SYSTEM_MODEL := Pi 5
PRODUCT_SYSTEM_MANUFACTURER := Raspberry
