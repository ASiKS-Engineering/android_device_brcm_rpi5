package com.asiks.hailovision;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import vendor.asiks.hailo.Detection;

/**
 * Test viewer: live camera preview with the detections of the Hailo-8 drawn on top. The camera stays
 * owned by HailoVisionService, this activity only adds a preview surface to its session.
 */
public class HailoVisionActivity extends Activity
        implements TextureView.SurfaceTextureListener, HailoVisionService.Listener {
    private static final long STALE_MS = 2500;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private AspectFrameLayout mContainer;
    private TextureView mTextureView;
    private DetectionOverlayView mOverlay;

    private HailoVisionService mService;
    private SurfaceTexture mTexture;
    private Surface mSurface;
    private int mStreamW;
    private int mStreamH;
    private long mLastResultMs;
    private boolean mBound;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        mContainer = new AspectFrameLayout(this);
        mTextureView = new TextureView(this);
        mTextureView.setSurfaceTextureListener(this);
        mOverlay = new DetectionOverlayView(this);
        mContainer.addView(mTextureView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mContainer.addView(mOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(mContainer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(root);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
        }
        mOverlay.setStatus("Waiting for the camera pipeline ...");
    }

    @Override
    protected void onStart() {
        super.onStart();
        final Intent intent = new Intent(this, HailoVisionService.class);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startForegroundService(intent);
        }
        bindService(intent, mConnection, Context.BIND_AUTO_CREATE);
        mMain.postDelayed(mStaleCheck, STALE_MS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startForegroundService(new Intent(this, HailoVisionService.class));
        } else {
            mOverlay.setStatus("CAMERA permission denied");
        }
    }

    @Override
    protected void onStop() {
        mMain.removeCallbacks(mStaleCheck);
        detach();
        if (mService != null) mService.setListener(null);
        if (mBound) {
            unbindService(mConnection);
            mBound = false;
        }
        mService = null;
        super.onStop();
    }

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            mBound = true;
            mService = ((HailoVisionService.LocalBinder) binder).getService();
            mService.setListener(HailoVisionActivity.this);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mService = null;
        }
    };

    /** Shows a hint when no frame has been analysed for a while. */
    private final Runnable mStaleCheck = new Runnable() {
        @Override
        public void run() {
            if (System.currentTimeMillis() - mLastResultMs > STALE_MS) {
                mOverlay.setResult(new Detection[0], mStreamW == 0
                        ? "Waiting for hailo_detector (persist.vendor.hailo.enabled=1?) and the camera ..."
                        : "No frames analysed - detector not ready?");
            }
            mMain.postDelayed(this, STALE_MS);
        }
    };

    /** Hands the preview to the service once both the stream size and the texture are known. */
    private void attach() {
        if (mService == null || mTexture == null || mStreamW == 0 || mSurface != null) return;
        mTexture.setDefaultBufferSize(mStreamW, mStreamH);
        mSurface = new Surface(mTexture);
        mService.setPreviewSurface(mSurface);
    }

    private void detach() {
        if (mSurface == null) return;
        if (mService != null) mService.setPreviewSurface(null);
        mSurface.release();
        mSurface = null;
    }

    // HailoVisionService.Listener, called on the pipeline thread.

    @Override
    public void onStreaming(int width, int height) {
        runOnUiThread(() -> {
            if (mStreamW != width || mStreamH != height) {
                mStreamW = width;
                mStreamH = height;
                mContainer.setAspect(width, height);
            }
            attach();
        });
    }

    @Override
    public void onResult(Detection[] detections, int frameWidth, int frameHeight, float fps, double detectMs) {
        final String status = String.format("%dx%d  %.1f fps  detect %.1f ms  %d object(s)", frameWidth,
                frameHeight, fps, detectMs, detections.length);
        runOnUiThread(() -> {
            mLastResultMs = System.currentTimeMillis();
            mOverlay.setResult(detections, status);
        });
    }

    // TextureView.SurfaceTextureListener

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        mTexture = texture;
        attach();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        detach();
        mTexture = null;
        return true;
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {}

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
}
