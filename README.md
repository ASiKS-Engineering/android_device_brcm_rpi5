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
The existing Power menu is unchanged. Automatic boot-failure fallback is not implemented.

## Boot order (NVMe / TWRP on the SD card)

Android boots from NVMe, TWRP recovery from the SD card. Recommended bootloader EEPROM
setting (`rpi-eeprom-config --edit`): `BOOT_ORDER=0xf416` (NVMe -> SD -> USB), so a cold
start always comes up in Android.

On every reboot or shutdown, `bootctl/set_reboot_order` arms a one-time BOOT_ORDER through
the VideoCore mailbox (tag `0x0003808b`, same as TWRP's `rpi_reboot_order`):

| Action | One-time order | Boots |
|---|---|---|
| Reboot to recovery (Car Settings: System > Reset options, `adb reboot recovery`) | `0xf461` | TWRP (SD) |
| Any other reboot | `0xf416` | Android (NVMe) |
| TWRP: Reboot > System | `0xf416` | Android (NVMe) |
| TWRP: Reboot > Recovery | `0xf461` | TWRP (SD) |

There is no misc partition, so init cannot write the bootloader message for
`reboot,recovery` and would not reboot; `set_reboot_order.rc` redirects that to the
`rpi_recovery` reason. Check the source of the current boot with
`od -An -tx1 /proc/device-tree/chosen/bootloader/boot-mode` (6 = NVMe, 1 = SD).

At boot, `set_reboot_order status` publishes read-only boot information, shown on the
Raspberry Pi status page of Car Settings: `vendor.rpi.boot.device` (boot source of this boot),
`vendor.rpi.boot.eeprom_order` (EEPROM `BOOT_ORDER`, read with the mailbox gencmd
`bootloader_config`) and `vendor.rpi.boot.bootloader` (bootloader date and version).
