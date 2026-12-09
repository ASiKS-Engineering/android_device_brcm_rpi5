/*
 * set_reboot_order - arm a one-time bootloader BOOT_ORDER for the next reboot.
 *
 * Usage: set_reboot_order auto | recovery | system | get | status
 *
 *   recovery  0xf461  SD card -> NVMe -> USB -> restart (TWRP on the SD card)
 *   system    0xf416  NVMe -> SD card -> USB -> restart (Android on NVMe)
 *   auto      recovery if sys.shutdown.requested is "1recovery" or "1rpi_recovery";
 *             otherwise keep an order that is already armed, else system
 *   get       print the currently armed one-time order (0x0 = none)
 *   status    publish the boot status for Settings (read-only, run once at boot):
 *               vendor.rpi.boot.device       boot source of this boot (nvme, sd, usb, ...)
 *               vendor.rpi.boot.eeprom_order BOOT_ORDER of the bootloader EEPROM config
 *               vendor.rpi.boot.bootloader   bootloader build date and version
 *
 * (BOOT_ORDER digits are read right to left: 1 = SD, 4 = USB, 6 = NVMe, f = restart.)
 *
 * The order is set through the VideoCore mailbox tag SET_REBOOT_ORDER (same as
 * "vcmailbox 0x0003808b 4 4 <order>"). It overrides the EEPROM BOOT_ORDER for the next boot
 * only; the bootloader clears it afterwards. TWRP uses the same tag (rpi_reboot_order), so both
 * sides behave identically and no [tryboot] section in the EEPROM config is needed.
 */

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/system_properties.h>
#include <unistd.h>

#define LOG_TAG "set_reboot_order"

#define VCIO_DEVICE "/dev/vcio"
#define VCIO_IOC_MAGIC 100
#define IOCTL_MBOX_PROPERTY _IOWR(VCIO_IOC_MAGIC, 0, char *)

#define TAG_GENCMD 0x00030080u
#define TAG_GET_REBOOT_ORDER 0x0003008bu
#define TAG_SET_REBOOT_ORDER 0x0003808bu
#define MBOX_REQUEST_SUCCESS 0x80000000u

#define ORDER_RECOVERY 0xf461u
#define ORDER_SYSTEM 0xf416u

static int mailbox(uint32_t tag, uint32_t *value, int set)
{
    uint32_t msg[7] = {
        sizeof(msg),            /* total buffer size in bytes */
        0,                      /* process request */
        tag,
        4,                      /* value buffer size */
        set ? 4u : 0u,          /* request size */
        set ? *value : 0u,      /* value */
        0,                      /* end tag */
    };

    int fd = open(VCIO_DEVICE, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open(%s): %s", VCIO_DEVICE,
                            strerror(errno));
        return -1;
    }

    int ret = ioctl(fd, IOCTL_MBOX_PROPERTY, msg);
    int err = errno;
    close(fd);

    if (ret < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "mailbox ioctl: %s", strerror(err));
        return -1;
    }
    if (msg[1] != MBOX_REQUEST_SUCCESS) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "firmware rejected request: 0x%08x",
                            msg[1]);
        return -1;
    }

    if (!set)
        *value = msg[5];
    return 0;
}

/* ---- status (read-only) ------------------------------------------------------------------ */

#define GENCMD_MAX 1024
#define BOOT_MODE_PATH "/sys/firmware/devicetree/base/chosen/bootloader/boot-mode"

/* Runs a VideoCore gencmd (same as vcgencmd) through the mailbox. Returns 0 on success. */
static int gencmd(const char *cmd, char *out, size_t out_len)
{
    uint32_t msg[6 + GENCMD_MAX / 4 + 1];
    size_t len = strlen(cmd);
    if (len >= GENCMD_MAX || out_len == 0)
        return -1;

    memset(msg, 0, sizeof(msg));
    msg[0] = sizeof(msg);
    msg[1] = 0;            /* process request */
    msg[2] = TAG_GENCMD;
    msg[3] = GENCMD_MAX;   /* value buffer size */
    msg[4] = 0;            /* request size, set to the response length by the firmware */
    msg[5] = 0;            /* gencmd error code */
    memcpy(&msg[6], cmd, len + 1);
    /* msg[6 + GENCMD_MAX / 4] = 0: end tag */

    int fd = open(VCIO_DEVICE, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open(%s): %s", VCIO_DEVICE,
                            strerror(errno));
        return -1;
    }
    int ret = ioctl(fd, IOCTL_MBOX_PROPERTY, msg);
    int err = errno;
    close(fd);

    if (ret < 0 || msg[1] != MBOX_REQUEST_SUCCESS || msg[5] != 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "gencmd '%s' failed: %s 0x%08x %u", cmd,
                            ret < 0 ? strerror(err) : "ok", msg[1], msg[5]);
        return -1;
    }

    const char *res = (const char *)&msg[6];
    size_t n = strnlen(res, GENCMD_MAX);
    if (n >= out_len)
        n = out_len - 1;
    memcpy(out, res, n);
    out[n] = '\0';
    return 0;
}

static const char *boot_device_name(uint32_t mode)
{
    switch (mode) {
    case 1: return "sd";
    case 2: return "network";
    case 3: return "rpiboot";
    case 4: return "usb";
    case 5: return "usb";
    case 6: return "nvme";
    case 7: return "http";
    default: return NULL;
    }
}

/* Boot source of the current boot, reported by the bootloader in the device tree. */
static void publish_boot_device(void)
{
    uint8_t raw[4];
    char value[PROP_VALUE_MAX];
    int fd = open(BOOT_MODE_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open(%s): %s", BOOT_MODE_PATH,
                            strerror(errno));
        return;
    }
    ssize_t n = read(fd, raw, sizeof(raw));
    close(fd);
    if (n != (ssize_t)sizeof(raw))
        return;

    uint32_t mode = ((uint32_t)raw[0] << 24) | ((uint32_t)raw[1] << 16) |
                    ((uint32_t)raw[2] << 8) | raw[3];
    const char *name = boot_device_name(mode);
    if (name)
        snprintf(value, sizeof(value), "%s", name);
    else
        snprintf(value, sizeof(value), "unknown:%u", mode);
    __system_property_set("vendor.rpi.boot.device", value);
}

/* BOOT_ORDER of the EEPROM config (first occurrence, i.e. the [all] section). */
static void publish_eeprom_order(void)
{
    static char config[GENCMD_MAX];
    char value[PROP_VALUE_MAX] = "unset";
    if (gencmd("bootloader_config", config, sizeof(config)) != 0)
        return;

    for (char *line = strtok(config, "\r\n"); line; line = strtok(NULL, "\r\n")) {
        if (strncmp(line, "BOOT_ORDER=", 11) == 0) {
            snprintf(value, sizeof(value), "%s", line + 11);
            break;
        }
    }
    __system_property_set("vendor.rpi.boot.eeprom_order", value);
}

/*
 * "bootloader_version" returns e.g.
 *   2026/09/25 15:59:09
 *   version 1accd6659983613cd104973ce2432da14f1a7682 (release)
 * Published as "2026/09/25 15:59:09 (1accd665, release)".
 */
static void publish_bootloader_version(void)
{
    static char text[GENCMD_MAX];
    char date[32] = "", hash[9] = "", kind[16] = "";
    char value[PROP_VALUE_MAX];
    if (gencmd("bootloader_version", text, sizeof(text)) != 0)
        return;

    for (char *line = strtok(text, "\r\n"); line; line = strtok(NULL, "\r\n")) {
        if (strncmp(line, "version ", 8) == 0) {
            sscanf(line + 8, "%8s", hash);
            const char *open_paren = strchr(line, '(');
            if (open_paren)
                sscanf(open_paren + 1, "%15[^)]", kind);
        } else if (date[0] == '\0' && line[0] >= '0' && line[0] <= '9') {
            snprintf(date, sizeof(date), "%s", line);
        }
    }
    if (date[0] == '\0')
        return;
    if (hash[0])
        snprintf(value, sizeof(value), "%s (%s%s%s)", date, hash, kind[0] ? ", " : "", kind);
    else
        snprintf(value, sizeof(value), "%s", date);
    __system_property_set("vendor.rpi.boot.bootloader", value);
}

/* ---- reboot order -------------------------------------------------------------------------- */

/*
 * sys.powerctl cannot be used here: init never stores it, it only passes the value to its
 * triggers. system_server (ShutdownThread) writes "1<reason>" to sys.shutdown.requested before
 * it sets sys.powerctl, so that is where the reason of a PowerManager.reboot() is visible.
 */
static int is_recovery_reboot(void)
{
    char value[PROP_VALUE_MAX] = "";
    __system_property_get("sys.shutdown.requested", value);
    return strcmp(value, "1recovery") == 0 || strcmp(value, "1rpi_recovery") == 0;
}

int main(int argc, char **argv)
{
    if (argc != 2) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
                            "usage: %s auto|recovery|system|get|status", argv[0]);
        return 2;
    }

    uint32_t order;
    if (strcmp(argv[1], "status") == 0) {
        publish_boot_device();
        publish_eeprom_order();
        publish_bootloader_version();
        return 0;
    } else if (strcmp(argv[1], "get") == 0) {
        if (mailbox(TAG_GET_REBOOT_ORDER, &order, 0) != 0)
            return 1;
        printf("0x%x\n", order);
        return 0;
    } else if (strcmp(argv[1], "recovery") == 0) {
        order = ORDER_RECOVERY;
    } else if (strcmp(argv[1], "system") == 0) {
        order = ORDER_SYSTEM;
    } else if (strcmp(argv[1], "auto") == 0) {
        if (is_recovery_reboot()) {
            order = ORDER_RECOVERY;
        } else {
            uint32_t armed = 0;
            if (mailbox(TAG_GET_REBOOT_ORDER, &armed, 0) == 0 && armed != 0) {
                /* Already armed for this reboot, e.g. by the adb reboot recovery redirect. */
                __android_log_print(ANDROID_LOG_INFO, LOG_TAG,
                                    "one-time boot order 0x%x already armed, kept", armed);
                return 0;
            }
            order = ORDER_SYSTEM;
        }
    } else {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "unknown mode '%s'", argv[1]);
        return 2;
    }

    if (mailbox(TAG_SET_REBOOT_ORDER, &order, 1) != 0)
        return 1;

    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "one-time boot order 0x%x armed (%s)", order,
                        argv[1]);
    return 0;
}
