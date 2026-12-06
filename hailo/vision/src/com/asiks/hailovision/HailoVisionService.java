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
import android.os.SystemClock;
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
     * A confirmed speed limit sign (see {@link SpeedSignTracker}), sent once per sign place after the signs left
     * the picture. Extras of the sign chosen for the own lane: "speed" (int, km/h, 0 = end of limit), "score"
     * (float), "label" (String), "timestamp" (long, ms), "mount" (String: overhead, left, right), "lateral_m"
     * (float, offset from the camera axis, positive = right), "height_m" (float, above the camera), "distance_m"
     * (float, at the nearest view; needs the field of view, rough). All signs of the place, nearest to the own
     * lane first (index 0 = the chosen one): "cand_speed" (int[]), "cand_score" (float[]), "cand_label",
     * "cand_mount" (String[]), "cand_lateral_m", "cand_height_m", "cand_distance_m" (float[]). Only senders
     * holding {@link #PERMISSION_SEND_SPEED_LIMIT} reach receivers that require it, so other apps cannot fake
     * signs.
     */
    public static final String ACTION_SPEED_LIMIT = "com.asiks.hailovision.action.SPEED_LIMIT";
    public static final String PERMISSION_SEND_SPEED_LIMIT = "com.asiks.hailovision.permission.SEND_SPEED_LIMIT";

    /** Receives every result on the pipeline thread (not the main thread). */
    public interface Listener {
        /** The camera is streaming; frames are analysed at this size. */
        void onStreaming(int width, int height);

        /** {@code frame} is the exact image that was sent to the detector; npuPercent is the Hailo-8 load. */
        void onResult(Detection[] detections, Bitmap frame, float fps, double detectMs, float npuPercent);

        /**
         * A second camera stream for display is requested ({@link #PREVIEW_TEXTURE} or {@link #PREVIEW_SURFACE}):
         * the viewer should create a surface of this size and pass it to {@link #setPreviewSurface}.
         */
        default void onPreviewRequested(String mode, int width, int height) {}
    }

    /*
     * Prototype for sharing the camera with a display stream (AR navigation). Selected with
     * adb shell setprop debug.hailovision.preview <off|yuv|texture|surface> (and restart the service):
     *   yuv     - second YUV_420_888 ImageReader, only checked and counted (tests the HAL with two streams)
     *   texture - second PRIVATE stream into a TextureView of the viewer (GPU import)
     *   surface - second PRIVATE stream into a SurfaceView of the viewer (composer path)
     * The size comes from debug.hailovision.preview_size (default 1280x720). It must differ from the analysis
     * size, otherwise the HAL derives the stream by a software copy instead of a second ISP output.
     */
    static final String PREVIEW_OFF = "off";
    static final String PREVIEW_YUV = "yuv";
    static final String PREVIEW_TEXTURE = "texture";
    static final String PREVIEW_SURFACE = "surface";
    private static final String DEFAULT_PREVIEW_SIZE = "1280x720";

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
    private static final long DETECT_TIMEOUT_MS = 5000; // a detect() call normally takes ~50 ms

    /*
     * Threads: the pipeline thread (mHandler) owns the camera, the frame conversion, the watchdog and all state.
     * The blocking binder calls to the detector (detect, waiting for the service) run on a separate detect
     * thread, so a hanging detector cannot stall the camera or the watchdog. Only one detect() call is in flight;
     * camera frames that arrive meanwhile are dropped.
     */
    private HandlerThread mThread;
    private Handler mHandler;
    private HandlerThread mDetectThread;
    private Handler mDetectHandler;
    private boolean mStarted;
    private boolean mForeground;

    private CameraDevice mCamera;
    private CameraCaptureSession mSession;
    private ImageReader mReader;
    private Image mPendingImage; // newest frame that arrived while detect() was running
    private int mCameraGeneration; // invalidates callbacks of a camera that was closed meanwhile
    private IHailoDetector mDetector;
    private boolean mDetectorRequested; // waiting for the detector service on the detect thread
    private boolean mDetectBusy;
    private long mDetectStartMs;
    private int mDetectGeneration; // invalidates the result of an abandoned detect() call
    private static final int MAX_ABANDONED_CALLS = 2;
    private final List<HandlerThread> mAbandonedThreads = new ArrayList<>(); // still blocked in a binder call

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
    private final SpeedSignTracker mSpeedSigns = new SpeedSignTracker();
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

    private String mPreviewMode = PREVIEW_OFF;
    private Size mPreviewSize;
    private ImageReader mPreviewReader; // PREVIEW_YUV
    private Surface mPreviewSurface; // PREVIEW_TEXTURE / PREVIEW_SURFACE, owned by the viewer
    private boolean mPreviewFailed; // the session with the preview stream could not be configured
    private int mStatsPreviewFrames;
    private final LayoutLog mAnalysisLayout = new LayoutLog("analysis");
    private final LayoutLog mPreviewLayout = new LayoutLog("preview");

    /** Registers the viewer. Replays the stream size and a pending preview request. */
    public void setListener(Listener listener) {
        mListener = listener;
        if (listener != null && mHandler != null) {
            mHandler.post(() -> {
                if (mAnalysisSize != null && mSession != null) {
                    listener.onStreaming(mAnalysisSize.getWidth(), mAnalysisSize.getHeight());
                }
                requestPreviewSurface();
            });
        }
    }

    /**
     * Adds (or with null removes) the viewer's preview surface to the camera session. With null it returns once
     * the session no longer uses the surface, so the caller may release it afterwards.
     */
    public void setPreviewSurface(Surface surface) {
        runOnPipeline(() -> {
            if (surface != null && mRemoteSurface) {
                // HailoVision's own viewer takes the stream from the remote client.
                notifyRemoteStopped(IHailoVisionPreviewCallback.REASON_REPLACED);
            }
            if (surface != null || !mRemoteSurface) applyPreviewSurface(surface, false);
        }, surface == null);
    }

    /** Runs r on the pipeline thread; with wait, returns once it ran (at most 2 s). */
    private void runOnPipeline(Runnable r, boolean wait) {
        final Handler handler = mHandler;
        if (handler == null) return;
        final CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        });
        if (wait) {
            try {
                done.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Sets the display surface of the session (null removes it). remote: owned by the attached client. */
    private void applyPreviewSurface(Surface surface, boolean remote) {
        mRemoteSurface = remote && surface != null;
        if (mPreviewSurface == surface) return;
        mPreviewSurface = surface;
        mPreviewFailed = false;
        if (mCamera != null && mReader != null) recreateSession();
    }

    /*
     * IHailoVisionPreview: one remote client (the navigation app) at a time. All state on the pipeline thread.
     */
    private IHailoVisionPreviewCallback mRemote;
    private IBinder.DeathRecipient mRemoteDeath;
    private boolean mRemoteSurface; // mPreviewSurface belongs to mRemote
    private boolean mRemoteStreaming; // onPreviewStarted was sent and no onPreviewStopped since

    private final IHailoVisionPreview.Stub mPreviewBinder = new IHailoVisionPreview.Stub() {
        @Override
        public int getVersion() {
            return IHailoVisionPreview.VERSION;
        }

        @Override
        public void attach(IHailoVisionPreviewCallback callback) {
            if (callback == null) return;
            final int uid = Binder.getCallingUid();
            runOnPipeline(() -> attachRemote(callback, uid), false);
        }

        @Override
        public void setSurface(IHailoVisionPreviewCallback callback, Surface surface) {
            if (callback == null) return;
            runOnPipeline(() -> {
                if (!isRemote(callback)) {
                    Log.w(TAG, "preview client: setSurface from a client that is not attached");
                    return;
                }
                if (surface == null) {
                    if (mRemoteSurface) {
                        notifyRemoteStopped(0);
                        applyPreviewSurface(null, false);
                    }
                    return;
                }
                Log.i(TAG, "preview client: surface set");
                applyPreviewSurface(surface, true);
            }, surface == null);
        }

        @Override
        public void detach(IHailoVisionPreviewCallback callback) {
            if (callback == null) return;
            runOnPipeline(() -> {
                if (isRemote(callback)) detachRemote();
            }, true);
        }
    };

    private boolean isRemote(IHailoVisionPreviewCallback callback) {
        return mRemote != null && mRemote.asBinder() == callback.asBinder();
    }

    private void attachRemote(IHailoVisionPreviewCallback callback, int uid) {
        if (isRemote(callback)) {
            notifyRemoteAvailable();
            return;
        }
        if (mRemote != null) {
            notifyRemoteStopped(IHailoVisionPreviewCallback.REASON_REPLACED);
            detachRemote();
        }
        final IBinder binder = callback.asBinder();
        final IBinder.DeathRecipient death = () -> mHandler.post(() -> {
            if (mRemote != null && mRemote.asBinder() == binder) {
                Log.i(TAG, "preview client died");
                detachRemote();
            }
        });
        try {
            binder.linkToDeath(death, 0);
        } catch (RemoteException e) {
            return; // already dead
        }
        mRemote = callback;
        mRemoteDeath = death;
        Log.i(TAG, "preview client attached (uid " + uid + ")");
        notifyRemoteAvailable();
    }

    private void detachRemote() {
        if (mRemote == null) return;
        if (mRemoteSurface) applyPreviewSurface(null, false);
        mRemote.asBinder().unlinkToDeath(mRemoteDeath, 0);
        mRemote = null;
        mRemoteDeath = null;
        mRemoteStreaming = false;
        Log.i(TAG, "preview client detached");
    }

    /** Tells the remote client the display size once the camera is open. Pipeline thread. */
    private void notifyRemoteAvailable() {
        final IHailoVisionPreviewCallback remote = mRemote;
        if (remote == null || mCamera == null) return;
        try {
            if (mPreviewSize == null || PREVIEW_YUV.equals(mPreviewMode)) {
                remote.onPreviewStopped(IHailoVisionPreviewCallback.REASON_UNAVAILABLE);
            } else {
                remote.onPreviewAvailable(mPreviewSize.getWidth(), mPreviewSize.getHeight());
            }
        } catch (RemoteException e) {
            Log.w(TAG, "preview client unreachable", e);
        }
    }

    private void notifyRemoteStarted() {
        final IHailoVisionPreviewCallback remote = mRemote;
        if (remote == null) return;
        mRemoteStreaming = true;
        try {
            remote.onPreviewStarted();
        } catch (RemoteException e) {
            Log.w(TAG, "preview client unreachable", e);
        }
    }

    /** reason 0: the client removed the surface itself, so only the state is reset. */
    private void notifyRemoteStopped(int reason) {
        final IHailoVisionPreviewCallback remote = mRemote;
        final boolean wasStreaming = mRemoteStreaming;
        mRemoteStreaming = false;
        if (remote == null || reason == 0) return;
        if (!wasStreaming && reason == IHailoVisionPreviewCallback.REASON_CAMERA_CLOSED) return;
        try {
            remote.onPreviewStopped(reason);
        } catch (RemoteException e) {
            Log.w(TAG, "preview client unreachable", e);
        }
    }

    private void requestPreviewSurface() {
        final Listener listener = mListener;
        if (listener == null || mPreviewSize == null || mPreviewFailed) return;
        if (PREVIEW_TEXTURE.equals(mPreviewMode) || PREVIEW_SURFACE.equals(mPreviewMode)) {
            listener.onPreviewRequested(mPreviewMode, mPreviewSize.getWidth(), mPreviewSize.getHeight());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, getString(R.string.app_name),
                NotificationManager.IMPORTANCE_MIN));
        enterForeground();
        // Created here (not in onStartCommand) so that binder calls of a client that binds first find the thread.
        mThread = new HandlerThread("hailovision");
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        startDetectThread();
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
            mHandler.post(() -> {
                requestDetector();
                openCamera();
            });
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (IHailoVisionPreview.ACTION_BIND.equals(intent.getAction())) return mPreviewBinder;
        return mBinder;
    }

    @Override
    public void onDestroy() {
        if (mHandler != null) {
            mHandler.removeCallbacksAndMessages(null);
            mHandler.post(this::closeCamera);
            mThread.quitSafely();
        }
        if (mDetectThread != null) mDetectThread.quit();
        super.onDestroy();
    }

    private void startDetectThread() {
        mDetectThread = new HandlerThread("hailovision-detect");
        mDetectThread.start();
        mDetectHandler = new Handler(mDetectThread.getLooper());
    }

    /**
     * Looks up the detector service on the detect thread (waitForDeclaredService blocks until it is registered)
     * and hands it to the pipeline thread. At most one lookup runs at a time. Pipeline thread.
     */
    private void requestDetector() {
        if (mDetector != null || mDetectorRequested) return;
        mDetectorRequested = true;
        final Handler detectHandler = mDetectHandler;
        detectHandler.post(new Runnable() {
            @Override
            public void run() {
                Log.i(TAG, "waiting for " + DETECTOR_NAME);
                final IBinder binder = ServiceManager.waitForDeclaredService(DETECTOR_NAME);
                IHailoDetector detector = null;
                if (binder != null) {
                    detector = IHailoDetector.Stub.asInterface(binder);
                    try {
                        Log.i(TAG, "detector status: " + detector.getStatus());
                    } catch (RemoteException e) {
                        Log.w(TAG, "detector not reachable: " + e);
                        detector = null;
                    }
                }
                if (detector == null) {
                    detectHandler.postDelayed(this, RETRY_DELAY_MS);
                    return;
                }
                final IHailoDetector found = detector;
                mHandler.post(() -> onDetectorFound(found));
            }
        });
    }

    private void onDetectorFound(IHailoDetector detector) {
        mDetectorRequested = false;
        try {
            detector.asBinder().linkToDeath(() -> mHandler.post(() -> {
                if (mDetector != detector) return;
                Log.w(TAG, "detector service died");
                mDetector = null;
                requestDetector();
            }), 0);
        } catch (RemoteException e) {
            Log.w(TAG, "detector died right away");
            requestDetector();
            return;
        }
        mDetector = detector;
    }

    /**
     * A detect() call did not return within DETECT_TIMEOUT_MS. Binder calls cannot be cancelled, so the detect
     * thread is abandoned (it ends once the call returns) and a fresh one takes over; the detector is looked up
     * again. The frame memory is replaced as the stuck call may still read it. Pipeline thread.
     */
    private void abandonDetectCall(long ms) {
        Log.w(TAG, "detector did not answer for " + ms + " ms, abandoning the call and reconnecting");
        mDetectGeneration++;
        mDetectBusy = false;
        mStatsErrors++;
        mDetectThread.quitSafely();
        mAbandonedThreads.add(mDetectThread);
        startDetectThread();
        releaseFrameMemory();
        mDetector = null;
        mDetectorRequested = false;
        requestDetector();
    }

    private void openCamera() {
        if (mCamera != null || mReader != null) closeCamera(); // never two readers or camera clients at once
        final int generation = ++mCameraGeneration;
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
                mHandler.postDelayed(mOpenCamera, RETRY_DELAY_MS);
                return;
            }
            Log.i(TAG, "using camera " + cameraId + " at " + size);
            mMinFrameIntervalMs = SystemProperties.getLong("debug.hailovision.interval_ms", MIN_FRAME_INTERVAL_MS);
            mAnalysisSize = size;
            mSpeedSigns.setGeometry(signGeometry(size));
            Log.i(TAG, "speed sign geometry: " + mSpeedSigns.geometry());
            mReader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            mReader.setOnImageAvailableListener(this::onImage, mHandler);
            setUpPreview(manager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
            manager.openCamera(cameraId, stateCallback(generation), mHandler);
        } catch (CameraAccessException | SecurityException e) {
            Log.e(TAG, "cannot open camera", e);
            scheduleRestart();
        }
    }

    /**
     * Reads the preview prototype properties and picks the preview size (see PREVIEW_*). With the prototype off the
     * size is still chosen, for the display surface of a remote client (IHailoVisionPreview).
     */
    private void setUpPreview(StreamConfigurationMap map) {
        mPreviewSize = null;
        mPreviewFailed = false;
        if (mPreviewReader != null) {
            mPreviewReader.close();
            mPreviewReader = null;
        }
        mPreviewMode = SystemProperties.get("debug.hailovision.preview", PREVIEW_OFF);
        if (!PREVIEW_OFF.equals(mPreviewMode) && !PREVIEW_YUV.equals(mPreviewMode)
                && !PREVIEW_TEXTURE.equals(mPreviewMode) && !PREVIEW_SURFACE.equals(mPreviewMode)) {
            Log.w(TAG, "unknown debug.hailovision.preview '" + mPreviewMode + "', preview off");
            mPreviewMode = PREVIEW_OFF;
        }
        if (map == null) return;
        final Size[] sizes = PREVIEW_YUV.equals(mPreviewMode)
                ? map.getOutputSizes(ImageFormat.YUV_420_888)
                : map.getOutputSizes(android.graphics.SurfaceTexture.class);
        final String wanted = SystemProperties.get("debug.hailovision.preview_size", DEFAULT_PREVIEW_SIZE);
        StringBuilder all = new StringBuilder();
        if (sizes != null) {
            for (Size s : sizes) {
                all.append(s).append(' ');
                if (wanted.equals(s.getWidth() + "x" + s.getHeight())) mPreviewSize = s;
            }
        }
        Log.i(TAG, "preview " + mPreviewMode + " sizes: " + all);
        if (mPreviewSize == null) {
            Log.w(TAG, "preview size " + wanted + " not offered, preview off");
            mPreviewMode = PREVIEW_OFF;
            return;
        }
        if (mPreviewSize.equals(mAnalysisSize)) {
            Log.w(TAG, "preview size equals the analysis size: the HAL will copy the analysis stream in software");
        }
        Log.i(TAG, "preview " + mPreviewMode + " at " + mPreviewSize);
        if (PREVIEW_YUV.equals(mPreviewMode)) {
            mPreviewReader = ImageReader.newInstance(mPreviewSize.getWidth(), mPreviewSize.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            mPreviewReader.setOnImageAvailableListener(this::onPreviewImage, mHandler);
        }
    }

    /** The preview surface of the current mode, or null if the session runs without preview. */
    private Surface previewTarget() {
        if (mPreviewFailed) return null;
        if (mPreviewReader != null) return mPreviewReader.getSurface();
        if (mPreviewSurface != null && mPreviewSurface.isValid()) return mPreviewSurface;
        return null;
    }

    private void recreateSession() {
        mHandler.removeCallbacks(mWatchdog);
        if (mSession != null) {
            mSession.close();
            mSession = null;
        }
        createSession();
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

    /** Callbacks for one openCamera() call; ignored (and the device closed) once a newer call or close followed. */
    private CameraDevice.StateCallback stateCallback(int generation) {
        return new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                if (generation != mCameraGeneration) {
                    camera.close();
                    return;
                }
                mCamera = camera;
                notifyRemoteAvailable();
                createSession();
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                if (generation != mCameraGeneration) {
                    camera.close();
                    return;
                }
                Log.w(TAG, "camera disconnected");
                scheduleRestart();
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                if (generation != mCameraGeneration) {
                    camera.close();
                    return;
                }
                Log.e(TAG, "camera error " + error);
                scheduleRestart();
            }
        };
    }

    /** Creates the capture session for the analysis reader and, when set, the preview surface. */
    private void createSession() {
        final List<Surface> surfaces = new ArrayList<>();
        surfaces.add(mReader.getSurface());
        final Surface preview = previewTarget();
        if (preview != null) surfaces.add(preview);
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
            if (mCamera == null || session.getDevice() != mCamera) {
                session.close(); // the camera was closed or reopened meanwhile
                return;
            }
            mSession = session;
            try {
                CaptureRequest.Builder request = mCamera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(mReader.getSurface());
                final Surface preview = previewTarget();
                if (preview != null) request.addTarget(preview);
                final Range<Integer> fps = chooseFpsRange();
                if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
                session.setRepeatingRequest(request.build(), null, mHandler);
                mStatsStartMs = System.currentTimeMillis();
                mLastImageMs = mStatsStartMs;
                mHandler.postDelayed(mWatchdog, WATCHDOG_INTERVAL_MS);
                Log.i(TAG, "streaming" + (preview != null ? " with preview " + mPreviewMode + " " + mPreviewSize : ""));
                final Listener listener = mListener;
                if (listener != null && mAnalysisSize != null) {
                    listener.onStreaming(mAnalysisSize.getWidth(), mAnalysisSize.getHeight());
                }
                if (preview == null) requestPreviewSurface();
                if (preview != null && mRemoteSurface) {
                    notifyRemoteStarted();
                } else if (mRemoteStreaming) {
                    notifyRemoteStopped(IHailoVisionPreviewCallback.REASON_CAMERA_CLOSED);
                }
            } catch (CameraAccessException | IllegalStateException e) {
                Log.e(TAG, "setRepeatingRequest failed", e);
                scheduleRestart();
            }
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession session) {
            if (mCamera == null || session.getDevice() != mCamera) return;
            if (previewTarget() != null) {
                // Keep the detector running: retry with the analysis stream only.
                Log.e(TAG, "session configuration with preview " + mPreviewMode + " " + mPreviewSize
                        + " failed, continuing without preview");
                mPreviewFailed = true;
                if (mRemoteSurface) {
                    mRemoteStreaming = true; // the client must hear about it even before a first start
                    notifyRemoteStopped(IHailoVisionPreviewCallback.REASON_CONFIG_FAILED);
                }
                mHandler.post(HailoVisionService.this::recreateSession);
                return;
            }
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

    /**
     * Restarts the camera when no image has arrived for a while, and gives up a detect() call that does not
     * return (hanging detector service).
     */
    private final Runnable mWatchdog = new Runnable() {
        @Override
        public void run() {
            if (mSession == null) return;
            final long now = System.currentTimeMillis();
            if (mDetectBusy && now - mDetectStartMs > DETECT_TIMEOUT_MS) {
                abandonDetectCall(now - mDetectStartMs);
            }
            if (now - mLastImageMs > WATCHDOG_TIMEOUT_MS) {
                Log.w(TAG, "no camera frames for " + WATCHDOG_TIMEOUT_MS + " ms, restarting the camera");
                scheduleRestart();
                return;
            }
            mHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    private final Runnable mOpenCamera = this::openCamera;

    private void scheduleRestart() {
        // Only the camera's own callbacks: a pending detect result must still arrive (it clears mDetectBusy).
        mHandler.removeCallbacks(mWatchdog);
        mHandler.removeCallbacks(mOpenCamera);
        closeCamera();
        mHandler.postDelayed(mOpenCamera, RETRY_DELAY_MS);
    }

    private void closeCamera() {
        mCameraGeneration++; // a pending openCamera() result is closed again when it arrives
        notifyRemoteStopped(IHailoVisionPreviewCallback.REASON_CAMERA_CLOSED);
        if (mPendingImage != null) {
            mPendingImage.close();
            mPendingImage = null;
        }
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
        if (mPreviewReader != null) {
            mPreviewReader.close();
            mPreviewReader = null;
        }
    }

    /** PREVIEW_YUV: checks the layout of the first frames and counts the frame rate of the second stream. */
    private void onPreviewImage(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) return;
        try {
            mStatsPreviewFrames++;
            mPreviewLayout.log(image);
        } finally {
            image.close();
        }
    }

    private void onImage(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) return;
        mLastImageMs = System.currentTimeMillis();
        mStatsCameraFrames++;
        final long now = System.currentTimeMillis();
        if (now - mLastFrameMs < mMinFrameIntervalMs) {
            image.close();
        } else if (mDetectBusy && mDetector != null) {
            // Keep the newest frame and analyse it as soon as the running detect() call returns.
            if (mPendingImage != null) mPendingImage.close();
            mPendingImage = image;
        } else {
            mLastFrameMs = now;
            try {
                processFrame(image);
            } finally {
                image.close();
            }
        }
        logStats();
    }

    private void processPendingImage() {
        final Image pending = mPendingImage;
        mPendingImage = null;
        if (pending == null) return;
        mLastFrameMs = System.currentTimeMillis();
        try {
            processFrame(pending);
        } finally {
            pending.close();
        }
    }

    /**
     * Converts the frame into the shared memory and hands it to the detect thread. Frames are skipped while the
     * detector is not connected or the previous detect() call is still running. Pipeline thread.
     */
    private void processFrame(Image image) {
        final IHailoDetector detector = mDetector;
        if (detector == null) {
            requestDetector();
            return;
        }
        if (mDetectBusy) return;
        if (!mAbandonedThreads.isEmpty()) {
            mAbandonedThreads.removeIf(t -> !t.isAlive());
            // A detector that keeps hanging would otherwise cost one blocked thread per DETECT_TIMEOUT_MS.
            if (mAbandonedThreads.size() >= MAX_ABANDONED_CALLS) return;
        }
        final int w = image.getWidth();
        final int h = image.getHeight();
        mAnalysisLayout.log(image);
        final ParcelFileDescriptor fd;
        final Bitmap frame;
        try {
            final long tConv = System.nanoTime();
            ensureFrameMemory(w * h * 3);
            final Listener viewer = mListener;
            if (viewer != null && (mArgb == null || mArgb.length != w * h)) mArgb = new int[w * h];
            mConverter.toRgb(image, mFrameBuffer, viewer != null ? mArgb : null);
            // The HAL stream only has few buffers, so give it back before the (slow) inference.
            image.close();
            final long tBmp = System.nanoTime();
            mStatsConvertMs += (tBmp - tConv) / 1e6;
            frame = viewer != null ? Bitmap.createBitmap(mArgb, w, h, Bitmap.Config.ARGB_8888) : null;
            mStatsBitmapMs += (System.nanoTime() - tBmp) / 1e6;
            fd = ParcelFileDescriptor.dup(mFrameMemory.getFileDescriptor());
        } catch (java.io.IOException | ErrnoException | RuntimeException e) {
            mStatsErrors++;
            Log.w(TAG, "frame conversion failed: " + e);
            return;
        }
        final int generation = mDetectGeneration;
        final boolean readStatus = System.currentTimeMillis() - mLastStatusMs >= 1000;
        if (readStatus) mLastStatusMs = System.currentTimeMillis();
        mDetectBusy = true;
        mDetectStartMs = System.currentTimeMillis();
        mDetectHandler.post(() -> {
            Detection[] detections = null;
            Exception error = null;
            final long t0 = System.nanoTime();
            try (ParcelFileDescriptor f = fd) {
                detections = detector.detect(f, w, h, MIN_SCORE);
            } catch (RemoteException | java.io.IOException | RuntimeException e) {
                error = e;
            }
            final double detectMs = (System.nanoTime() - t0) / 1e6;
            final float npu = detections != null && readStatus ? readNpuUtilization(detector) : Float.NaN;
            final Detection[] result = detections;
            final Exception failure = error;
            mHandler.post(() -> onDetectDone(generation, result, failure, detectMs, npu, frame));
        });
    }

    /** Result of a detect() call, back on the pipeline thread. */
    private void onDetectDone(int generation, Detection[] detections, Exception error, double detectMs, float npu,
            Bitmap frame) {
        if (generation != mDetectGeneration) {
            Log.i(TAG, "abandoned detect call returned after " + Math.round(detectMs) + " ms");
            return;
        }
        mDetectBusy = false;
        if (error != null) {
            mStatsErrors++;
            Log.w(TAG, "detect failed: " + error);
        } else {
            mStatsDetectMs += detectMs;
            mStatsFrames++;
            if (!Float.isNaN(npu)) mNpuPercent = npu;
            publish(detections);
            final Listener listener = mListener;
            if (listener != null && frame != null) {
                listener.onResult(detections, frame, mFps, detectMs, mNpuPercent);
            }
        }
        processPendingImage();
    }

    /**
     * Reads the accelerator utilization from the detector status ("ready frames=.. avg_ms=.. npu=7.4"), NaN if
     * unavailable. Detect thread, at most once per second.
     */
    private static float readNpuUtilization(IHailoDetector detector) {
        try {
            final String status = detector.getStatus();
            final int i = status.indexOf("npu=");
            if (i >= 0) {
                int end = status.indexOf(' ', i);
                if (end < 0) end = status.length();
                return Float.parseFloat(status.substring(i + 4, end));
            }
        } catch (RemoteException | NumberFormatException e) {
            Log.w(TAG, "cannot read detector status: " + e);
        }
        return Float.NaN;
    }

    /**
     * Logs the plane layout of the first frames of a stream and whether every row of the luma plane is
     * identical. Identical rows over the whole height cannot come from a real image; that points at a
     * stride problem in the camera HAL (every row read from the same memory).
     */
    private static final class LayoutLog {
        private final String mName;
        private int mWidth;
        private int mCount;

        LayoutLog(String name) {
            mName = name;
        }

        void log(Image image) {
            if (mWidth == image.getWidth() && mCount >= 3) return;
            if (mWidth != image.getWidth()) mCount = 0;
            mWidth = image.getWidth();
            mCount++;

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
            Log.i(TAG, String.format("%s frame %dx%d format=0x%x stride Y=%d U=%d/%d V=%d/%d,"
                    + " rows differing from row 0: %d of %d%s", mName,
                    w, h, image.getFormat(), stride, planes[1].getRowStride(), planes[1].getPixelStride(),
                    planes[2].getRowStride(), planes[2].getPixelStride(), differing, checked,
                    differing == 0 ? "  <-- ALL ROWS IDENTICAL" : ""));
        }
    }

    private void ensureFrameMemory(int bytes) throws ErrnoException {
        if (mFrameMemory != null && mFrameBytes == bytes) return;
        releaseFrameMemory();
        mFrameMemory = SharedMemory.create("hailo_frame", bytes);
        mFrameBuffer = mFrameMemory.mapReadWrite();
        mFrameBytes = bytes;
    }

    /** Unmaps the frame memory; a detect call still running keeps its own descriptor of it. */
    private void releaseFrameMemory() {
        if (mFrameMemory == null) return;
        SharedMemory.unmap(mFrameBuffer);
        mFrameMemory.close();
        mFrameMemory = null;
        mFrameBuffer = null;
        mFrameBytes = 0;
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
        // monotonic clock for the tracker's time windows; the wall clock may jump when it gets synchronized
        final SpeedSignTracker.Result signs = mSpeedSigns.onFrame(detections, SystemClock.elapsedRealtime());
        if (signs != null) sendSpeedLimit(signs, now);
        final SpeedSignTracker.Result held = mSpeedSigns.takeSuppressed();
        if (held != null) {
            Log.i(TAG, "speed limit not reported (far side or rest of the last place): " + held.candidates);
        }
    }

    private void sendSpeedLimit(SpeedSignTracker.Result signs, long now) {
        final SpeedSignTracker.Candidate c = signs.chosen;
        Log.i(TAG, "speed limit " + c + (signs.candidates.size() > 1 ? ", also " + signs.candidates.subList(
                1, signs.candidates.size()) : ""));
        final int n = signs.candidates.size();
        final int[] speeds = new int[n];
        final float[] scores = new float[n];
        final String[] labels = new String[n];
        final String[] mounts = new String[n];
        final float[] lateral = new float[n];
        final float[] height = new float[n];
        final float[] distance = new float[n];
        for (int i = 0; i < n; i++) {
            final SpeedSignTracker.Candidate s = signs.candidates.get(i);
            speeds[i] = s.speed;
            scores[i] = s.score;
            labels[i] = s.label;
            mounts[i] = s.mount;
            lateral[i] = s.lateralM;
            height[i] = s.heightM;
            distance[i] = s.distanceM;
        }
        Intent sli = new Intent(ACTION_SPEED_LIMIT);
        sli.putExtra("timestamp", now);
        sli.putExtra("speed", c.speed);
        sli.putExtra("score", c.score);
        sli.putExtra("label", c.label);
        sli.putExtra("mount", c.mount);
        sli.putExtra("lateral_m", c.lateralM);
        sli.putExtra("height_m", c.heightM);
        sli.putExtra("distance_m", c.distanceM);
        sli.putExtra("cand_speed", speeds);
        sli.putExtra("cand_score", scores);
        sli.putExtra("cand_label", labels);
        sli.putExtra("cand_mount", mounts);
        sli.putExtra("cand_lateral_m", lateral);
        sli.putExtra("cand_height_m", height);
        sli.putExtra("cand_distance_m", distance);
        sendBroadcast(sli);
    }

    /**
     * Camera geometry for the sign positions. Until the camera is calibrated the defaults assume a camera
     * looking straight ahead; test overrides: debug.hailovision.sli.vp_x / vp_y (vanishing point, 0..1),
     * sign_m (sign diameter), hfov_deg (horizontal field of view), overhead_m (min. height of gantry signs).
     */
    private static SpeedSignTracker.Geometry signGeometry(Size size) {
        final SpeedSignTracker.Geometry d =
                SpeedSignTracker.Geometry.defaults((float) size.getWidth() / size.getHeight());
        return new SpeedSignTracker.Geometry(d.aspect,
                floatProp("debug.hailovision.sli.vp_x", d.vpX),
                floatProp("debug.hailovision.sli.vp_y", d.vpY),
                floatProp("debug.hailovision.sli.sign_m", d.signM),
                floatProp("debug.hailovision.sli.hfov_deg", d.hfovDeg),
                floatProp("debug.hailovision.sli.overhead_m", d.overheadM));
    }

    private static float floatProp(String key, float def) {
        final String v = SystemProperties.get(key, "");
        if (v.isEmpty()) return def;
        try {
            return Float.parseFloat(v);
        } catch (NumberFormatException e) {
            Log.w(TAG, "ignoring " + key + "=" + v);
            return def;
        }
    }

    private void logStats() {
        final long now = System.currentTimeMillis();
        final long elapsed = now - mStatsStartMs;
        if (elapsed >= 1000) mFps = mStatsFrames * 1000.0f / elapsed;
        if (elapsed < STATS_INTERVAL_MS) return;
        final int n = Math.max(1, mStatsFrames);
        final String preview = mPreviewReader != null && !mPreviewFailed
                ? String.format(" preview %.1f fps", mStatsPreviewFrames * 1000.0 / elapsed) : "";
        Log.i(TAG, String.format("%.1f fps (camera %.1f fps%s), %d errors, avg ms: yuv->rgb %.1f detect %.1f bitmap %.1f,"
                + " last: [%s]", mStatsFrames * 1000.0 / elapsed, mStatsCameraFrames * 1000.0 / elapsed, preview,
                mStatsErrors, mStatsConvertMs / n, mStatsDetectMs / n, mStatsBitmapMs / n, mLastSummary));
        mStatsStartMs = now;
        mStatsFrames = 0;
        mStatsCameraFrames = 0;
        mStatsPreviewFrames = 0;
        mStatsErrors = 0;
        mStatsConvertMs = 0;
        mStatsDetectMs = 0;
        mStatsBitmapMs = 0;
    }
}
