package com.asiks.hailovision;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.util.Log;
import android.util.Size;

import java.nio.ByteBuffer;
import java.util.Collections;

import vendor.asiks.hailo.Detection;
import vendor.asiks.hailo.IHailoDetector;

/**
 * Camera pipeline: reads the CSI camera (the one that is not an external USB camera), converts the
 * frames to RGB and sends them to the vendor.asiks.hailo.IHailoDetector service, which runs the model
 * on the Hailo-8. Results are logged and broadcast as ACTION_DETECTIONS.
 *
 * The rear view camera app only uses the external USB capture device, so the CSI camera is exclusive
 * to this service.
 */
public class HailoVisionService extends Service {
    static final String TAG = "HailoVision";
    public static final String ACTION_DETECTIONS = "com.asiks.hailovision.action.DETECTIONS";

    private static final String DETECTOR_NAME = IHailoDetector.DESCRIPTOR + "/default";
    private static final String CHANNEL_ID = "hailovision";
    private static final int TARGET_WIDTH = 640;
    private static final int TARGET_HEIGHT = 480;
    private static final long MIN_FRAME_INTERVAL_MS = 100; // at most 10 inferences per second
    private static final float MIN_SCORE = 0.35f;
    private static final long RETRY_DELAY_MS = 5000;
    private static final long STATS_INTERVAL_MS = 5000;

    private HandlerThread mThread;
    private Handler mHandler;
    private boolean mStarted;

    private CameraDevice mCamera;
    private CameraCaptureSession mSession;
    private ImageReader mReader;
    private IHailoDetector mDetector;

    private SharedMemory mFrameMemory;
    private ByteBuffer mFrameBuffer;
    private int mFrameBytes;

    private long mLastFrameMs;
    private long mStatsStartMs;
    private int mStatsFrames;
    private int mStatsErrors;
    private String mLastSummary = "";

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, getString(R.string.app_name),
                NotificationManager.IMPORTANCE_MIN));
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!mStarted) {
            mStarted = true;
            mThread = new HandlerThread("hailovision");
            mThread.start();
            mHandler = new Handler(mThread.getLooper());
            mHandler.post(this::connect);
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (mHandler != null) {
            mHandler.removeCallbacksAndMessages(null);
            mHandler.post(this::closeCamera);
            mThread.quitSafely();
        }
        super.onDestroy();
    }

    /** Waits for the detector service, then opens the camera. Runs on the pipeline thread. */
    private void connect() {
        if (mDetector == null) {
            Log.i(TAG, "waiting for " + DETECTOR_NAME);
            IBinder binder = ServiceManager.waitForDeclaredService(DETECTOR_NAME);
            if (binder == null) {
                mHandler.postDelayed(this::connect, RETRY_DELAY_MS);
                return;
            }
            mDetector = IHailoDetector.Stub.asInterface(binder);
            try {
                binder.linkToDeath(() -> {
                    Log.w(TAG, "detector service died");
                    mHandler.post(() -> mDetector = null);
                }, 0);
                Log.i(TAG, "detector status: " + mDetector.getStatus());
            } catch (RemoteException e) {
                Log.w(TAG, "detector not reachable", e);
                mDetector = null;
                mHandler.postDelayed(this::connect, RETRY_DELAY_MS);
                return;
            }
        }
        openCamera();
    }

    private void openCamera() {
        CameraManager manager = getSystemService(CameraManager.class);
        try {
            String cameraId = null;
            Size size = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                    continue; // USB capture device, reserved for the rear view camera
                }
                StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) continue;
                size = chooseSize(map.getOutputSizes(ImageFormat.YUV_420_888));
                if (size != null) {
                    cameraId = id;
                    break;
                }
            }
            if (cameraId == null) {
                Log.w(TAG, "no CSI camera found, retrying");
                mHandler.postDelayed(this::openCamera, RETRY_DELAY_MS);
                return;
            }
            Log.i(TAG, "using camera " + cameraId + " at " + size);
            mReader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            mReader.setOnImageAvailableListener(this::onImage, mHandler);
            manager.openCamera(cameraId, mStateCallback, mHandler);
        } catch (CameraAccessException | SecurityException e) {
            Log.e(TAG, "cannot open camera", e);
            scheduleRestart();
        }
    }

    /** Smallest size that is at least TARGET_WIDTH x TARGET_HEIGHT, otherwise the largest one. */
    private static Size chooseSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return null;
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() >= TARGET_WIDTH && s.getHeight() >= TARGET_HEIGHT
                    && (best == null || (long) s.getWidth() * s.getHeight()
                            < (long) best.getWidth() * best.getHeight())) {
                best = s;
            }
        }
        if (best != null) return best;
        for (Size s : sizes) {
            if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        return best;
    }

    private final CameraDevice.StateCallback mStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            mCamera = camera;
            try {
                camera.createCaptureSession(Collections.singletonList(mReader.getSurface()),
                        mSessionCallback, mHandler);
            } catch (CameraAccessException e) {
                Log.e(TAG, "createCaptureSession failed", e);
                scheduleRestart();
            }
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            Log.w(TAG, "camera disconnected");
            scheduleRestart();
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            Log.e(TAG, "camera error " + error);
            scheduleRestart();
        }
    };

    private final CameraCaptureSession.StateCallback mSessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession session) {
            mSession = session;
            try {
                CaptureRequest.Builder request = mCamera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(mReader.getSurface());
                session.setRepeatingRequest(request.build(), null, mHandler);
                mStatsStartMs = System.currentTimeMillis();
                Log.i(TAG, "streaming");
            } catch (CameraAccessException e) {
                Log.e(TAG, "setRepeatingRequest failed", e);
                scheduleRestart();
            }
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession session) {
            Log.e(TAG, "session configuration failed");
            scheduleRestart();
        }
    };

    private void scheduleRestart() {
        mHandler.removeCallbacksAndMessages(null);
        closeCamera();
        mHandler.postDelayed(this::connect, RETRY_DELAY_MS);
    }

    private void closeCamera() {
        if (mSession != null) {
            mSession.close();
            mSession = null;
        }
        if (mCamera != null) {
            mCamera.close();
            mCamera = null;
        }
        if (mReader != null) {
            mReader.close();
            mReader = null;
        }
    }

    private void onImage(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) return;
        try {
            final long now = System.currentTimeMillis();
            if (now - mLastFrameMs < MIN_FRAME_INTERVAL_MS) return;
            mLastFrameMs = now;
            processFrame(image);
        } finally {
            image.close();
        }
        logStats();
    }

    private void processFrame(Image image) {
        final IHailoDetector detector = mDetector;
        if (detector == null) {
            mHandler.post(this::connect);
            return;
        }
        final int w = image.getWidth();
        final int h = image.getHeight();
        try {
            ensureFrameMemory(w * h * 3);
            YuvConverter.toRgb(image, mFrameBuffer);
            Detection[] detections;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.dup(mFrameMemory.getFileDescriptor())) {
                detections = detector.detect(fd, w, h, MIN_SCORE);
            }
            mStatsFrames++;
            publish(detections);
        } catch (RemoteException | java.io.IOException | ErrnoException | RuntimeException e) {
            mStatsErrors++;
            Log.w(TAG, "detect failed: " + e);
        }
    }

    private void ensureFrameMemory(int bytes) throws ErrnoException {
        if (mFrameMemory != null && mFrameBytes == bytes) return;
        if (mFrameMemory != null) {
            SharedMemory.unmap(mFrameBuffer);
            mFrameMemory.close();
        }
        mFrameMemory = SharedMemory.create("hailo_frame", bytes);
        mFrameBuffer = mFrameMemory.mapReadWrite();
        mFrameBytes = bytes;
    }

    private void publish(Detection[] detections) {
        final int n = detections.length;
        final String[] labels = new String[n];
        final float[] scores = new float[n];
        final float[] boxes = new float[n * 4];
        StringBuilder summary = new StringBuilder();
        for (int i = 0; i < n; i++) {
            Detection d = detections[i];
            labels[i] = d.label;
            scores[i] = d.score;
            boxes[i * 4] = d.left;
            boxes[i * 4 + 1] = d.top;
            boxes[i * 4 + 2] = d.right;
            boxes[i * 4 + 3] = d.bottom;
            summary.append(d.label).append(String.format(" %.2f", d.score));
            if (i < n - 1) summary.append(", ");
        }
        mLastSummary = summary.toString();

        Intent intent = new Intent(ACTION_DETECTIONS);
        intent.putExtra("timestamp", System.currentTimeMillis());
        intent.putExtra("labels", labels);
        intent.putExtra("scores", scores);
        intent.putExtra("boxes", boxes); // left, top, right, bottom per detection, normalized
        sendBroadcast(intent);
    }

    private void logStats() {
        final long now = System.currentTimeMillis();
        final long elapsed = now - mStatsStartMs;
        if (elapsed < STATS_INTERVAL_MS) return;
        Log.i(TAG, String.format("%.1f fps, %d errors, last: [%s]", mStatsFrames * 1000.0 / elapsed, mStatsErrors,
                mLastSummary));
        mStatsStartMs = now;
        mStatsFrames = 0;
        mStatsErrors = 0;
    }
}
