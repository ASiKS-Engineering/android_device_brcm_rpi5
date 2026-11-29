package com.asiks.hailovision;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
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
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SharedMemory;
import android.os.SystemProperties;
import android.system.ErrnoException;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
    /**
     * A confirmed speed limit sign (see {@link SpeedLimitFilter}). Extras: "speed" (int, km/h, 0 = end of
     * limit), "score" (float), "label" (String), "timestamp" (long, ms). Only senders holding
     * {@link #PERMISSION_SEND_SPEED_LIMIT} reach receivers that require it, so other apps cannot fake signs.
     */
    public static final String ACTION_SPEED_LIMIT = "com.asiks.hailovision.action.SPEED_LIMIT";
    public static final String PERMISSION_SEND_SPEED_LIMIT = "com.asiks.hailovision.permission.SEND_SPEED_LIMIT";

    /** Receives every result on the pipeline thread (not the main thread). */
    public interface Listener {
        /** The camera is streaming; frames are analysed at this size. */
        void onStreaming(int width, int height);

        /** {@code frame} is the exact image that was sent to the detector; npuPercent is the Hailo-8 load. */
        void onResult(Detection[] detections, Bitmap frame, float fps, double detectMs, float npuPercent);
    }

    public class LocalBinder extends Binder {
        public HailoVisionService getService() {
            return HailoVisionService.this;
        }
    }

    private final IBinder mBinder = new LocalBinder();

    private static final String DETECTOR_NAME = IHailoDetector.DESCRIPTOR + "/default";
    private static final String CHANNEL_ID = "hailovision";
    private static final int TARGET_WIDTH = 640;
    private static final int TARGET_HEIGHT = 480;
    private static final long MIN_FRAME_INTERVAL_MS = 25; // the camera delivers 30 fps, so effectively every frame
    private static final float MIN_SCORE = 0.35f;
    private static final long RETRY_DELAY_MS = 5000;
    private static final long STATS_INTERVAL_MS = 5000;
    private static final long WATCHDOG_INTERVAL_MS = 2000;
    private static final long WATCHDOG_TIMEOUT_MS = 6000; // the libcamera HAL occasionally stops returning buffers

    private HandlerThread mThread;
    private Handler mHandler;
    private boolean mStarted;
    private boolean mForeground;

    private CameraDevice mCamera;
    private CameraCaptureSession mSession;
    private ImageReader mReader;
    private IHailoDetector mDetector;

    private SharedMemory mFrameMemory;
    private ByteBuffer mFrameBuffer;
    private int mFrameBytes;

    private long mLastFrameMs;
    private volatile long mLastImageMs;
    private long mStatsStartMs;
    private int mStatsFrames;
    private int mStatsErrors;
    private final YuvConverter mConverter = new YuvConverter();
    private int[] mArgb;
    private int mStatsCameraFrames;
    private final SpeedLimitFilter mSpeedLimitFilter = new SpeedLimitFilter();
    private double mStatsConvertMs;
    private double mStatsDetectMs;
    private double mStatsBitmapMs;
    // Test override: adb shell setprop debug.hailovision.interval_ms 0
    private long mMinFrameIntervalMs = MIN_FRAME_INTERVAL_MS;
    private String mLastSummary = "";

    private volatile Listener mListener;
    private Size mAnalysisSize;
    private float mFps;
    private float mNpuPercent;
    private long mLastStatusMs;

    /** Registers the viewer. Replays the stream size if the camera is already running. */
    public void setListener(Listener listener) {
        mListener = listener;
        if (listener != null && mHandler != null) {
            mHandler.post(() -> {
                if (mAnalysisSize != null && mSession != null) {
                    listener.onStreaming(mAnalysisSize.getWidth(), mAnalysisSize.getHeight());
                }
            });
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, getString(R.string.app_name),
                NotificationManager.IMPORTANCE_MIN));
        enterForeground();
    }

    /** Becomes a camera foreground service. Fails (without crashing) while CAMERA is not granted. */
    private void enterForeground() {
        if (mForeground) return;
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        try {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            mForeground = true;
        } catch (SecurityException e) {
            Log.e(TAG, "cannot run as camera foreground service: " + e.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        enterForeground();
        if (!mForeground) {
            stopSelf();
            return START_NOT_STICKY;
        }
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
        return mBinder;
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
            mMinFrameIntervalMs = SystemProperties.getLong("debug.hailovision.interval_ms", MIN_FRAME_INTERVAL_MS);
            mAnalysisSize = size;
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
        StringBuilder all = new StringBuilder();
        for (Size s : sizes) all.append(s).append(' ');
        Log.i(TAG, "YUV_420_888 sizes: " + all);
        // Test override: adb shell setprop debug.hailovision.size 1280x720
        final String override = SystemProperties.get("debug.hailovision.size", "");
        for (Size s : sizes) {
            if (override.equals(s.getWidth() + "x" + s.getHeight())) {
                Log.i(TAG, "size override " + override);
                return s;
            }
        }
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
            createSession();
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

    /** Creates the capture session for the analysis reader and, when set, the preview surface. */
    private void createSession() {
        final List<Surface> surfaces = new ArrayList<>();
        surfaces.add(mReader.getSurface());
        try {
            mCamera.createCaptureSession(surfaces, mSessionCallback, mHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "createCaptureSession failed", e);
            scheduleRestart();
        }
    }

    private final CameraCaptureSession.StateCallback mSessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession session) {
            mSession = session;
            try {
                CaptureRequest.Builder request = mCamera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(mReader.getSurface());
                final Range<Integer> fps = chooseFpsRange();
                if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
                session.setRepeatingRequest(request.build(), null, mHandler);
                mStatsStartMs = System.currentTimeMillis();
                mLastImageMs = mStatsStartMs;
                mHandler.postDelayed(mWatchdog, WATCHDOG_INTERVAL_MS);
                Log.i(TAG, "streaming");
                final Listener listener = mListener;
                if (listener != null && mAnalysisSize != null) {
                    listener.onStreaming(mAnalysisSize.getWidth(), mAnalysisSize.getHeight());
                }
            } catch (CameraAccessException | IllegalStateException e) {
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

    /**
     * The highest frame rate the camera offers, preferably fixed (lower == upper). With a wide range the auto exposure
     * stretches the frame time in dim light (15 fps measured indoors), which starves the detector.
     * Test override: adb shell setprop debug.hailovision.fps 30
     */
    private Range<Integer> chooseFpsRange() {
        try {
            final CameraCharacteristics c = getSystemService(CameraManager.class).getCameraCharacteristics(mCamera.getId());
            final Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges == null || ranges.length == 0) return null;
            final int cap = SystemProperties.getInt("debug.hailovision.fps", Integer.MAX_VALUE);
            Range<Integer> best = null;
            StringBuilder all = new StringBuilder();
            for (Range<Integer> r : ranges) {
                all.append(r).append(' ');
                if (r.getUpper() > cap) continue;
                if (best == null || r.getUpper() > best.getUpper()
                        || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) {
                    best = r;
                }
            }
            Log.i(TAG, "AE fps ranges: " + all + "-> " + best);
            return best;
        } catch (CameraAccessException | IllegalArgumentException e) {
            Log.w(TAG, "cannot read fps ranges: " + e);
            return null;
        }
    }

    /** Restarts the camera when no image has arrived for a while. */
    private final Runnable mWatchdog = new Runnable() {
        @Override
        public void run() {
            if (mSession == null) return;
            if (System.currentTimeMillis() - mLastImageMs > WATCHDOG_TIMEOUT_MS) {
                Log.w(TAG, "no camera frames for " + WATCHDOG_TIMEOUT_MS + " ms, restarting the camera");
                scheduleRestart();
                return;
            }
            mHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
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
        mLastImageMs = System.currentTimeMillis();
        mStatsCameraFrames++;
        try {
            final long now = System.currentTimeMillis();
            if (now - mLastFrameMs < mMinFrameIntervalMs) return;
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
        logFrameLayoutOnce(image);
        try {
            final long tConv = System.nanoTime();
            ensureFrameMemory(w * h * 3);
            final Listener viewer = mListener;
            if (viewer != null && (mArgb == null || mArgb.length != w * h)) mArgb = new int[w * h];
            mConverter.toRgb(image, mFrameBuffer, viewer != null ? mArgb : null);
            // The HAL stream only has one buffer, so give it back before the (slow) inference.
            image.close();
            Detection[] detections;
            final long t0 = System.nanoTime();
            mStatsConvertMs += (t0 - tConv) / 1e6;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.dup(mFrameMemory.getFileDescriptor())) {
                detections = detector.detect(fd, w, h, MIN_SCORE);
            }
            final double detectMs = (System.nanoTime() - t0) / 1e6;
            mStatsDetectMs += detectMs;
            mStatsFrames++;
            publish(detections);
            updateNpuUtilization(detector);
            final Listener listener = viewer;
            if (listener != null) {
                final long tBmp = System.nanoTime();
                listener.onResult(detections, Bitmap.createBitmap(mArgb, w, h, Bitmap.Config.ARGB_8888), mFps,
                        detectMs, mNpuPercent);
                mStatsBitmapMs += (System.nanoTime() - tBmp) / 1e6;
            }
        } catch (RemoteException | java.io.IOException | ErrnoException | RuntimeException e) {
            mStatsErrors++;
            Log.w(TAG, "detect failed: " + e);
        }
    }

    /**
     * Reads the accelerator utilization from the detector status ("ready frames=.. avg_ms=.. npu=7.4") at
     * most once per second.
     */
    private void updateNpuUtilization(IHailoDetector detector) {
        final long now = System.currentTimeMillis();
        if (now - mLastStatusMs < 1000) return;
        mLastStatusMs = now;
        try {
            final String status = detector.getStatus();
            final int i = status.indexOf("npu=");
            if (i >= 0) {
                int end = status.indexOf(' ', i);
                if (end < 0) end = status.length();
                mNpuPercent = Float.parseFloat(status.substring(i + 4, end));
            }
        } catch (RemoteException | NumberFormatException e) {
            Log.w(TAG, "cannot read detector status: " + e);
        }
    }

    private int mLoggedLayoutW;
    private int mLoggedLayoutCount;

    /**
     * Logs the plane layout of the first frames and whether every row of the luma plane is identical.
     * Identical rows over the whole height cannot come from a real image; that points at a stride
     * problem in the camera HAL (every row read from the same memory).
     */
    private void logFrameLayoutOnce(Image image) {
        if (mLoggedLayoutW == image.getWidth() && mLoggedLayoutCount >= 3) return;
        if (mLoggedLayoutW != image.getWidth()) mLoggedLayoutCount = 0;
        mLoggedLayoutW = image.getWidth();
        mLoggedLayoutCount++;

        final Image.Plane[] planes = image.getPlanes();
        final ByteBuffer y = planes[0].getBuffer();
        final int w = image.getWidth();
        final int h = image.getHeight();
        final int stride = planes[0].getRowStride();
        int differing = 0;
        long checked = 0;
        for (int row = 1; row < h; row++) {
            checked++;
            boolean same = true;
            for (int x = 0; x < w && same; x += 7) {
                if (y.get(row * stride + x) != y.get(x)) same = false;
            }
            if (!same) differing++;
        }
        Log.i(TAG, String.format("frame %dx%d format=0x%x stride Y=%d U=%d/%d V=%d/%d, rows differing from row 0: %d of %d%s",
                w, h, image.getFormat(), stride, planes[1].getRowStride(), planes[1].getPixelStride(),
                planes[2].getRowStride(), planes[2].getPixelStride(), differing, checked,
                differing == 0 ? "  <-- ALL ROWS IDENTICAL" : ""));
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

        final long now = System.currentTimeMillis();
        final SpeedLimitFilter.Result sign = mSpeedLimitFilter.onFrame(detections, now);
        if (sign != null) {
            Log.i(TAG, String.format("speed limit %d (%s, %.2f)", sign.speed, sign.label, sign.score));
            Intent sli = new Intent(ACTION_SPEED_LIMIT);
            sli.putExtra("timestamp", now);
            sli.putExtra("speed", sign.speed);
            sli.putExtra("score", sign.score);
            sli.putExtra("label", sign.label);
            sendBroadcast(sli);
        }
    }

    private void logStats() {
        final long now = System.currentTimeMillis();
        final long elapsed = now - mStatsStartMs;
        if (elapsed >= 1000) mFps = mStatsFrames * 1000.0f / elapsed;
        if (elapsed < STATS_INTERVAL_MS) return;
        final int n = Math.max(1, mStatsFrames);
        Log.i(TAG, String.format("%.1f fps (camera %.1f fps), %d errors, avg ms: yuv->rgb %.1f detect %.1f bitmap %.1f,"
                + " last: [%s]", mStatsFrames * 1000.0 / elapsed, mStatsCameraFrames * 1000.0 / elapsed, mStatsErrors,
                mStatsConvertMs / n, mStatsDetectMs / n, mStatsBitmapMs / n, mLastSummary));
        mStatsStartMs = now;
        mStatsFrames = 0;
        mStatsCameraFrames = 0;
        mStatsErrors = 0;
        mStatsConvertMs = 0;
        mStatsDetectMs = 0;
        mStatsBitmapMs = 0;
    }
}
