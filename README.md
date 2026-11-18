Raspberry Vanilla AOSP 17 device configuration for Raspberry Pi 5.

See [HAILO_INTEGRATION.md](HAILO_INTEGRATION.md) for the proposed Hailo-8 boot, vendor, and Android service layout.
See [HAILO_ADB_TEST_MATRIX.md](HAILO_ADB_TEST_MATRIX.md) for the app-free ADB validation matrix.

With the Raspberry Pi changes in `packages/apps/Settings`, the standard and automotive
builds show a native **Raspberry Pi Config** category immediately before **Debugging**.
It shows read-only system and CPU status, CPU temperature, and fan speed. Sensor rows
are only shown when the corresponding kernel reading is available. TV Settings is unchanged.
Hardware write controls and recovery failover are not part of this status implementation.
Developer tools remains a separate screen for the Files launcher and Power menu switches;
the Files switch is hidden if its optional launcher component is not installed.
The existing Power menu is unchanged. The recovery reboot and automatic boot-failure
fallback have not been verified and should not be relied on until the bootloader
configuration and recovery path are tested.
