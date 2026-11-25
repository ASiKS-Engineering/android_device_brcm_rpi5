/*
 * SPDX-License-Identifier: Apache-2.0
 */
package vendor.asiks.hailo;

/**
 * One detected object. Coordinates are normalized to the submitted frame (0.0 .. 1.0).
 */
@VintfStability
parcelable Detection {
    /** Class index of the loaded model (COCO for the default yolov8n). */
    int classId;
    /** Human readable class name, empty if the model has no known label table. */
    String label;
    float score;
    float left;
    float top;
    float right;
    float bottom;
}
