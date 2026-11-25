/*
 * SPDX-License-Identifier: Apache-2.0
 */
package vendor.asiks.hailo;

import android.os.ParcelFileDescriptor;
import vendor.asiks.hailo.Detection;

/**
 * Object detection on the Hailo-8 accelerator. The client owns the camera and sends frames; this
 * service owns the accelerator and the model.
 */
@VintfStability
interface IHailoDetector {
    /**
     * "ready ..." once the runtime and the model are loaded, otherwise "starting" or
     * "error: <reason>".
     */
    String getStatus();

    /** Model input size as {width, height}. Frames of other sizes are letterboxed. */
    int[] getInputSize();

    /**
     * Runs the model on one frame.
     *
     * @param frame   RGB888 pixels (width * height * 3 bytes, tightly packed) in a mappable
     *                file descriptor, for example a memfd or ashmem region.
     * @param width   frame width in pixels
     * @param height  frame height in pixels
     * @param minScore detections below this score are dropped
     * @return detections with coordinates normalized to the submitted frame
     */
    Detection[] detect(in ParcelFileDescriptor frame, int width, int height, float minScore);
}
