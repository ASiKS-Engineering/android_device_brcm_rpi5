package com.asiks.hailovision;

import android.view.Surface;
import com.asiks.hailovision.IHailoVisionPreviewCallback;

/**
 * Shares the front camera that HailoVision analyses with a display surface of another app (AR navigation).
 * The camera keeps running for the detector; the client's surface is added as a second stream of the same
 * capture session, so the client sees exactly the frames that are analysed.
 *
 * Bind with an explicit intent: package "com.asiks.hailovision", class "com.asiks.hailovision.HailoVisionService",
 * action ACTION_BIND. Requires the signature permission "com.asiks.hailovision.permission.CAMERA_PREVIEW".
 * Bind without BIND_AUTO_CREATE: HailoVision is started at boot, and the connection is made whenever it runs.
 *
 * Flow: attach(callback) -> onPreviewAvailable(width, height) -> create a surface with exactly this buffer size
 * (SurfaceView: holder.setFixedSize, TextureView: SurfaceTexture.setDefaultBufferSize) -> setSurface(callback,
 * surface) -> onPreviewStarted(). Before the surface is released: setSurface(callback, null) or detach(callback);
 * both return once the camera no longer writes into the surface. If the client dies, it is detached.
 *
 * Only one client is attached at a time; a new attach() replaces the previous client (REASON_REPLACED).
 */
interface IHailoVisionPreview {
    const String ACTION_BIND = "com.asiks.hailovision.action.BIND_PREVIEW";
    const int VERSION = 1;

    /** Interface version of the service (VERSION it was built with). */
    int getVersion();

    /** Registers the client. onPreviewAvailable follows as soon as the camera is open. */
    void attach(IHailoVisionPreviewCallback callback);

    /**
     * Adds the client's surface to the camera session, or with null removes it (returns once removed).
     * Ignored unless callback is the attached client.
     */
    void setSurface(IHailoVisionPreviewCallback callback, in @nullable Surface surface);

    /** Removes the client's surface (returns once removed) and unregisters the client. */
    void detach(IHailoVisionPreviewCallback callback);
}
