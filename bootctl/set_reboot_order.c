/*
 * set_reboot_order - arm a one-time bootloader BOOT_ORDER for the next reboot.
 *
 * Usage: set_reboot_order auto | recovery | system | get
 *
 *   recovery  0xf461  SD card -> NVMe -> USB -> restart (TWRP on the SD card)
 *   system    0xf416  NVMe -> USB -> SD card -> restart (Android on NVMe)
 *   auto      recovery if sys.shutdown.requested is "1recovery" or "1rpi_recovery";
 *             otherwise keep an order that is already armed, else system
 *   get       print the currently armed one-time order (0x0 = none)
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
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "usage: %s auto|recovery|system|get",
                            argv[0]);
        return 2;
    }

    uint32_t order;
    if (strcmp(argv[1], "get") == 0) {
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
