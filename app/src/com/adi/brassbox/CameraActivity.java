package com.adi.brassbox;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Gravity;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The viewfinder. It takes several photos for every press, then Stacker combines them.
 * All camera callbacks run on one background thread ("camera"), processing on another,
 * and anything that touches the screen goes through runOnUiThread.
 */
public class CameraActivity extends Activity implements SensorEventListener {
    private static final int AUTO = 0, BURST = 1, HDR = 2, NIGHT = 3, SINGLE = 4, ZOOM = 5;
    private static final String[] MODE_NAMES = {"Auto", "Burst", "HDR", "Night", "Single", "Zoom"};

    private TextureView preview;
    private TextView hint;
    private Button shutter, style;
    private RadioGroup modes;
    private CheckBox keepSingle;

    private HandlerThread thread;
    private Handler camera;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CaptureRequest.Builder repeating;
    private ImageReader reader;
    private Surface previewSurface;
    private CameraCharacteristics info;
    private String cameraId;
    private Size previewSize, photoSize;

    // All of these are read and written on the camera thread only.
    private final List<Stacker.Frame> shots = new ArrayList<Stacker.Frame>();
    private int expected, mode, rotation, job;
    private float[] hdrSteps;
    private boolean hasAutoFocus;
    private Runnable afterFocus;

    private volatile boolean busy, resumed;
    private volatile long quietUntil;          // keeps a result message on screen for a while
    private boolean capturing;                 // camera thread only
    private boolean asked;
    private boolean useYuv, yuvFailed;         // camera thread only
    private Size[] jpegSizes;

    // Resting detection and the viewfinder's current exposure, used to plan manual shots.
    private static final float STILL = 0.06f;
    private long stillSince;
    private volatile long lastRestingAt = -100000;
    private volatile long meteredNs;
    private volatile int meteredIso;
    private boolean restingShot;             // camera thread only
    private String recipe = "";              // camera thread only
    private volatile int deviceDegrees, scene = BURST;
    private OrientationEventListener orientation;
    private SensorManager sensors;
    private final float[] gravity = new float[3];
    private volatile float motion = 1f;
    private long steadySince;
    private Uri lastPhoto;

    /* ------------------------------------------------ screen ------------------------------------------------ */

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF0B110E);
        getWindow().setNavigationBarColor(0xFF0B110E);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF17261F);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        hint = new TextView(this);
        hint.setTextColor(0xFFEEE5CF);
        hint.setTextSize(14);
        hint.setPadding(dp(12), dp(6), dp(8), dp(6));
        top.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button report = button("Camera info");
        report.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showReport(); }
        });
        top.addView(report);
        root.addView(top);

        FrameLayout finder = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                super.onMeasure(widthSpec, heightSpec);
                if (preview == null) return;
                // keep the camera's 3:4 shape inside whatever space is left
                int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
                float ratio = previewSize == null ? 0.75f : (float) previewSize.getHeight() / previewSize.getWidth();
                int pw = Math.min(w, Math.round(h * ratio)), ph = Math.round(pw / ratio);
                preview.measure(MeasureSpec.makeMeasureSpec(pw, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(ph, MeasureSpec.EXACTLY));
            }
        };
        preview = new TextureView(this);
        finder.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(finder, new LinearLayout.LayoutParams(-1, 0, 1));

        modes = new RadioGroup(this);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        modes.setGravity(Gravity.CENTER);
        modes.setPadding(dp(12), dp(6), dp(12), 0);
        for (int i = 0; i < MODE_NAMES.length; i++) {
            RadioButton b = new RadioButton(this);
            b.setId(100 + i);
            b.setText(MODE_NAMES[i]);
            b.setTextSize(13);
            b.setTextColor(new ColorStateList(
                    new int[][]{{android.R.attr.state_checked}, {}}, new int[]{0xFF0B110E, 0xFFEEE5CF}));
            StateListDrawable back = new StateListDrawable();
            back.addState(new int[]{android.R.attr.state_checked}, new ColorDrawable(0xFFCFA862));
            back.addState(new int[]{}, new ColorDrawable(0xFF203229));
            b.setBackground(back);
            b.setButtonDrawable((Drawable) null);
            b.setGravity(Gravity.CENTER);
            modes.addView(b, new RadioGroup.LayoutParams(0, dp(40), 1));
        }
        modes.check(100 + AUTO);
        root.addView(modes);

        keepSingle = new CheckBox(this);
        keepSingle.setText("Also save one plain frame to compare");
        keepSingle.setTextColor(0xFFA9B3A6);
        keepSingle.setChecked(true);
        LinearLayout.LayoutParams centred = new LinearLayout.LayoutParams(-2, -2);
        centred.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(keepSingle, centred);

        shutter = button("Take photo");
        shutter.setTextSize(20);
        shutter.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { press(); }
        });
        LinearLayout.LayoutParams wide = new LinearLayout.LayoutParams(-1, dp(64));
        wide.setMargins(dp(12), dp(4), dp(12), 0);
        root.addView(shutter, wide);

        style = button("Antique looks");
        style.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(CameraActivity.this, MainActivity.class);
                if (lastPhoto != null) i.setData(lastPhoto);
                startActivity(i);
            }
        });
        LinearLayout.LayoutParams low = new LinearLayout.LayoutParams(-1, -2);
        low.setMargins(dp(12), 0, dp(12), dp(8));
        root.addView(style, low);
        setContentView(root);

        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        orientation = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int degrees) {
                if (degrees != ORIENTATION_UNKNOWN) deviceDegrees = ((degrees + 45) / 90 * 90) % 360;
            }
        };
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture s) { }
        });
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private Button button(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        return b;
    }

    private void say(final String text) {
        runOnUiThread(new Runnable() {
            public void run() { hint.setText(text); }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        thread = new HandlerThread("camera");
        thread.start();
        camera = new Handler(thread.getLooper());
        orientation.enable();
        Sensor accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accelerometer != null) sensors.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!asked) {
                asked = true;
                hint.setText("Brassbox needs the camera.");
                requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
            }
        } else if (preview.isAvailable()) {
            openCamera();
        }
        hint.postDelayed(coach, 800);
    }

    @Override
    protected void onPause() {
        resumed = false;
        hint.removeCallbacks(coach);
        sensors.unregisterListener(this);
        orientation.disable();
        camera.post(new Runnable() {
            public void run() {
                job++;                    // makes any half-finished capture give up
                if (session != null) session.close();
                if (device != null) device.close();
                if (reader != null) reader.close();
                session = null;
                device = null;
                reader = null;
                shots.clear();
                expected = 0;
                afterFocus = null;
                if (capturing) {          // processing that already started carries on
                    capturing = false;
                    idle(null);
                }
            }
        });
        thread.quitSafely();
        try { thread.join(); } catch (InterruptedException ignored) { }
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (resumed && preview.isAvailable() && device == null) openCamera();
        } else {
            hint.setText("Camera permission is off. Turn it on in Settings, Apps, Brassbox.");
        }
    }

    /* ------------------------------------------------ helpers that watch the scene ------------------------------------------------ */

    @Override
    public void onSensorChanged(SensorEvent e) {
        float moved = 0;
        for (int i = 0; i < 3; i++) {
            gravity[i] = 0.9f * gravity[i] + 0.1f * e.values[i];   // slow part = gravity
            float fast = e.values[i] - gravity[i];                 // fast part = your hand
            moved += fast * fast;
        }
        motion = 0.8f * motion + 0.2f * (float) Math.sqrt(moved);

        long now = SystemClock.elapsedRealtime();   // still for over a second = resting on something
        if (motion >= STILL) stillSince = 0;
        else if (stillSince == 0) stillSince = now;
        else if (now - stillSince > 1200) lastRestingAt = now;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    /** Looks at the viewfinder once a second to suggest (and, in Auto, pick) a mode. */
    private final Runnable coach = new Runnable() {
        public void run() {
            if (!resumed) return;
            if (!busy && preview.isAvailable() && session != null && SystemClock.elapsedRealtime() > quietUntil) {
                Bitmap small = preview.getBitmap(48, 64);
                if (small != null) {
                    int[] px = new int[48 * 64];
                    small.getPixels(px, 0, 48, 0, 0, 48, 64);
                    small.recycle();
                    long sum = 0;
                    int dark = 0, bright = 0;
                    for (int p : px) {
                        int l = (((p >> 16) & 255) + ((p >> 8) & 255) * 2 + (p & 255)) / 4;
                        sum += l;
                        if (l < 30) dark++;
                        if (l > 235) bright++;
                    }
                    String text;
                    if (sum / px.length < 60) {
                        scene = NIGHT;
                        text = "Low light. Rest the phone on something.";
                    } else if (dark > px.length / 12 && bright > px.length / 12) {
                        scene = HDR;
                        text = "Strong contrast. HDR will help.";
                    } else {
                        scene = BURST;
                        text = "Light looks good.";
                    }
                    if (SystemClock.elapsedRealtime() - lastRestingAt < 1000) text += " Resting: long shutter.";
                    else if (motion > 0.6f) text += " Hold steadier.";
                    hint.setText(text);
                }
            }
            hint.postDelayed(this, 1000);
        }
    };

    /* ------------------------------------------------ opening the camera ------------------------------------------------ */

    private void openCamera() {
        if (!resumed || device != null
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : manager.getCameraIdList()) {
                Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id;
                    break;
                }
            }
            info = manager.getCameraCharacteristics(cameraId);
            StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
            Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            Size bestJpeg = pick(jpegSizes, Integer.MAX_VALUE);
            Size bestYuv = yuvSizes == null || yuvSizes.length == 0 ? null : pick(yuvSizes, Integer.MAX_VALUE);
            // uncompressed frames only if the camera offers them at (nearly) full size
            useYuv = !yuvFailed && bestYuv != null
                    && (long) bestYuv.getWidth() * bestYuv.getHeight() * 2 >= (long) bestJpeg.getWidth() * bestJpeg.getHeight();
            photoSize = useYuv ? bestYuv : bestJpeg;
            previewSize = pick(map.getOutputSizes(SurfaceTexture.class), 1280);
            int[] af = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            hasAutoFocus = false;
            if (af != null) for (int m : af) if (m == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) hasAutoFocus = true;
            ((View) preview.getParent()).requestLayout();

            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice opened) {
                    if (!resumed) { opened.close(); return; }
                    device = opened;
                    startPreview();
                }
                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    device = null;
                }
                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    device = null;
                    say("The camera reported an error (" + error + "). Close the app and open it again.");
                }
            }, camera);
        } catch (Exception e) {
            say("Could not open the camera: " + e.getMessage());
        }
    }

    /** Largest 4:3 size no wider than maxWidth; any shape if the camera has no 4:3. */
    private static Size pick(Size[] sizes, int maxWidth) {
        Size best = null, any = sizes[0];
        for (Size s : sizes) {
            if (s.getWidth() > maxWidth) continue;
            long area = (long) s.getWidth() * s.getHeight();
            if (area > (long) any.getWidth() * any.getHeight() || any.getWidth() > maxWidth) any = s;
            if (Math.abs(s.getWidth() * 3 - s.getHeight() * 4) > s.getWidth() / 20) continue;
            if (best == null || area > (long) best.getWidth() * best.getHeight()) best = s;
        }
        return best != null ? best : any;
    }

    private void startPreview() {
        try {
            SurfaceTexture texture = preview.getSurfaceTexture();
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            previewSurface = new Surface(texture);
            reader = ImageReader.newInstance(photoSize.getWidth(), photoSize.getHeight(),
                    useYuv ? ImageFormat.YUV_420_888 : ImageFormat.JPEG, useYuv ? 5 : 12);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) { received(r); }
            }, camera);

            device.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (device == null) return;
                            session = s;
                            try {
                                repeating = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                repeating.addTarget(previewSurface);
                                if (hasAutoFocus) repeating.set(CaptureRequest.CONTROL_AF_MODE,
                                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                repeat();
                            } catch (CameraAccessException e) {
                                say("Could not start the viewfinder.");
                            }
                        }
                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            if (useYuv && device != null) {      // this camera will not do preview + full-size YUV: use JPEG frames
                                useYuv = false;
                                yuvFailed = true;
                                photoSize = pick(jpegSizes, Integer.MAX_VALUE);
                                if (reader != null) reader.close();
                                reader = null;
                                say("Uncompressed frames refused; using JPEG frames.");
                                startPreview();
                            } else {
                                say("This camera refused the preview setup.");
                            }
                        }
                    }, camera);
        } catch (Exception e) {
            say("Could not start the viewfinder: " + e.getMessage());
        }
    }

    private final CameraCaptureSession.CaptureCallback watch = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
            Long time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            if (time != null && iso != null) {
                meteredNs = time;
                meteredIso = iso;
            }
            Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
            if (afterFocus != null && state != null
                    && (state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                    || state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) {
                Runnable next = afterFocus;
                afterFocus = null;
                next.run();
            }
        }
    };

    private void repeat() throws CameraAccessException {
        session.setRepeatingRequest(repeating.build(), watch, camera);
    }

    /* ------------------------------------------------ taking the photo ------------------------------------------------ */

    private void press() {
        if (busy || session == null) return;
        busy = true;
        shutter.setEnabled(false);
        style.setEnabled(false);
        int chosen = modes.getCheckedRadioButtonId() - 100;
        final int m = chosen == AUTO ? scene : chosen;
        final boolean wasResting = SystemClock.elapsedRealtime() - lastRestingAt < 1000;
        camera.post(new Runnable() {
            public void run() {
                if (session == null) { idle("Camera not ready."); return; }
                mode = m;
                capturing = true;
                restingShot = wasResting;
                recipe = "";
                expected = 0;
                shots.clear();
                say("Hold still…");
                steadySince = 0;
                waitForSteady(++job, SystemClock.elapsedRealtime() + 2500);
            }
        });
    }

    /** Fires once the hand has been calm for a quarter of a second, or after the deadline. */
    private void waitForSteady(final int myJob, final long deadline) {
        if (myJob != job) return;
        long now = SystemClock.elapsedRealtime();
        if (motion < (restingShot ? STILL : 0.35f)) {
            if (steadySince == 0) steadySince = now;
        } else {
            steadySince = 0;
        }
        if ((steadySince != 0 && now - steadySince > 250) || now > deadline) {
            focus(myJob);
            return;
        }
        camera.postDelayed(new Runnable() {
            public void run() { waitForSteady(myJob, deadline); }
        }, 40);
    }

    private void focus(final int myJob) {
        final Runnable next = new Runnable() {
            private boolean done;
            public void run() {
                if (done || myJob != job) return;
                done = true;
                afterFocus = null;
                capture(myJob);
            }
        };
        if (!hasAutoFocus) { next.run(); return; }
        try {
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(repeating.build(), watch, camera);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            repeat();
            afterFocus = next;
            camera.postDelayed(next, 1500);     // do not wait for ever
        } catch (Exception e) {
            fail("Focusing failed.");
        }
    }

    private CaptureRequest.Builder still() throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        b.addTarget(reader.getSurface());
        if (hasAutoFocus) b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        if (!useYuv) {
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
            b.set(CaptureRequest.JPEG_ORIENTATION, 0);   // we rotate once, after merging
        }
        int[] reduction = info.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
        if (mode == SINGLE) {
            if (supports(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, NR_HIGH_QUALITY))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, NR_HIGH_QUALITY);
        } else if (useYuv) {
            // frames will be merged: switch the phone's own smoothing and sharpening down, and do it better ourselves
            if (supports(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, NR_MINIMAL))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, NR_MINIMAL);
            else if (supports(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, NR_OFF))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, NR_OFF);
            if (supports(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_OFF))
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
        } else if (supports(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CameraMetadata.NOISE_REDUCTION_MODE_FAST)) {
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST);
        }
        return b;
    }

    private volatile boolean lowMemory;

    private static final int NR_OFF = 0, NR_HIGH_QUALITY = 2, NR_MINIMAL = 3;

    /** How many frames fit in memory (uncompressed frames are about 20 MB each). */
    private int limitFrames(int n) {
        if (!useYuv || n <= 3 || photoSize == null) return n;
        long frame = (long) photoSize.getWidth() * photoSize.getHeight() * 3 / 2;
        // Bitmaps live outside this limit on Android 8+, so what must stay free is only the merge's
        // working space (about 40 MB) and some slack for the garbage collector.
        long room = Runtime.getRuntime().maxMemory() - 80L * 1024 * 1024;
        return (int) Math.max(3, Math.min(n, room / frame));
    }

    private boolean supports(CameraCharacteristics.Key<int[]> key, int wanted) {
        int[] all = info.get(key);
        if (all != null) for (int v : all) if (v == wanted) return true;
        return false;
    }

    /** Shutter and ISO for each frame, or null if auto exposure should do it. */
    private Exposure.Shot[] plan() {
        if (mode == SINGLE || !supports(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) return null;
        Range<Long> time = info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> iso = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        if (time == null || iso == null) return null;
        Exposure.Shot[] p = new Exposure(time.getLower(), time.getUpper(), iso.getLower(), iso.getUpper())
                .plan(mode == ZOOM ? BURST : mode, restingShot, meteredNs, meteredIso);
        if (p == null) return null;
        int n = limitFrames(mode == ZOOM ? 8 : p.length);
        Exposure.Shot[] q = new Exposure.Shot[n];
        for (int i = 0; i < n; i++) q[i] = p[i % p.length];
        return q;
    }

    private static String shutterText(long ns) {
        return ns >= 250000000L ? String.format("%.1f s", ns / 1e9) : "1/" + Math.round(1e9 / ns) + " s";
    }

    /** Manual exposure: every request carries its own settings, so one quick burst does it. */
    private void manualBurst(final int myJob, final Exposure.Shot[] shotPlan) throws CameraAccessException {
        expected = shotPlan.length;
        Exposure.Shot middle = shotPlan[mode == HDR ? 1 : 0];
        recipe = (restingShot ? ", resting, " : ", handheld, ") + shutterText(middle.ns) + " at ISO " + middle.iso;
        repeating.set(CaptureRequest.CONTROL_AWB_LOCK, true);
        repeat();
        camera.postDelayed(new Runnable() {
            public void run() {
                if (myJob != job) return;
                try {
                    List<CaptureRequest> burst = new ArrayList<CaptureRequest>();
                    for (Exposure.Shot shot : shotPlan) {
                        CaptureRequest.Builder b = still();
                        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.ns);
                        b.set(CaptureRequest.SENSOR_SENSITIVITY, shot.iso);
                        b.set(CaptureRequest.SENSOR_FRAME_DURATION, shot.ns);
                        b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
                        burst.add(b.build());
                    }
                    say("Capturing " + expected + " frames. Keep still…");
                    session.captureBurst(burst, null, camera);
                } catch (Exception e) {
                    fail("Capture failed.");
                }
            }
        }, 250);
    }

    private void capture(final int myJob) {
        Integer sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        rotation = ((sensor == null ? 90 : sensor) + deviceDegrees) % 360;
        try {
            if (mode == ZOOM && !useYuv) {
                mode = BURST;
                say("Zoom needs uncompressed frames, which this camera did not give. Using Burst.");
            }
            Range<Integer> ev = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            restingShot = restingShot && motion < 0.1f;
            Exposure.Shot[] shotPlan = plan();
            if (shotPlan == null && mode == HDR && (ev == null || ev.getLower() >= 0 || ev.getUpper() <= 0)) {
                mode = BURST;
                say("This camera cannot change exposure, so using Burst.");
            }
            if (shotPlan != null) {
                manualBurst(myJob, shotPlan);
            } else if (mode == HDR) {
                Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                int two = Math.round(2f / step.floatValue());     // two stops, in camera steps
                hdrSteps = new float[]{Math.max(ev.getLower(), -two), 0, Math.min(ev.getUpper(), two)};
                expected = 3;
                bracket(myJob, 0);
            } else {
                expected = limitFrames(mode == SINGLE ? 1 : 8);
                if (mode == NIGHT) longestExposure();
                repeating.set(CaptureRequest.CONTROL_AE_LOCK, true);    // same brightness in every frame
                repeating.set(CaptureRequest.CONTROL_AWB_LOCK, true);   // and same colour
                repeat();
                camera.postDelayed(new Runnable() {
                    public void run() {
                        if (myJob != job) return;
                        try {
                            CaptureRequest.Builder b = still();
                            b.set(CaptureRequest.CONTROL_AE_LOCK, true);
                            b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
                            Range<Integer> fps = repeating.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE);
                            if (fps != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
                            List<CaptureRequest> burst = new ArrayList<CaptureRequest>();
                            for (int i = 0; i < expected; i++) burst.add(b.build());
                            say("Capturing " + expected + " frames…");
                            session.captureBurst(burst, null, camera);
                        } catch (Exception e) {
                            fail("Capture failed.");
                        }
                    }
                }, mode == NIGHT ? 900 : 250);
            }
            camera.postDelayed(new Runnable() {
                public void run() {
                    if (myJob == job && expected > 0) fail("The camera did not return all the frames. Try Single.");
                }
            }, 45000);
        } catch (Exception e) {
            fail("Capture failed: " + e.getMessage());
        }
    }

    /** HDR: change exposure, let the camera settle, take one frame, repeat. */
    private void bracket(final int myJob, final int index) {
        if (myJob != job || index >= hdrSteps.length) return;
        try {
            repeating.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (int) hdrSteps[index]);
            repeat();
            say("HDR " + (index + 1) + " of 3. Keep still…");
            camera.postDelayed(new Runnable() {
                public void run() {
                    if (myJob != job) return;
                    try {
                        CaptureRequest.Builder b = still();
                        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (int) hdrSteps[index]);
                        session.capture(b.build(), null, camera);
                        camera.postDelayed(new Runnable() {
                            public void run() { bracket(myJob, index + 1); }
                        }, 300);
                    } catch (Exception e) {
                        fail("HDR capture failed.");
                    }
                }
            }, 700);
        } catch (Exception e) {
            fail("HDR capture failed.");
        }
    }

    /** At night, let the camera drop its frame rate so each frame collects more light. */
    private void longestExposure() {
        Range<Integer>[] ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) return;
        Range<Integer> slowest = null;
        for (Range<Integer> r : ranges) if (slowest == null || r.getLower() < slowest.getLower()) slowest = r;
        if (slowest != null) repeating.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowest);
    }

    private void received(ImageReader r) {
        Image image = r.acquireNextImage();
        if (image == null) return;
        Stacker.Frame frame = null;
        String problem = null;
        try {
            if (expected != 0) {
                if (useYuv) {
                    frame = YuvFrame.copy(image);
                } else {
                    ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                    byte[] jpeg = new byte[buffer.remaining()];
                    buffer.get(jpeg);
                    frame = new JpegFrame(jpeg);
                }
            }
        } catch (OutOfMemoryError e) {
            // keep what has been collected if that is enough to merge
            if (shots.size() >= 3) { lowMemory = true; expected = shots.size(); }
            else problem = "Not enough memory for that many frames. Close other apps, or try Burst.";
        } catch (Exception e) {
            problem = "Could not read a frame: " + e.getMessage();
        } finally {
            image.close();
        }
        if (problem != null) { fail(problem); return; }
        if (frame != null) shots.add(frame);
        else if (!lowMemory) return;
        if (shots.size() < expected) return;
        lowMemory = false;

        final List<Stacker.Frame> frames = new ArrayList<Stacker.Frame>(shots);
        final int m = mode, turn = rotation;
        final String how = recipe;
        shots.clear();
        expected = 0;
        capturing = false;
        unlock();
        final boolean alsoSingle = keepSingle.isChecked() && m != SINGLE;
        new Thread(new Runnable() {
            public void run() { process(frames, m, turn, alsoSingle, how); }
        }, "develop").start();
    }

    /** Put focus and exposure back to automatic. */
    private void unlock() {
        if (session == null) return;
        try {
            repeating.set(CaptureRequest.CONTROL_AE_LOCK, false);
            repeating.set(CaptureRequest.CONTROL_AWB_LOCK, false);
            repeating.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
            repeating.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            .get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
            if (hasAutoFocus) {
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(repeating.build(), null, camera);
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            }
            repeat();
        } catch (Exception ignored) {
            // the camera is closing; it will be reopened fresh next time
        }
    }

    private void fail(String message) {
        job++;
        expected = 0;
        capturing = false;
        shots.clear();
        afterFocus = null;
        unlock();
        idle(message);
    }

    private void idle(final String message) {
        busy = false;
        if (message != null) quietUntil = SystemClock.elapsedRealtime() + 8000;
        runOnUiThread(new Runnable() {
            public void run() {
                shutter.setEnabled(true);
                style.setEnabled(true);
                if (message != null) hint.setText(message);
            }
        });
    }

    /* ------------------------------------------------ processing and saving ------------------------------------------------ */

    /** Lets Stacker read any part of a JPEG without unpacking the whole thing. */
    private static final class JpegFrame implements Stacker.Frame {
        private final byte[] data;
        private final BitmapRegionDecoder decoder;

        JpegFrame(byte[] data) throws Exception {
            this.data = data;
            this.decoder = BitmapRegionDecoder.newInstance(data, 0, data.length, false);
        }
        public int width() { return decoder.getWidth(); }
        public int height() { return decoder.getHeight(); }

        public int[] read(int left, int top, int w, int h) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap part = decoder.decodeRegion(new Rect(left, top, left + w, top + h), o);
            int[] px = new int[w * h];
            part.getPixels(px, 0, w, 0, 0, w, h);
            part.recycle();
            return px;
        }

        public int[] thumb() {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = Stacker.THUMB;
            Bitmap small = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int w = width() / Stacker.THUMB, h = height() / Stacker.THUMB;
            int[] px = new int[w * h];
            if (small.getWidth() < w || small.getHeight() < h) small = Bitmap.createScaledBitmap(small, w, h, true);
            small.getPixels(px, 0, w, 0, 0, w, h);
            small.recycle();
            return px;
        }
    }

    /** Lets Finish read and write a Bitmap in strips. */
    private static Finish.Picture over(final Bitmap b) {
        return new Finish.Picture() {
            public int width() { return b.getWidth(); }
            public int height() { return b.getHeight(); }
            public int[] read(int left, int top, int w, int h) {
                int[] px = new int[w * h];
                b.getPixels(px, 0, w, left, top, w, h);
                return px;
            }
            public void write(int top, int rows, int[] px) { b.setPixels(px, 0, b.getWidth(), 0, top, b.getWidth(), rows); }
        };
    }

    /** Copy a rectangle of a frame into a Bitmap. */
    private static Bitmap bitmapOf(Stacker.Frame f, int x, int y, int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        for (int t = 0; t < h; t += 256) {
            int rows = Math.min(256, h - t);
            b.setPixels(f.read(x, y + t, w, rows), 0, w, 0, t, w, rows);
        }
        return b;
    }

    private void process(List<Stacker.Frame> list, int m, int turn, boolean alsoSingle, String how) {
        try {
            long start = SystemClock.elapsedRealtime();
            String stamp = String.valueOf(System.currentTimeMillis());
            say("Processing. This can take a few minutes on this phone.");
            Stacker.Frame[] frames = list.toArray(new Stacker.Frame[0]);
            list.clear();
            final int count = frames.length;
            final boolean uncompressed = frames[0] instanceof YuvFrame;
            final int w = frames[0].width() & ~1, h = frames[0].height() & ~1;
            // for HDR the fair single frame is the normal exposure, otherwise the sharpest one
            final int ref = m == HDR ? 1 : m == SINGLE ? 0 : Stacker.sharpest(frames);
            // the part of the picture to produce: all of it, or the middle quarter for 2x zoom
            final int scale = m == ZOOM ? 2 : 1;
            final int cw = m == ZOOM ? (w / 2) & ~1 : w, ch = m == ZOOM ? (h / 2) & ~1 : h;
            final int x0 = ((w - cw) / 2) & ~1, y0 = ((h - ch) / 2) & ~1;

            if (alsoSingle || m == SINGLE) {
                Bitmap one = bitmapOf(frames[ref], x0, y0, cw, ch);
                if (m == ZOOM) {                                    // what ordinary digital zoom would give
                    Bitmap big = Bitmap.createScaledBitmap(one, cw * 2, ch * 2, true);
                    if (big != one) one.recycle();
                    one = big;
                }
                if (m == SINGLE) {
                    say("Removing noise…");
                    float n1 = Denoise.apply(over(one));
                    say("Sharpening…");
                    Deblur.apply(over(one), n1);
                    say("Enhancing…");
                    Finish.apply(over(one));        // a single shot is only worth keeping if it is improved
                }
                Uri saved = save(one, turn, stamp + (m == SINGLE ? "-enhanced.jpg" : m == ZOOM ? "-digital-zoom.jpg" : "-plain.jpg"));
                if (m == SINGLE) {
                    lastPhoto = saved;
                    idle("Saved to Pictures/Brassbox.");
                    return;
                }
            }

            final int outW = cw * scale, outH = ch * scale;
            final Bitmap result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            Stacker.Output out = new Stacker.Output() {
                public void write(int top, int rows, int[] px) {
                    result.setPixels(px, 0, outW, 0, top, outW, rows);
                    say("Processing " + (100 * (top + rows) / outH) + "%");
                }
            };
            String summary;
            if (m == HDR) {
                Stacker.fuse(frames, out);
                summary = "HDR from 3 exposures";
            } else {
                // Night: brighten only as much as the darkness calls for.
                double gamma = 1.0;
                if (m == NIGHT) {
                    long sum = 0;
                    int[] t = frames[0].thumb();
                    for (int p : t) sum += (p >> 8) & 255;
                    double average = Math.max(8, sum / (double) t.length) / 255.0;
                    if (average < 0.35) gamma = Math.max(0.65, Math.log(0.35) / Math.log(average));
                }
                if (uncompressed) {
                    // kernel width: wider for zoom and for noisy (high ISO) scenes, narrower in good light
                    SuperRes.sigma = m == ZOOM ? 0.6f : meteredIso > 200 ? 0.4f : 0.35f;
                    int used;
                    try {
                        used = SuperRes.merge(frames, ref, x0, y0, cw, ch, scale, out, gamma);
                    } catch (OutOfMemoryError e) {
                        // not enough room for this many frames: merge with the sharpest half instead
                        int keep = Math.max(3, (frames.length + 1) / 2);
                        Stacker.Frame[] fewer = new Stacker.Frame[keep];
                        fewer[0] = frames[ref];
                        for (int i = 0, j = 1; i < frames.length && j < keep; i++) if (i != ref) fewer[j++] = frames[i];
                        frames = fewer;
                        System.gc();
                        say("Low on memory, using " + keep + " frames…");
                        used = SuperRes.merge(frames, 0, x0, y0, cw, ch, scale, out, gamma);
                    }
                    summary = (m == ZOOM ? "2x zoom from " : "Sub-pixel merge of ") + used + " of " + count + " frames";
                } else {
                    int used = Stacker.merge(frames, out, gamma);
                    summary = "Merged " + used + " of " + count + " frames";
                }
            }
            frames = null;                                          // free the frames before enhancing and saving
            say("Removing noise…");
            float noise = Denoise.apply(over(result));
            summary += noise >= 1.2f ? ", noise level " + Math.round(noise * 10) / 10f + " removed" : ", little noise to remove";
            say("Sharpening…");
            float blur = Deblur.apply(over(result), noise);
            summary += blur >= Deblur.MIN_BLUR ? ", blur " + Math.round(blur * 100) / 100f + " px undone" : ", already sharp";
            say("Enhancing…");
            Finish.apply(over(result));
            lastPhoto = save(result, turn, stamp + (m == HDR ? "-hdr.jpg" : m == ZOOM ? "-zoom.jpg" : "-merged.jpg"));
            idle(summary + how + ". Took " + (SystemClock.elapsedRealtime() - start) / 1000 + " s, saved to Pictures/Brassbox.");
        } catch (OutOfMemoryError e) {
            idle("Not enough memory. Close other apps and try again, or use Single.");
        } catch (Exception e) {
            idle("Processing failed: " + e.getMessage());
        }
    }

    private Uri save(Bitmap picture, int turn, String name) throws Exception {
        if (turn != 0) {
            Matrix matrix = new Matrix();
            matrix.postRotate(turn);
            Bitmap turned = Bitmap.createBitmap(picture, 0, 0, picture.getWidth(), picture.getHeight(), matrix, true);
            picture.recycle();
            picture = turned;
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "brassbox-" + name);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put("relative_path", "Pictures/Brassbox");
        Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (!picture.compress(Bitmap.CompressFormat.JPEG, 95, out)) throw new Exception("could not write the file");
        }
        picture.recycle();
        return uri;
    }

    /* ------------------------------------------------ camera report ------------------------------------------------ */

    private void showReport() {
        if (info == null) return;
        final StringBuilder s = new StringBuilder();
        s.append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(", Android ").append(Build.VERSION.RELEASE).append('\n');
        Integer level = info.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        String[] levels = {"LIMITED", "FULL", "LEGACY", "LEVEL_3", "EXTERNAL"};
        s.append("Camera2 level: ").append(level != null && level >= 0 && level < levels.length ? levels[level] : "unknown").append('\n');
        s.append("Photo size used: ").append(photoSize).append('\n');
        Range<Integer> ev = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        s.append("Exposure compensation: ").append(ev).append(" steps of ").append(step).append('\n');
        boolean manual = false, raw = false, burst = false;
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) for (int c : caps) {
            if (c == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) manual = true;
            if (c == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) raw = true;
            if (c == 6) burst = true;   // BURST_CAPTURE
        }
        s.append("Manual shutter and ISO: ").append(manual ? "yes" : "no").append('\n');
        s.append("RAW photos: ").append(raw ? "yes" : "no").append('\n');
        s.append("Fast burst: ").append(burst ? "yes" : "no").append('\n');
        s.append("ISO range: ").append(info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)).append('\n');
        s.append("Exposure time (ns): ").append(info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)).append('\n');
        s.append("Frames: ").append(useYuv ? "uncompressed YUV (phone smoothing turned down)" : "JPEG").append('\n');
        s.append("Memory limit for the app: ").append(Runtime.getRuntime().maxMemory() / 1048576).append(" MB\n");
        s.append("Autofocus: ").append(hasAutoFocus ? "yes" : "no").append('\n');
        s.append("Shake reading: ").append(String.format("%.3f", motion)).append(" (resting is under ").append(STILL).append(")\n");
        s.append("Resting just now: ").append(SystemClock.elapsedRealtime() - lastRestingAt < 1000 ? "yes" : "no").append('\n');
        if (meteredNs > 0) s.append("Viewfinder exposure: ").append(shutterText(meteredNs)).append(" at ISO ").append(meteredIso).append('\n');
        s.append("Gyroscope: ").append(sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null ? "yes" : "no").append('\n');

        new AlertDialog.Builder(this)
                .setTitle("What this camera allows")
                .setMessage(s.toString())
                .setPositiveButton("Copy", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        clipboard.setPrimaryClip(ClipData.newPlainText("camera report", s.toString()));
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }
}
