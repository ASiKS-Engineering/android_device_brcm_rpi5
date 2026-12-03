package com.asiks.hailovision;

/** Events for the attached client of IHailoVisionPreview. Called on a binder thread of the client. */
oneway interface IHailoVisionPreviewCallback {
    /** The session with the client's surface failed to configure; the camera continues without it. */
    const int REASON_CONFIG_FAILED = 1;
    /** Another client attached, or the surface was taken by HailoVision's own viewer. */
    const int REASON_REPLACED = 2;
    /** The camera was closed (error, watchdog restart, service stop); a new onPreviewStarted follows if it reopens. */
    const int REASON_CAMERA_CLOSED = 3;
    /** The preview is not possible in the current configuration (e.g. debug.hailovision.preview=yuv). */
    const int REASON_UNAVAILABLE = 4;

    /**
     * The camera is open and a display stream of this buffer size is possible. The client's surface must have
     * exactly this size. Sent after attach() and again after every camera (re)open.
     */
    void onPreviewAvailable(int width, int height);

    /** The camera is writing into the client's surface. Sent again after every session restart. */
    void onPreviewStarted();

    /** The camera stopped writing into the client's surface. */
    void onPreviewStopped(int reason);
}
