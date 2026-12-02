package com.asiks.hailovision;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import vendor.asiks.hailo.Detection;

/**
 * Test viewer: shows the frames that HailoVisionService sends to the Hailo-8, with the detections drawn
 * on top. The camera stays owned by the service; the viewer only listens, so what you see is exactly what
 * the detector sees.
 */
public class HailoVisionActivity extends Activity implements HailoVisionService.Listener {
    private static final long STALE_MS = 2500;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private AspectFrameLayout mContainer;
    private ImageView mImage;
    private DetectionOverlayView mOverlay;

    private HailoVisionService mService;
    private int mStreamW;
    private int mStreamH;
    private long mLastResultMs;
    private boolean mBound;

    // Preview prototype (debug.hailovision.preview texture|surface): the camera's second stream is shown full
    // size, the analysis frame as a small picture in picture for comparison.
    private View mPreviewView;
    private Surface mTextureSurface;
    private int mPreviewW;
    private int mPreviewH;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        mContainer = new AspectFrameLayout(this);
        mImage = new ImageView(this);
        mImage.setScaleType(ImageView.ScaleType.FIT_XY);
        mOverlay = new DetectionOverlayView(this);
        mContainer.addView(mImage, new FrameLayout.LayoutParams(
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
        if (mService != null) mService.setListener(null);
        removePreview();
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
                mOverlay.setNpu(0);
                mOverlay.setResult(new Detection[0], mStreamW == 0
                        ? "Waiting for hailo_detector and the camera ..."
                        : "No frames analysed - detector not ready?");
            }
            mMain.postDelayed(this, STALE_MS);
        }
    };

    // HailoVisionService.Listener, called on the pipeline thread.

    @Override
    public void onStreaming(int width, int height) {
        runOnUiThread(() -> {
            if (mStreamW != width || mStreamH != height) {
                mStreamW = width;
                mStreamH = height;
                if (mPreviewView == null) mContainer.setAspect(width, height);
            }
        });
    }

    @Override
    public void onPreviewRequested(String mode, int width, int height) {
        runOnUiThread(() -> {
            if (mPreviewView != null && mPreviewW == width && mPreviewH == height) return;
            removePreview();
            mPreviewW = width;
            mPreviewH = height;
            if (HailoVisionService.PREVIEW_SURFACE.equals(mode)) {
                final SurfaceView view = new SurfaceView(this);
                view.getHolder().setFixedSize(width, height);
                view.getHolder().addCallback(new SurfaceHolder.Callback() {
                    @Override
                    public void surfaceCreated(SurfaceHolder holder) {
                        if (mService != null) mService.setPreviewSurface(holder.getSurface());
                    }

                    @Override
                    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}

                    @Override
                    public void surfaceDestroyed(SurfaceHolder holder) {
                        if (mService != null) mService.setPreviewSurface(null);
                    }
                });
                mPreviewView = view;
            } else {
                final TextureView view = new TextureView(this);
                view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                    @Override
                    public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {
                        texture.setDefaultBufferSize(mPreviewW, mPreviewH);
                        mTextureSurface = new Surface(texture);
                        if (mService != null) mService.setPreviewSurface(mTextureSurface);
                    }

                    @Override
                    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                        releaseTextureSurface();
                        return true;
                    }

                    @Override
                    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) {}

                    @Override
                    public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
                });
                mPreviewView = view;
            }
            mContainer.addView(mPreviewView, 0, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            mContainer.setAspect(width, height);
            // Analysis frame as picture in picture (bottom right, a quarter of the width).
            final FrameLayout.LayoutParams pip = new FrameLayout.LayoutParams(
                    mContainer.getWidth() > 0 ? mContainer.getWidth() / 4 : 256,
                    mContainer.getHeight() > 0 ? mContainer.getHeight() / 4 : 150,
                    Gravity.BOTTOM | Gravity.END);
            mImage.setLayoutParams(pip);
            mImage.bringToFront();
        });
    }

    private void releaseTextureSurface() {
        if (mService != null) mService.setPreviewSurface(null);
        if (mTextureSurface != null) {
            mTextureSurface.release();
            mTextureSurface = null;
        }
    }

    private void removePreview() {
        if (mPreviewView == null) return;
        if (mPreviewView instanceof TextureView) releaseTextureSurface();
        else if (mService != null) mService.setPreviewSurface(null);
        mContainer.removeView(mPreviewView);
        mPreviewView = null;
        mImage.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (mStreamW > 0) mContainer.setAspect(mStreamW, mStreamH);
    }

    @Override
    public void onResult(Detection[] detections, Bitmap frame, float fps, double detectMs, float npuPercent) {
        final String status = String.format("%dx%d  %.1f fps  detect %.1f ms  %d object(s)", frame.getWidth(),
                frame.getHeight(), fps, detectMs, detections.length);
        runOnUiThread(() -> {
            mLastResultMs = System.currentTimeMillis();
            if (mStreamW != frame.getWidth() || mStreamH != frame.getHeight()) {
                mStreamW = frame.getWidth();
                mStreamH = frame.getHeight();
                if (mPreviewView == null) mContainer.setAspect(mStreamW, mStreamH);
            }
            mImage.setImageBitmap(frame);
            mOverlay.setNpu(npuPercent);
            mOverlay.setResult(detections, status);
        });
    }
}
