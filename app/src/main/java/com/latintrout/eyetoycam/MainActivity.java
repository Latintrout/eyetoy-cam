package com.latintrout.eyetoycam;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.hardware.usb.UsbDevice;
import android.view.KeyEvent;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.Size;
import android.view.ScaleGestureDetector;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String TAG = "EyeToyCam";
    private static final String ACTION_PERMISSION = "com.latintrout.eyetoycam.USB_PERMISSION";
    private static final int SONY_VID = 0x054c;
    // new choices go on the end so a saved "tl_idx" keeps meaning the same interval
    private static final int[] TL_SECONDS = {1, 2, 5, 10, 30, 60, 120, 300, 600};
    private static final String[] TL_NAMES = {"1 s", "2 s", "5 s", "10 s", "30 s", "1 min", "2 min", "5 min", "10 min"};
    private static final String[] TL_STOP_NAMES = {"Never", "30 min", "1 h", "2 h", "4 h", "8 h"};
    private static final int[] TL_STOP_MIN = {0, 30, 60, 120, 240, 480};
    /** Time-lapse "dim the screen": how long after the last touch the screen goes dark. */
    private static final long DIM_AFTER_MS = 15_000;
    private static final int TL_OUT_FPS = 30;
    private static final int[] TIMER_S = {0, 3, 5, 10};
    private static final String[] SPLIT_NAMES = {"Off", "5 min", "10 min", "30 min"};
    private static final int[] SPLIT_MIN = {0, 5, 10, 30};
    private static final long MIN_FREE_BYTES = 300L * 1024 * 1024;
    private static final int PAGE_CAMERA = 0, PAGE_SETTINGS = 1, PAGE_LOG = 2;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    // ---- camera state ----
    private UsbManager usb;
    /** Running cameras by stream slot (guarded by itself). The main one records, takes photos and sees waves. */
    private final Cam[] cams = new Cam[IsoStream.MAX_SLOTS];
    private volatile Cam main;
    /** USB device names being opened or waiting for permission, so a camera is never opened twice. */
    private final java.util.Set<String> pending = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final java.util.ArrayDeque<UsbDevice> permQueue = new java.util.ArrayDeque<>();
    private boolean permAsking;
    private volatile boolean streaming;
    private volatile int startedFps;
    private volatile String sensorName = "";
    private volatile String cameraKey = "default";
    private volatile String cameraSerial = "";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** Automatic restarts in a row per camera (USB name); cleared when a picture arrives. */
    private final java.util.Map<String, Integer> restarts = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_RESTARTS = 3;
    private static final long STALL_MS = 5000;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logText = new StringBuilder();

    // ---- settings / state ----
    private Prefs prefs;
    private final Look look = new Look();
    private volatile String mode = Prefs.MODE_VIDEO;
    /** The main camera's video. While it runs, a recording is in progress. */
    private volatile Recorder recorder;
    /** With several cameras: each other camera's own video, by slot (null when it isn't recording). */
    private final Recorder[] sideRecs = new Recorder[IsoStream.MAX_SLOTS];
    /** Optional video with every camera in one picture, and the cameras in it (main first). */
    private volatile Recorder comboRec;
    private volatile Cam[] comboCams = new Cam[0];
    private volatile boolean comboPip;
    /** True while other cameras feed a video, so they are decoded at full size. */
    private volatile boolean recordingSides;
    /** The microphone shared by every file of a recording (null when recording without sound). */
    private volatile MicSource mic;
    private final WaveDetector wave = new WaveDetector();
    private final int[] zoneBuf = new int[WaveDetector.GX * WaveDetector.GY];
    private float lastRingCharge;
    private volatile int framesShown, framesBad;
    private volatile long lastTlMs;
    private volatile boolean tlAutoStopping;
    private boolean screenDimmed;
    /** Set when a stalled main camera is restarted mid-recording, so the recording carries on. */
    private volatile boolean resumeAfterRestart, resumeWithSound;
    private volatile boolean countingDown;
    private volatile boolean ledBlinking;
    private Thread ledThread;
    private boolean recDotOn = true;
    private PowerManager.OnThermalStatusChangedListener thermalListener;

    // ---- views ----
    private Backdrop background;
    private LinearLayout content;
    private final View[] pages = new View[3];
    private final TextView[] tabs = new TextView[3];
    private final IconView[] tabIcons = new IconView[3];
    private final LinearLayout[] tabBoxes = new LinearLayout[3];
    private int currentPage = -1;
    private AspectLayout previewFrame;
    private CamGrid grid;
    private FrameLayout screen;
    private View spacerTop, spacerMid;
    // dragging / resizing a free camera window
    private int dragCam = -1;
    private boolean dragResize, dragMoved;
    private float dragX, dragY;
    private ScaleGestureDetector winPinch;
    private LinearLayout noCamera;
    private LinearLayout recBox;
    private View recDot;
    private TextView recSub, countdownView, hudMode, hudClock, hudStore;
    private String hudLive = "";
    private String lastStatus = "Not connected";
    private FocusBrackets brackets;
    private View flashView;
    private WaveRing waveRing;
    private ShutterView shutter;
    private final TextView[] modeTabs = new TextView[3];
    private LinearLayout mirrorBtn, flipBtn;
    private ImageView thumb;
    private Bitmap lastThumb;
    private TextView timerChip, zoomLabel, fxChip;
    private LevelMeter micMeter;
    private SeekBar zoomBar;
    private ScaleGestureDetector pinch;
    private volatile Uri lastUri;
    private volatile boolean lastIsVideo;
    private volatile boolean rotating;
    private volatile boolean pendingSound;
    private volatile int recPart = 1;
    private SaveOverlay saveOverlay;
    private TextView logView, statusView;
    private ScrollView logScroll;
    private LinearLayout settingsList;
    private TextView wifiBadge;

    // ---- Wi-Fi webcam ----
    private WifiServer wifi;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usb = getSystemService(UsbManager.class);
        prefs = new Prefs(this);
        mode = prefs.s("mode", Prefs.MODE_VIDEO);
        look.mirror = prefs.b("mirror", false);
        look.flip = prefs.b("flip", false);
        look.setBrightness(prefs.i("brightness", 0));
        look.setContrast(prefs.i("contrast", 0));
        look.effect = Math.max(0, Math.min(Effects.NAMES.length - 1, prefs.i("effect", Effects.OFF)));
        look.zoom = Math.max(1f, Math.min(4f, prefs.i("zoom_pct", 100) / 100f));
        String lu = prefs.s("last_uri", "");
        if (!lu.isEmpty()) {
            lastUri = Uri.parse(lu);
            lastIsVideo = prefs.b("last_video", false);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        wifi = new WifiServer(this, new WifiServer.Cams() {
            @Override public Cam main() { return main; }
            @Override public Cam cam(int n) {
                if (n < 1 || n > cams.length) return null;
                synchronized (cams) { return cams[n - 1]; }
            }
            @Override public String label(int n) {
                Cam c = cam(n);
                return c == null ? "" : camName(c);
            }
        }, this::log);

        buildUi();
        applyLookToPreview();
        updateModeUi();
        showPage(PAGE_CAMERA);
        if (lastUri != null) {
            final Uri u = lastUri;
            worker.execute(() -> loadThumb(u));
        }

        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbReceiver, f);

        thermalListener = status -> {
            if (status >= PowerManager.THERMAL_STATUS_MODERATE) log("Phone temperature warning (level " + status + ").");
            if (status >= PowerManager.THERMAL_STATUS_SEVERE && isRecording()) {
                log("The phone is getting too hot, so the recording is being saved and stopped.");
                worker.execute(this::stopRecording);
            }
        };
        getSystemService(PowerManager.class).addThermalStatusListener(getMainExecutor(), thermalListener);

        String ver = "?";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
        log("EyeToy Cam " + ver + " on Android " + Build.VERSION.RELEASE + " (" + Build.MODEL + ")");
        log("Plug the EyeToy in with the adapter, then tap Connect.");

        handleIntent(getIntent());
        if (prefs.b("wifi_auto", false)) ui.post(() -> {
            log("Wi-Fi webcam turns on by itself (Settings > Wi-Fi webcam).");
            setWifiOn(true);
        });
        if (!prefs.b("setup_checked", false)) ui.postDelayed(() -> setupCheck(true), 2500);
        worker.execute(() -> {
            int n = Recorder.recoverUnfinished(this, this::log);
            if (n > 0) ui.post(() -> Toast.makeText(this, n == 1 ? "Rescued 1 unfinished video."
                    : "Rescued " + n + " unfinished videos.", Toast.LENGTH_LONG).show());
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!worker.isShutdown()) worker.execute(this::refreshLast);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            log("EyeToy plugged in.");
            connect();
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(wifiTick);
        if (wifi.isRunning()) {
            wifi.stop();
            RecordService.setWifi(this, false);
        }
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
        try { getSystemService(PowerManager.class).removeThermalStatusListener(thermalListener); } catch (Exception ignored) { }
        worker.execute(this::stopAll);
        worker.shutdown();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ UI building

    private int dp(float v) { return Ps2Ui.dp(this, v); }

    private void buildUi() {
        Ps2Ui.apply(Theme.byId(prefs.s("theme", Theme.DEFAULT)));
        applySystemBars();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ps2Ui.theme.bgBottom);
        View bg = Ps2Ui.theme.light ? new RetroBackground(this) : new NeonBackground(this);
        background = (Backdrop) bg;
        root.addView(bg, new FrameLayout.LayoutParams(MATCH, MATCH));

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, bt;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets in = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = in.left; t = in.top; r = in.right; bt = in.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight(); bt = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(dp(14) + l, t + dp(6), dp(14) + r, bt + dp(10));
            return insets;
        });
        root.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));

        // tab bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"CAMERA", "SETTINGS", "LOG"};
        int[] icons = {IconView.CAMERA, IconView.GEAR, IconView.LOG};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setGravity(Gravity.CENTER);
            box.setPadding(dp(4), dp(11), dp(4), dp(11));
            box.setOnClickListener(v -> showPage(idx));
            IconView icon = new IconView(this, icons[i]);
            box.addView(icon, new LinearLayout.LayoutParams(dp(18), dp(18)));
            TextView t = Ps2Ui.text(this, names[i], 13, Ps2Ui.DIM, true);
            t.setLetterSpacing(0.08f);
            t.setSingleLine(true);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(WRAP, WRAP);
            tl.leftMargin = dp(7);
            box.addView(t, tl);
            tabs[i] = t;
            tabIcons[i] = icon;
            tabBoxes[i] = box;
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(0, WRAP, 1f);
            bl.leftMargin = dp(2);
            bl.rightMargin = dp(2);
            tabBar.addView(box, bl);
        }
        content.addView(tabBar, new LinearLayout.LayoutParams(MATCH, WRAP));

        FrameLayout pageFrame = new FrameLayout(this);
        LinearLayout.LayoutParams pfl = new LinearLayout.LayoutParams(MATCH, 0, 1f);
        pfl.topMargin = dp(6);
        content.addView(pageFrame, pfl);
        pages[PAGE_CAMERA] = buildCameraPage();
        pages[PAGE_SETTINGS] = buildSettingsPage();
        pages[PAGE_LOG] = buildLogPage();
        for (View p : pages) pageFrame.addView(p, new FrameLayout.LayoutParams(MATCH, MATCH));

        saveOverlay = new SaveOverlay(this);
        root.addView(saveOverlay, new FrameLayout.LayoutParams(MATCH, MATCH));
        setContentView(root);
    }

    /** Dark status-bar icons on the light Retro look, light icons otherwise. */
    private void applySystemBars() {
        boolean light = Ps2Ui.theme.light;
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController wic = getWindow().getInsetsController();
            if (wic != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                wic.setSystemBarsAppearance(light ? mask : 0, mask);
            }
        } else {
            View d = getWindow().getDecorView();
            int f = d.getSystemUiVisibility();
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            d.setSystemUiVisibility(light ? (f | mask) : (f & ~mask));
        }
        getWindow().getDecorView().setBackgroundColor(Ps2Ui.theme.bgBottom);
    }

    private View spacer(float weight) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(MATCH, 0, weight));
        return v;
    }

    private View buildCameraPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        spacerTop = spacer(0.5f);
        page.addView(spacerTop);

        // ---- picture frame ----
        previewFrame = new AspectLayout(this);
        // a visible frame around the picture
        previewFrame.setBackground(Ps2Ui.panel(this, Ps2Ui.theme.light ? 0xFFB3B5BA : 0xCC040B22,
                Ps2Ui.theme.light ? 0xFF6F7278 : Ps2Ui.CYAN, 10));
        int fp = dp(Ps2Ui.theme.glow ? 6 : 5);
        previewFrame.setPadding(fp, fp, fp, fp);
        screen = new FrameLayout(this);
        screen.setBackgroundColor(0xFF000000);
        previewFrame.addView(screen, new FrameLayout.LayoutParams(MATCH, MATCH));

        // one picture per camera; tiles are added by layoutTiles()
        grid = new CamGrid(this, dp(3));
        screen.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));

        noCamera = new LinearLayout(this);
        noCamera.setOrientation(LinearLayout.VERTICAL);
        noCamera.setGravity(Gravity.CENTER);
        TextView nc1 = Ps2Ui.glow(Ps2Ui.text(this, "No camera connected", 18, Ps2Ui.HUD, true), 0x806FB5FF);
        TextView nc2 = Ps2Ui.text(this, "Plug in your EyeToy with the USB adapter", 13, Ps2Ui.HUD_DIM, false);
        TextView connectBtn = Ps2Ui.text(this, "CONNECT", 14, Ps2Ui.SEL_TEXT, true);
        connectBtn.setLetterSpacing(0.14f);
        connectBtn.setGravity(Gravity.CENTER);
        connectBtn.setPadding(dp(28), dp(11), dp(28), dp(11));
        connectBtn.setBackground(Ps2Ui.panel(this, Ps2Ui.SEL, Ps2Ui.CYAN, 22));
        connectBtn.setOnClickListener(v -> connect());
        noCamera.addView(nc1);
        noCamera.addView(nc2);
        LinearLayout.LayoutParams cbl = new LinearLayout.LayoutParams(WRAP, WRAP);
        cbl.topMargin = dp(16);
        noCamera.addView(connectBtn, cbl);
        screen.addView(noCamera, new FrameLayout.LayoutParams(MATCH, MATCH));

        pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                setZoom(look.zoom * d.getScaleFactor(), true);
                return true;
            }
        });
        // with several cameras: tap a picture to make it the main camera, double-tap to show it alone
        final android.view.GestureDetector taps = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapConfirmed(android.view.MotionEvent e) {
                        onTileTapped(grid.camAt(e.getX(), e.getY()));
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(android.view.MotionEvent e) {
                        onTileDoubleTapped(grid.camAt(e.getX(), e.getY()));
                        return true;
                    }
                });
        // in Free layout, pinching a window resizes it
        winPinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                View t = dragCam < 0 ? null : findTile(dragCam);
                if (t != null) grid.resizeWindow(dragCam, t.getWidth() * d.getScaleFactor(), true);
                dragMoved = true;
                return true;
            }
        });
        screen.setOnTouchListener((v, e) -> {
            if (grid.isFree() && grid.solo() < 0) {
                onWindowTouch(e);
            } else {
                pinch.onTouchEvent(e);
            }
            // a drag or pinch never counts as a tap (the detector cancels taps on movement and second fingers)
            taps.onTouchEvent(e);
            return true;
        });

        brackets = new FocusBrackets(this);
        brackets.setVisibility(View.GONE);
        screen.addView(brackets, new FrameLayout.LayoutParams(MATCH, MATCH));

        waveRing = new WaveRing(this);
        screen.addView(waveRing, new FrameLayout.LayoutParams(MATCH, MATCH));

        // ---- bottom centre: Wi-Fi webcam on/off and its address ----
        wifiBadge = Ps2Ui.hud(this, "", 11, Ps2Ui.HUD);
        wifiBadge.setGravity(Gravity.CENTER);
        wifiBadge.setLineSpacing(0, 1.1f);
        wifiBadge.setPadding(dp(10), dp(5), dp(10), dp(5));
        wifiBadge.setClickable(true);
        wifiBadge.setOnClickListener(v -> setWifiOn(!wifi.isRunning()));
        FrameLayout.LayoutParams wbl = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        wbl.bottomMargin = dp(10);
        screen.addView(wifiBadge, wbl);
        updateWifiBadge();

        // ---- top-left: REC indicator, then mode / size / live info ----
        LinearLayout topLeft = new LinearLayout(this);
        topLeft.setOrientation(LinearLayout.VERTICAL);
        recBox = new LinearLayout(this);
        recBox.setOrientation(LinearLayout.HORIZONTAL);
        recBox.setGravity(Gravity.CENTER_VERTICAL);
        recBox.setPadding(dp(10), dp(6), dp(12), dp(6));
        recBox.setBackground(Ps2Ui.panel(this, 0x99000000, 0, 14));
        recDot = new View(this);
        recDot.setBackground(Ps2Ui.circle(Ps2Ui.RED, 0, 0));
        recBox.addView(recDot, new LinearLayout.LayoutParams(dp(12), dp(12)));
        TextView recText = Ps2Ui.text(this, "REC", 14, Ps2Ui.RED, true);
        recText.setLetterSpacing(0.1f);
        LinearLayout.LayoutParams rtl = new LinearLayout.LayoutParams(WRAP, WRAP);
        rtl.leftMargin = dp(7);
        recBox.addView(recText, rtl);
        recSub = Ps2Ui.text(this, "0:00", 13, Ps2Ui.HUD, false);
        LinearLayout.LayoutParams rsl = new LinearLayout.LayoutParams(WRAP, WRAP);
        rsl.leftMargin = dp(8);
        recBox.addView(recSub, rsl);
        micMeter = new LevelMeter(this);
        micMeter.setVisibility(View.GONE);
        LinearLayout.LayoutParams mml = new LinearLayout.LayoutParams(dp(64), dp(10));
        mml.leftMargin = dp(10);
        recBox.addView(micMeter, mml);
        recBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams rbl = new LinearLayout.LayoutParams(WRAP, WRAP);
        rbl.bottomMargin = dp(6);
        topLeft.addView(recBox, rbl);
        hudMode = Ps2Ui.hud(this, "", 13, Ps2Ui.HUD);
        hudMode.setLineSpacing(0, 1.1f);
        topLeft.addView(hudMode);
        FrameLayout.LayoutParams tll = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START);
        tll.setMargins(dp(10), dp(10), 0, 0);
        screen.addView(topLeft, tll);

        // ---- bottom corners: date / time, free storage ----
        hudClock = Ps2Ui.hud(this, "", 13, Ps2Ui.HUD);
        hudClock.setLineSpacing(0, 1.1f);
        FrameLayout.LayoutParams hcl = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.START);
        hcl.setMargins(dp(10), 0, 0, dp(10));
        screen.addView(hudClock, hcl);
        hudStore = Ps2Ui.hud(this, "", 12, Ps2Ui.HUD);
        hudStore.setPadding(dp(7), dp(3), dp(7), dp(3));
        hudStore.setBackground(Ps2Ui.panel(this, 0x66000000, 0xCCFFFFFF, 2));
        FrameLayout.LayoutParams hsl = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END);
        hsl.setMargins(0, 0, dp(10), dp(10));
        screen.addView(hudStore, hsl);
        hudMode.setVisibility(View.GONE);
        hudClock.setVisibility(View.GONE);
        hudStore.setVisibility(View.GONE);

        countdownView = Ps2Ui.glow(Ps2Ui.text(this, "3", 96, Ps2Ui.HUD, true), 0xCC6FB5FF);
        countdownView.setGravity(Gravity.CENTER);
        countdownView.setVisibility(View.GONE);
        screen.addView(countdownView, new FrameLayout.LayoutParams(MATCH, MATCH));

        flashView = new View(this);
        flashView.setBackgroundColor(Color.WHITE);
        flashView.setVisibility(View.GONE);
        screen.addView(flashView, new FrameLayout.LayoutParams(MATCH, MATCH));

        page.addView(previewFrame, new LinearLayout.LayoutParams(MATCH, WRAP));
        page.addView(buildToolsRow());
        spacerMid = spacer(1f);
        page.addView(spacerMid);

        // ---- mode selector ----
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER);
        modeRow.setBackground(Ps2Ui.panel(this, Ps2Ui.PANEL, Ps2Ui.EDGE, 8));
        modeRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        String[] mn = {"VIDEO", "PHOTO", "TIME-LAPSE"};
        final String[] ids = {Prefs.MODE_VIDEO, Prefs.MODE_PHOTO, Prefs.MODE_TIMELAPSE};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView t = Ps2Ui.text(this, mn[i], 13, Ps2Ui.DIM, true);
            t.setLetterSpacing(0.06f);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setPadding(dp(8), dp(10), dp(8), dp(10));
            t.setOnClickListener(v -> setMode(ids[idx]));
            modeTabs[i] = t;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            lp.leftMargin = dp(1);
            lp.rightMargin = dp(1);
            modeRow.addView(t, lp);
        }
        page.addView(modeRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        // ---- controls: two buttons either side of the shutter ----
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);

        mirrorBtn = squareButton(IconView.MIRROR, "MIRROR");
        mirrorBtn.setOnClickListener(v -> setMirror(!look.mirror));
        flipBtn = squareButton(IconView.FLIP, "FLIP");
        flipBtn.setOnClickListener(v -> setFlip(!look.flip));
        LinearLayout logBtn = squareButton(IconView.LOG, "LOG");
        logBtn.setOnClickListener(v -> showPage(PAGE_LOG));
        LinearLayout settingsBtn = squareButton(IconView.GEAR, "SETTINGS");
        settingsBtn.setOnClickListener(v -> showPage(PAGE_SETTINGS));
        shutter = new ShutterView(this);
        shutter.setOnClickListener(v -> onShutterClick());

        controls.addView(buttonColumn(mirrorBtn, flipBtn), new LinearLayout.LayoutParams(0, WRAP, 1f));
        controls.addView(shutter, new LinearLayout.LayoutParams(dp(112), dp(112)));
        controls.addView(buttonColumn(logBtn, settingsBtn), new LinearLayout.LayoutParams(0, WRAP, 1f));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, WRAP);
        clp.topMargin = dp(10);
        clp.bottomMargin = dp(Ps2Ui.theme.light ? 22 : 6);
        page.addView(controls, clp);
        return page;
    }

    /** Under the picture: last photo or video, zoom slider, and the photo self-timer. */
    private View buildToolsRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 6));
        thumb.setPadding(dp(3), dp(3), dp(3), dp(3));
        thumb.setImageBitmap(lastThumb);
        thumb.setOnClickListener(v -> startActivity(new Intent(this, GalleryActivity.class)));
        row.addView(thumb, new LinearLayout.LayoutParams(dp(50), dp(50)));

        LinearLayout zoomCol = new LinearLayout(this);
        zoomCol.setOrientation(LinearLayout.VERTICAL);
        zoomLabel = Ps2Ui.text(this, "", 11, Ps2Ui.DIM, true);
        zoomLabel.setLetterSpacing(0.08f);
        zoomCol.addView(zoomLabel);
        zoomBar = new SeekBar(this);
        zoomBar.setMax(300);
        zoomBar.setProgress(Math.round((look.zoom - 1f) * 100));
        zoomBar.setProgressTintList(ColorStateList.valueOf(Ps2Ui.CYAN));
        zoomBar.setThumbTintList(ColorStateList.valueOf(Ps2Ui.WHITE));
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) setZoom(1f + p / 100f, false);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        zoomCol.addView(zoomBar, new LinearLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams zl = new LinearLayout.LayoutParams(0, WRAP, 1f);
        zl.leftMargin = dp(12);
        zl.rightMargin = dp(12);
        row.addView(zoomCol, zl);
        updateZoomLabel();

        timerChip = Ps2Ui.text(this, "", 12, Ps2Ui.WHITE, true);
        timerChip.setLetterSpacing(0.06f);
        timerChip.setGravity(Gravity.CENTER);
        timerChip.setSingleLine(true);
        timerChip.setPadding(dp(10), dp(8), dp(10), dp(8));
        timerChip.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
        timerChip.setMinWidth(dp(86));
        timerChip.setOnClickListener(v -> {
            prefs.putI("timer_idx", (prefs.i("timer_idx", 0) + 1) % TIMER_S.length);
            updateTimerChip();
        });
        row.addView(timerChip, new LinearLayout.LayoutParams(WRAP, WRAP));
        updateTimerChip();

        // retro effect: tap to step through them
        fxChip = Ps2Ui.text(this, "", 12, Ps2Ui.WHITE, true);
        fxChip.setLetterSpacing(0.06f);
        fxChip.setGravity(Gravity.CENTER);
        fxChip.setSingleLine(true);
        fxChip.setPadding(dp(10), dp(8), dp(10), dp(8));
        fxChip.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
        fxChip.setMinWidth(dp(86));
        fxChip.setOnClickListener(v -> setEffect((look.effect + 1) % Effects.NAMES.length));
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(WRAP, WRAP);
        fl.leftMargin = dp(6);
        row.addView(fxChip, fl);
        updateFxChip();

        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(MATCH, WRAP);
        rl.topMargin = dp(12);
        row.setLayoutParams(rl);
        return row;
    }

    private void updateFxChip() {
        fxChip.setText("FX " + Effects.NAMES[look.effect]);
        fxChip.setTextColor(look.effect == Effects.OFF ? Ps2Ui.DIM : Ps2Ui.WHITE);
    }

    /** Picks a retro effect for the live picture, photos and video (works mid-recording too). */
    private void setEffect(int e) {
        look.effect = e;
        prefs.putI("effect", e);
        updateFxChip();
        applyLookToPreview();
    }

    private void updateTimerChip() {
        int s = TIMER_S[prefs.i("timer_idx", 0)];
        timerChip.setText(s == 0 ? "TIMER OFF" : "TIMER " + s + "S");
        timerChip.setTextColor(s == 0 ? Ps2Ui.DIM : Ps2Ui.WHITE);
    }

    private void updateZoomLabel() {
        zoomLabel.setText(String.format(Locale.US, "ZOOM %.1f\u00D7", look.zoom));
    }

    private void setZoom(float z, boolean fromPinch) {
        z = Math.max(1f, Math.min(4f, z));
        look.zoom = z;
        prefs.putI("zoom_pct", Math.round(z * 100));
        if (fromPinch) zoomBar.setProgress(Math.round((z - 1f) * 100));
        updateZoomLabel();
        applyLookToPreview();
    }

    /** A square button with an icon over a small label. */
    private LinearLayout squareButton(int iconType, String label) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setPadding(dp(4), dp(8), dp(4), dp(6));
        b.setBackground(buttonBg(false));
        IconView icon = new IconView(this, iconType);
        b.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView t = Ps2Ui.text(this, label, 10, Ps2Ui.WHITE, true);
        t.setLetterSpacing(0.06f);
        t.setSingleLine(true);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(WRAP, WRAP);
        tl.topMargin = dp(4);
        b.addView(t, tl);
        b.setTag(new View[]{icon, t});
        return b;
    }

    private View buttonColumn(View top, View bottom) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(dp(78), dp(62));
        a.bottomMargin = dp(10);
        col.addView(top, a);
        col.addView(bottom, new LinearLayout.LayoutParams(dp(78), dp(62)));
        return col;
    }

    private android.graphics.drawable.Drawable buttonBg(boolean on) {
        return on ? Ps2Ui.selected(this, 8) : Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8);
    }

    private void paintButton(LinearLayout b, boolean on) {
        b.setBackground(buttonBg(on));
        View[] parts = (View[]) b.getTag();
        int col = on ? Ps2Ui.SEL_TEXT : Ps2Ui.WHITE;
        ((IconView) parts[0]).setColor(col);
        ((TextView) parts[1]).setTextColor(col);
    }

    /** Updates the date, time and free storage shown on the picture. */
    private final Runnable hudTick = new Runnable() {
        @Override
        public void run() {
            if (hudClock == null) return;
            Date now = new Date();
            hudClock.setText(new SimpleDateFormat("MMM dd yyyy", Locale.US).format(now).toUpperCase(Locale.US)
                    + "\n" + new SimpleDateFormat("hh:mm a", Locale.US).format(now));
            hudStore.setText(String.format(Locale.US, "▮ %.1f GB", freeBytes() / 1073741824.0));
            ui.removeCallbacks(this);
            ui.postDelayed(this, 5000);
        }
    };

    private void updateHudMode() {
        if (hudMode == null) return;
        String m = Prefs.MODE_PHOTO.equals(mode) ? "PHOTO" : Prefs.MODE_TIMELAPSE.equals(mode) ? "TIME-LAPSE" : "VIDEO";
        hudMode.setText(m + "\n640×480\n" + hudLive);
    }

    private View buildSettingsPage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        settingsList = new LinearLayout(this);
        settingsList.setOrientation(LinearLayout.VERTICAL);
        settingsList.setPadding(0, dp(12), 0, dp(24));
        sv.addView(settingsList, new FrameLayout.LayoutParams(MATCH, WRAP));
        return sv;
    }

    /** (Re)fills the settings page so it always shows the current values. */
    private void fillSettings() {
        settingsList.removeAllViews();

        // ---- look ----
        LinearLayout lookBox = Ps2Ui.section(this, settingsList, "Look");
        lookBox.addView(Ps2Ui.toggleRow(this, "Details on screen",
                "Mode, size, frame rate, date, time and free space over the picture. Turn off for a clearer frame.",
                prefs.b("hud_screen", true), on -> {
                    prefs.putB("hud_screen", on);
                    setHudVisible(streaming);
                }));
        lookBox.addView(Ps2Ui.toggleRow(this, "Details on video",
                "Burns size, frame rate, camera name, date and time into the video itself. Applies to the next recording.",
                prefs.b("hud_video", false), on -> prefs.putB("hud_video", on)));
        lookBox.addView(Ps2Ui.segmentRow(this, "Style", "Changes colours and buttons only. Everything works the same.",
                Theme.NAMES, Theme.index(prefs.s("theme", Theme.DEFAULT)), i -> {
                    if (Theme.IDS[i].equals(prefs.s("theme", Theme.DEFAULT))) return;
                    if (isRecording() || countingDown || saveOverlay.isShowing()) {
                        Toast.makeText(this, "Stop recording first, then change the style.", Toast.LENGTH_SHORT).show();
                        ui.post(this::fillSettings);
                        return;
                    }
                    prefs.putS("theme", Theme.IDS[i]);
                    ui.post(this::rebuildUi);
                }));

        // ---- camera names ----
        java.util.List<Cam> named = camList();
        LinearLayout nameBox = Ps2Ui.section(this, settingsList, named.size() > 1 ? "Camera names" : "Camera name");
        Cam mc = main;
        boolean known = mc != null && !mc.stableId().isEmpty();
        boolean allKnown = true;
        for (Cam c : named) if (c.stableId().isEmpty()) allKnown = false;
        nameBox.addView(Ps2Ui.text(this,
                named.size() > 1
                        ? "Shown on each picture and used in file names and photo info. "
                        + (allKnown ? "Each name and picture position stays with its camera after unplugging."
                        : "Some cameras look identical to the phone, so their names go with the number: plug them in the same order each time.")
                        : mc == null
                        ? "Used in file names and photo info. Connect a camera to name it."
                        : known
                        ? "Used in file names and photo info. Remembered for this camera, even after unplugging."
                        : "Used in file names and photo info. This EyeToy doesn't tell the phone who it is, so set this when you swap cameras.",
                12, Ps2Ui.DIM, false));
        if (named.size() > 1) {
            for (Cam c : named) addNameEditor(nameBox, c, "CAM " + c.number() + (c == mc ? " \u00B7 MAIN" : ""));
        } else {
            addNameEditor(nameBox, mc, null);
        }

        // ---- several cameras ----
        LinearLayout multi = Ps2Ui.section(this, settingsList, "Cameras");
        multi.addView(Ps2Ui.segmentRow(this, "Layout with more than one camera",
                "Auto stacks two cameras and uses a 2\u00D72 grid for three or four. Free lets you drag each picture anywhere and resize it from its corner or by pinching. Tap a picture to make it the main camera (it watches for waves and goes first in the combined video); double-tap to see it alone.",
                new String[]{"Auto", "Stacked", "Grid", "Free"}, prefs.i("multi_layout", CamGrid.AUTO), i -> {
                    prefs.putI("multi_layout", i);
                    layoutTiles();
                }));
        multi.addView(Ps2Ui.segmentRow(this, "Record video from",
                "Every camera saves its own video (_cam1, _cam2...), all with the same sound. Main camera records just the one you picked.",
                new String[]{"Main camera", "Every camera"}, prefs.b("rec_all", true) ? 1 : 0,
                i -> prefs.putB("rec_all", i == 1)));
        multi.addView(Ps2Ui.segmentRow(this, "Also save a combined video",
                "One more video with every camera in it. Grid gives each camera its own square at full size; Picture-in-picture shows the main camera big and the others small in the corner.",
                new String[]{"Off", "Grid", "Pic-in-pic"}, prefs.i("rec_combo", 0),
                i -> prefs.putI("rec_combo", i)));
        multi.addView(Ps2Ui.toggleRow(this, "Share USB bandwidth",
                "Turn on if a second camera won't start through your hub. Every camera then uses a smaller stream at up to 10 fps. Restarts the cameras.",
                prefs.b("usb_share", false), on -> {
                    prefs.putB("usb_share", on);
                    if (streaming) {
                        if (isRecording()) log("Sharing applies after you stop recording and reconnect.");
                        else restartCamera();
                    }
                }));

        // ---- Wi-Fi webcam ----
        LinearLayout wf = Ps2Ui.section(this, settingsList, "Wi-Fi webcam");
        wf.addView(Ps2Ui.toggleRow(this, "Stream to a PC over Wi-Fi",
                "Sends the camera picture to OBS or a web browser on the same Wi-Fi. You can also tap WI-FI at the bottom of the picture.",
                wifi.isRunning(), this::setWifiOn));
        wf.addView(Ps2Ui.toggleRow(this, "Turn on when the app opens",
                "So OBS finds the phone again without a tap. The OBS scene file is on the page at the phone's address.",
                prefs.b("wifi_auto", false), on -> prefs.putB("wifi_auto", on)));
        wf.addView(Ps2Ui.toggleRow(this, "Send sound", "The EyeToy's microphone, as a separate sound stream.",
                prefs.b("wifi_sound", true), on -> {
                    prefs.putB("wifi_sound", on);
                    wifi.setSound(on);
                    if (on && wifi.isRunning()) askMicForWifi();
                }));
        TextView wfInfo = Ps2Ui.text(this, wifiHelp(), 12, Ps2Ui.DIM, false);
        wfInfo.setLineSpacing(0, 1.15f);
        wfInfo.setTextIsSelectable(true);
        wf.addView(wfInfo);

        // ---- video ----
        LinearLayout vid = Ps2Ui.section(this, settingsList, "Video");
        vid.addView(Ps2Ui.segmentRow(this, "Frame rate", "30 is smoothest; 15 is gentler in dim rooms.",
                new String[]{"15 fps", "30 fps"}, prefs.fps() >= 30 ? 1 : 0, i -> {
                    prefs.putI("fps", i == 1 ? 30 : 15);
                    if (streaming && camFps() != startedFps) {
                        if (isRecording()) log("The new frame rate applies after you stop recording.");
                        else restartCamera();
                    }
                }));
        vid.addView(Ps2Ui.toggleRow(this, "Record sound", "Uses the EyeToy's built-in microphone.",
                prefs.b("sound", true), on -> prefs.putB("sound", on)));
        vid.addView(Ps2Ui.segmentRow(this, "Start a new file every",
                "Splits long videos into parts so one problem never loses everything. There can be a gap of about a second between parts.",
                SPLIT_NAMES, prefs.i("split_idx", 0), i -> prefs.putI("split_idx", i)));

        // ---- picture ----
        LinearLayout pic = Ps2Ui.section(this, settingsList, "Picture");
        pic.addView(buildBrightnessRow());
        pic.addView(buildContrastRow());
        pic.addView(Ps2Ui.toggleRow(this, "Mirror", "Flip left and right, like a selfie.", look.mirror, this::setMirror));
        pic.addView(Ps2Ui.toggleRow(this, "Flip upside down", null, look.flip, this::setFlip));
        pic.addView(Ps2Ui.toggleRow(this, "Volume buttons take a photo",
                "Also works with a Bluetooth selfie remote. A keyboard's Space or P key and the camera button always take one.",
                prefs.b("vol_photo", false), on -> prefs.putB("vol_photo", on)));

        // ---- indicators ----
        LinearLayout ind = Ps2Ui.section(this, settingsList, "Recording lights");
        ind.addView(Ps2Ui.toggleRow(this, "Blink the REC dot", "Off keeps the red dot steady.",
                prefs.b("blink_dot", false), on -> prefs.putB("blink_dot", on)));
        ind.addView(Ps2Ui.toggleRow(this, "Blink the camera's light while recording", "The light on the EyeToy itself.",
                prefs.b("blink_led", false), on -> {
                    prefs.putB("blink_led", on);
                    if (isRecording()) {
                        if (on) startLedBlink(); else stopLedBlink();
                    }
                }));

        // ---- wave ----
        LinearLayout wv = Ps2Ui.section(this, settingsList, "Wave to record");
        wv.addView(Ps2Ui.toggleRow(this, "Wave control",
                "Wave at the ring in the top-right of the picture. A 3-2-1 countdown starts it; wave again to stop.",
                prefs.b("wave", true), on -> {
                    prefs.putB("wave", on);
                    wave.reset();
                    waveRing.setActive(on && streaming);
                }));

        // ---- time-lapse ----
        LinearLayout tl = Ps2Ui.section(this, settingsList, "Time-lapse");
        final TextView tlInfo = Ps2Ui.text(this, "", 12, Ps2Ui.DIM, false);
        final Runnable updateTl = () -> {
            int s = TL_SECONDS[tlIdx()];
            double perHour = 3600.0 / s / TL_OUT_FPS;
            tlInfo.setText(String.format(Locale.US,
                    "One picture every %s. An hour of recording becomes about %s of video at %d fps.",
                    TL_NAMES[tlIdx()], perHour < 90 ? String.format(Locale.US, "%.0f seconds", perHour)
                            : String.format(Locale.US, "%.1f minutes", perHour / 60), TL_OUT_FPS));
        };
        tl.addView(Ps2Ui.segmentRow(this, "Picture every", null, TL_NAMES, tlIdx(), 5, i -> {
            prefs.putI("tl_idx", i);
            updateTl.run();
        }));
        updateTl.run();
        tl.addView(tlInfo);
        tl.addView(Ps2Ui.segmentRow(this, "Stop by itself after", "Handy for overnight time-lapses.",
                TL_STOP_NAMES, tlStopIdx(), i -> prefs.putI("tl_stop_idx", i)));
        tl.addView(Ps2Ui.toggleRow(this, "Dim the screen while it runs",
                "Saves battery on long time-lapses. The screen goes dark " + (DIM_AFTER_MS / 1000)
                        + " seconds after you last touch it; touch it to see the picture again.",
                prefs.b("tl_dim", false), on -> {
                    prefs.putB("tl_dim", on);
                    updateDim();
                }));

        // ---- info ----
        LinearLayout info = Ps2Ui.section(this, settingsList, "Camera info");
        TextView infoText = Ps2Ui.text(this, cameraInfo(), 13, Ps2Ui.WHITE, false);
        infoText.setLineSpacing(0, 1.15f);
        info.addView(infoText);
        TextView disc = Ps2Ui.text(this, "DISCONNECT CAMERA", 13, Ps2Ui.WHITE, true);
        disc.setLetterSpacing(0.1f);
        disc.setGravity(Gravity.CENTER);
        disc.setPadding(0, dp(11), 0, dp(11));
        disc.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
        disc.setText(camList().size() > 1 ? "DISCONNECT ALL CAMERAS" : "DISCONNECT CAMERA");
        disc.setOnClickListener(v -> worker.execute(this::stopAll));
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(MATCH, WRAP);
        dl.topMargin = dp(10);
        info.addView(disc, dl);
        TextView chk = Ps2Ui.text(this, "RUN SETUP CHECK", 13, Ps2Ui.WHITE, true);
        chk.setLetterSpacing(0.1f);
        chk.setGravity(Gravity.CENTER);
        chk.setPadding(0, dp(11), 0, dp(11));
        chk.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
        chk.setOnClickListener(v -> setupCheck(false));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(MATCH, WRAP);
        cl.topMargin = dp(10);
        info.addView(chk, cl);
    }

    /** Name chips plus a text box for one camera (or, with none connected, for the last one used). */
    private void addNameEditor(LinearLayout box, final Cam cam, String heading) {
        if (heading != null) {
            TextView h = Ps2Ui.text(this, heading, 12, Ps2Ui.WHITE, true);
            h.setLetterSpacing(0.1f);
            LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(WRAP, WRAP);
            hl.topMargin = dp(12);
            box.addView(h, hl);
        }
        final String key = cam != null ? cam.key() : cameraKey;
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        final EditText nameField = new EditText(this);
        for (String n : new String[]{"EyeToy", "Grey", "Black"}) {
            TextView ch = Ps2Ui.text(this, n, 13, Ps2Ui.WHITE, true);
            ch.setGravity(Gravity.CENTER);
            ch.setPadding(0, dp(9), 0, dp(9));
            ch.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
            ch.setOnClickListener(v -> nameField.setText(n));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            lp.leftMargin = dp(3);
            lp.rightMargin = dp(3);
            chips.addView(ch, lp);
        }
        LinearLayout.LayoutParams chl = new LinearLayout.LayoutParams(MATCH, WRAP);
        chl.topMargin = dp(8);
        box.addView(chips, chl);
        nameField.setText(cam != null ? camName(cam) : prefs.s("label_" + key, "EyeToy"));
        nameField.setSingleLine(true);
        nameField.setTextColor(Ps2Ui.WHITE);
        nameField.setHintTextColor(Ps2Ui.DIM);
        nameField.setHint("Custom name");
        nameField.setTextSize(15);
        nameField.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
        nameField.setPadding(dp(12), dp(10), dp(12), dp(10));
        nameField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                String t = s.toString().trim();
                if (t.length() > 20) t = t.substring(0, 20);
                prefs.putS("label_" + key, t.isEmpty() ? "EyeToy" : t);
                if (cam != null && cam.label != null) cam.label.setText(tileText(cam, cam == main));
            }
        });
        LinearLayout.LayoutParams nfl = new LinearLayout.LayoutParams(MATCH, WRAP);
        nfl.topMargin = dp(8);
        box.addView(nameField, nfl);
    }

    private View buildBrightnessRow() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(8));
        final TextView title = Ps2Ui.text(this, "", 15, Ps2Ui.WHITE, false);
        box.addView(title);
        box.addView(Ps2Ui.text(this, "Brightens the picture on the phone only. The camera is not touched. Can look grainier.",
                12, Ps2Ui.DIM, false));
        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        sb.setProgress(look.brightness());
        sb.setProgressTintList(ColorStateList.valueOf(Ps2Ui.CYAN));
        sb.setThumbTintList(ColorStateList.valueOf(Ps2Ui.WHITE));
        title.setText("Brightness boost: " + (look.brightness() == 0 ? "off" : "+" + look.brightness() + "%"));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                look.setBrightness(p);
                prefs.putI("brightness", p);
                title.setText("Brightness boost: " + (p == 0 ? "off" : "+" + p + "%"));
                applyLookToPreview();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        box.addView(sb, new LinearLayout.LayoutParams(MATCH, WRAP));
        return box;
    }

    private View buildContrastRow() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(8));
        final TextView title = Ps2Ui.text(this, "", 15, Ps2Ui.WHITE, false);
        box.addView(title);
        box.addView(Ps2Ui.text(this, "Middle is normal. Like the brightness boost, it's done on the phone only.",
                12, Ps2Ui.DIM, false));
        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        sb.setProgress(look.contrast() + 50);
        sb.setProgressTintList(ColorStateList.valueOf(Ps2Ui.CYAN));
        sb.setThumbTintList(ColorStateList.valueOf(Ps2Ui.WHITE));
        title.setText(contrastTitle(look.contrast()));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int c = p - 50;
                if (Math.abs(c) <= 2) c = 0;   // easy to find "normal" again
                look.setContrast(c);
                prefs.putI("contrast", c);
                title.setText(contrastTitle(c));
                applyLookToPreview();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        box.addView(sb, new LinearLayout.LayoutParams(MATCH, WRAP));
        return box;
    }

    private static String contrastTitle(int c) {
        return "Contrast: " + (c == 0 ? "normal" : (c > 0 ? "+" : "") + c * 2 + "%");
    }

    private String cameraInfo() {
        StringBuilder sb = new StringBuilder();
        java.util.List<Cam> list = camList();
        Cam m = main;
        if (m != null && streaming) {
            sb.append("Sony EyeToy USB camera (054c:0155)\n");
            sb.append("Chip: OV519    Sensor: ").append(sensorName.isEmpty() ? "?" : sensorName).append("\n");
            sb.append("Picture: 640 x 480 (").append(Metadata.megapixels(640, 480)).append("), JPEG\n");
            sb.append("Camera ID: ").append(cameraSerial.isEmpty() ? "none given by the camera" : cameraSerial).append("\n");
            if (list.size() > 1) {
                sb.append("\nCameras running: ").append(list.size()).append("\n");
                for (Cam c : list) {
                    sb.append(String.format(Locale.US, "Cam %d%s: %s, %d bytes/packet, %d fps set%s\n", c.number(),
                            c == m ? " (main)" : "", camName(c), c.psize, c.fps,
                            c.serial.isEmpty() ? "" : ", ID " + c.serial));
                }
            }
        } else {
            sb.append("No camera connected.\n");
        }
        sb.append(String.format(Locale.US, "Free storage: %.1f GB", freeBytes() / 1073741824.0));
        return sb.toString();
    }

    private View buildLogPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(0, dp(10), 0, 0);

        statusView = Ps2Ui.text(this, lastStatus, 12, Ps2Ui.CYAN, false);
        page.addView(statusView);

        logScroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextColor(Ps2Ui.LOG_TEXT);
        logView.setTextSize(12);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        logScroll.setBackground(Ps2Ui.panel(this, Ps2Ui.LOG_BG, Ps2Ui.EDGE, 8));
        logView.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(MATCH, 0, 1f);
        llp.topMargin = dp(8);
        llp.bottomMargin = dp(8);
        page.addView(logScroll, llp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView copy = logButton("COPY LOG");
        copy.setOnClickListener(v -> copyLog());
        TextView clear = logButton("CLEAR");
        clear.setOnClickListener(v -> {
            logText.setLength(0);
            logView.setText("");
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, WRAP, 1f);
        b1.rightMargin = dp(6);
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, WRAP, 1f);
        b2.leftMargin = dp(6);
        row.addView(copy, b1);
        row.addView(clear, b2);
        page.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        return page;
    }

    private TextView logButton(String s) {
        TextView t = Ps2Ui.text(this, s, 13, Ps2Ui.WHITE, true);
        t.setLetterSpacing(0.1f);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(11), 0, dp(11));
        t.setBackground(Ps2Ui.panel(this, Ps2Ui.IDLE, Ps2Ui.EDGE, 8));
        return t;
    }

    // ------------------------------------------------------------------ UI state

    private void showPage(int p) {
        if (p == currentPage) return;
        currentPage = p;
        for (int i = 0; i < 3; i++) {
            pages[i].setVisibility(i == p ? View.VISIBLE : View.GONE);
            boolean on = i == p;
            int col = on ? Ps2Ui.SEL_TEXT : Ps2Ui.DIM;
            tabs[i].setTextColor(col);
            tabIcons[i].setColor(col);
            tabBoxes[i].setBackground(on ? Ps2Ui.selected(this, 18) : Ps2Ui.idle(this, 8));
            if (on && !Ps2Ui.theme.light) Ps2Ui.glow(tabs[i], 0x806FB5FF); else tabs[i].setShadowLayer(0, 0, 0, 0);
        }
        if (p == PAGE_SETTINGS) fillSettings();
        if (p == PAGE_LOG) logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    /** Rebuilds the whole screen in the newly chosen style, keeping the camera running. */
    private void rebuildUi() {
        int page = currentPage;
        currentPage = -1;
        ui.removeCallbacks(hudTick);
        ui.removeCallbacks(recBlink);
        buildUi();
        applyLookToPreview();
        updateModeUi();
        logView.setText(logText);
        layoutTiles();
        if (streaming) onCameraLive(); else onCameraGone();
        showPage(page < 0 ? PAGE_CAMERA : page);
    }

    private void applyLookToPreview() {
        for (Cam c : camList()) if (c.view != null) applyLook(c.view);
        paintButton(mirrorBtn, look.mirror);
        paintButton(flipBtn, look.flip);
    }

    private void applyLook(ImageView v) {
        v.setScaleX((look.mirror ? -1f : 1f) * look.zoom);
        v.setScaleY((look.flip ? -1f : 1f) * look.zoom);
        v.setColorFilter(look.filter());
    }

    // ------------------------------------------------------------------ camera tiles

    /** Running cameras in slot order. */
    private java.util.List<Cam> camList() {
        java.util.List<Cam> l = new java.util.ArrayList<>();
        synchronized (cams) {
            for (Cam c : cams) if (c != null) l.add(c);
        }
        return l;
    }

    /**
     * (Re)builds one picture tile per running camera, shapes the frame for the chosen
     * layout, and puts the wave ring on the main camera. UI thread.
     */
    private void layoutTiles() {
        if (grid == null) return;
        java.util.List<Cam> list = camList();
        grid.removeAllViews();
        if (waveRing.getParent() != null) ((ViewGroup) waveRing.getParent()).removeView(waveRing);
        boolean multi = list.size() > 1;
        int layout = prefs.i("multi_layout", CamGrid.AUTO);
        boolean free = multi && layout == CamGrid.FREE;
        Cam m = main;
        boolean soloLeft = false;
        for (Cam c : list) {
            FrameLayout tile = new FrameLayout(this);
            tile.setTag(c.number());
            boolean isMain = c == m;
            int pad = multi ? dp(2) : 0;
            tile.setPadding(pad, pad, pad, pad);
            tile.setBackgroundColor(multi && isMain ? Ps2Ui.CYAN : multi ? 0xFF33363C : 0xFF000000);
            FrameLayout inner = new FrameLayout(this);
            inner.setBackgroundColor(0xFF000000);
            inner.setClipChildren(true);
            tile.addView(inner, new FrameLayout.LayoutParams(MATCH, MATCH));
            ImageView v = new ImageView(this);
            v.setScaleType(ImageView.ScaleType.FIT_XY);
            if (c.view != null && c.view.getDrawable() != null) v.setImageDrawable(c.view.getDrawable());
            applyLook(v);
            inner.addView(v, new FrameLayout.LayoutParams(MATCH, MATCH));
            TextView lb = Ps2Ui.hud(this, tileText(c, isMain), 11, Ps2Ui.HUD);
            lb.setPadding(dp(6), dp(2), dp(6), dp(2));
            lb.setBackground(Ps2Ui.panel(this, 0x88000000, 0, 4));
            lb.setVisibility(multi ? View.VISIBLE : View.GONE);
            FrameLayout.LayoutParams ll = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            ll.bottomMargin = dp(4);
            inner.addView(lb, ll);
            if (free) {
                // corner grip: drag it to resize the window
                TextView grip = Ps2Ui.text(this, "\u25E2", 16, Ps2Ui.WHITE, true);
                grip.setAlpha(0.8f);
                FrameLayout.LayoutParams gl = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END);
                gl.rightMargin = dp(2);
                inner.addView(grip, gl);
            }
            if (isMain) inner.addView(waveRing, new FrameLayout.LayoutParams(MATCH, MATCH));
            c.tile = tile;
            c.view = v;
            c.label = lb;
            if (free && grid.window(c.number()) == null) {
                float[] w = loadWindow(c);
                if (w != null) grid.setWindow(c.number(), w);
            }
            if (c.number() == grid.solo()) soloLeft = true;
            grid.addView(tile);
        }
        if (waveRing.getParent() == null) screen.addView(waveRing, screen.indexOfChild(grid) + 1,
                new FrameLayout.LayoutParams(MATCH, MATCH));
        if (!soloLeft || !multi) grid.setSolo(-1);
        grid.setShape(list.size(), layout);
        previewFrame.setRatio(grid.ratio());

        // with several cameras the pictures get all the room between the picture tools and the buttons
        previewFrame.setFill(multi);
        previewFrame.setLayoutParams(new LinearLayout.LayoutParams(MATCH, multi ? 0 : WRAP, multi ? 1f : 0f));
        spacerTop.setLayoutParams(new LinearLayout.LayoutParams(MATCH, 0, multi ? 0f : 0.5f));
        spacerMid.setLayoutParams(new LinearLayout.LayoutParams(MATCH, multi ? dp(8) : 0, multi ? 0f : 1f));
    }

    private View findTile(int camNumber) {
        for (int i = 0; i < grid.getChildCount(); i++) {
            View v = grid.getChildAt(i);
            if ((Integer) v.getTag() == camNumber) return v;
        }
        return null;
    }

    /** Free layout: drag a window to move it, drag its corner (or pinch it) to resize it. */
    private void onWindowTouch(android.view.MotionEvent e) {
        winPinch.onTouchEvent(e);
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN: {
                View t = grid.viewAt(x, y);
                dragCam = t == null ? -1 : (Integer) t.getTag();
                dragMoved = false;
                dragX = x;
                dragY = y;
                if (t != null) {
                    dragResize = x > t.getRight() - dp(40) && y > t.getBottom() - dp(40);
                    grid.bringChildToFront(t);
                }
                break;
            }
            case android.view.MotionEvent.ACTION_MOVE: {
                if (dragCam < 0 || e.getPointerCount() > 1 || winPinch.isInProgress()) break;
                float dx = x - dragX, dy = y - dragY;
                if (!dragMoved && Math.hypot(dx, dy) < dp(8)) break;
                dragMoved = true;
                View t = findTile(dragCam);
                if (t == null) break;
                if (dragResize) grid.resizeWindow(dragCam, t.getWidth() + dx, false);
                else grid.moveWindow(dragCam, dx, dy);
                dragX = x;
                dragY = y;
                break;
            }
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL:
                if (dragCam >= 0 && dragMoved) saveWindow(dragCam);
                dragCam = -1;
                dragMoved = false;
                break;
            default:
                break;
        }
    }

    private void saveWindow(int camNumber) {
        float[] p = grid.window(camNumber);
        if (p == null) return;
        String v = String.format(Locale.US, "%.4f,%.4f,%.4f", p[0], p[1], p[2]);
        prefs.putS("win_" + camNumber, v);
        Cam c = camByNumber(camNumber);
        if (c != null && !c.stableId().isEmpty()) prefs.putS("win_" + c.stableId(), v);   // follows the camera
    }

    private float[] loadWindow(Cam c) {
        String id = c.stableId();
        String s = id.isEmpty() ? "" : prefs.s("win_" + id, "");
        if (s.isEmpty()) s = prefs.s("win_" + c.number(), "");
        String[] f = s.split(",");
        if (f.length != 3) return null;
        try {
            return new float[]{Float.parseFloat(f[0]), Float.parseFloat(f[1]), Float.parseFloat(f[2])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String tileText(Cam c, boolean isMain) {
        String n = camName(c);
        return "CAM " + c.number() + ("EyeToy".equals(n) ? "" : " \u00B7 " + n.toUpperCase(Locale.US))
                + (isMain ? " \u25CF MAIN" : "") + (c.live ? " \u00B7 " + c.liveFps + " FPS" : "");
    }

    private Cam camByNumber(int number) {
        for (Cam c : camList()) if (c.number() == number) return c;
        return null;
    }

    /** Tapping a picture makes that camera the main one (the one that records and takes photos). */
    private void onTileTapped(int camNumber) {
        if (camList().size() < 2) return;
        Cam c = camByNumber(camNumber);
        if (c == null || c == main) return;
        if (isRecording() || countingDown || saveOverlay.isShowing()) {
            Toast.makeText(this, "Stop recording first, then pick another camera.", Toast.LENGTH_SHORT).show();
            return;
        }
        setMain(c);
        log("Camera " + c.number() + " is now the main camera.");
        layoutTiles();
        if (currentPage == PAGE_SETTINGS) fillSettings();
    }

    /** Double-tapping a picture shows that camera alone, as big as it fits; double-tap again to see them all. */
    private void onTileDoubleTapped(int camNumber) {
        if (camList().size() < 2) return;
        if (grid.solo() >= 0) grid.setSolo(-1);
        else if (camNumber >= 0) grid.setSolo(camNumber);
    }

    /** Makes c the camera that records, takes photos and watches for waves (null when none is left). */
    private void setMain(Cam c) {
        main = c;
        framesShown = 0;
        framesBad = 0;
        wave.reset();
        if (c != null) {
            sensorName = c.sensorName;
            cameraSerial = c.serial;
            cameraKey = c.key();
        }
    }

    private void setFlip(boolean on) {
        look.flip = on;
        prefs.putB("flip", on);
        applyLookToPreview();
    }

    private void setMirror(boolean on) {
        look.mirror = on;
        prefs.putB("mirror", on);
        applyLookToPreview();
    }

    private void setMode(String m) {
        if (isRecording()) {
            log("Stop recording first, then change the mode.");
            return;
        }
        if (m.equals(mode)) return;
        mode = m;
        prefs.putS("mode", m);
        wave.reset();
        updateModeUi();
        if (streaming && camFps() != startedFps) restartCamera();
    }

    private void updateModeUi() {
        String[] ids = {Prefs.MODE_VIDEO, Prefs.MODE_PHOTO, Prefs.MODE_TIMELAPSE};
        for (int i = 0; i < 3; i++) {
            boolean on = ids[i].equals(mode);
            modeTabs[i].setTextColor(on ? Ps2Ui.SEL_TEXT : Ps2Ui.DIM);
            modeTabs[i].setBackground(on ? Ps2Ui.selected(this, 18) : null);
        }
        updateHudMode();
        timerChip.setVisibility(Prefs.MODE_PHOTO.equals(mode) ? View.VISIBLE : View.GONE);
        shutter.setState(Prefs.MODE_PHOTO.equals(mode), isRecording());
    }

    private void updateRecUi(boolean recording) {
        recBox.setVisibility(recording ? View.VISIBLE : View.GONE);
        recDot.setAlpha(1f);
        recDotOn = true;
        shutter.setState(Prefs.MODE_PHOTO.equals(mode), recording);
        background.setAnimated(!recording);
        ui.removeCallbacks(recBlink);
        if (recording && prefs.b("blink_dot", false)) ui.postDelayed(recBlink, 600);
        ui.removeCallbacks(micTick);
        micMeter.setVisibility(View.GONE);
        if (recording) micTick.run();
        updateDim();
    }

    /** Moves the mic level meter while a recording with sound runs. */
    private final Runnable micTick = new Runnable() {
        @Override
        public void run() {
            Recorder r = recorder;
            if (r == null || !r.isRunning()) {
                micMeter.setVisibility(View.GONE);
                if (rotating) ui.postDelayed(this, 200);   // between two parts of a split recording
                return;
            }
            MicSource mc = mic;
            float l = r.hasSound() && mc != null ? mc.level() : -1f;
            micMeter.setVisibility(l < 0 ? View.GONE : View.VISIBLE);
            if (l >= 0) micMeter.setLevel(l);
            ui.postDelayed(this, 80);
        }
    };

    private final Runnable recBlink = new Runnable() {
        @Override
        public void run() {
            if (!isRecording() || !prefs.b("blink_dot", false)) {
                recDot.setAlpha(1f);
                return;
            }
            recDotOn = !recDotOn;
            recDot.setAlpha(recDotOn ? 1f : 0.12f);
            ui.postDelayed(this, 600);
        }
    };

    private void onCameraLive() {
        noCamera.setVisibility(View.GONE);
        setHudVisible(true);
        waveRing.setActive(prefs.b("wave", true));
        if (currentPage == PAGE_SETTINGS) fillSettings();
    }

    private void onCameraGone() {
        noCamera.setVisibility(View.VISIBLE);
        layoutTiles();
        waveRing.setActive(false);
        hudLive = "";
        setHudVisible(false);
        recBox.setVisibility(View.GONE);
        endCountdown();
        background.setAnimated(true);
        if (currentPage == PAGE_SETTINGS) fillSettings();
    }

    private void setHudVisible(boolean on) {
        on = on && prefs.b("hud_screen", true);
        int v = on ? View.VISIBLE : View.GONE;
        hudMode.setVisibility(v);
        hudClock.setVisibility(v);
        hudStore.setVisibility(v);
        brackets.setVisibility(v);
        ui.removeCallbacks(hudTick);
        if (on) hudTick.run();
        updateWifiBadge();
    }

    private void flash() {
        flashView.setAlpha(0.85f);
        flashView.setVisibility(View.VISIBLE);
        flashView.animate().alpha(0f).setDuration(260).withEndAction(() -> flashView.setVisibility(View.GONE)).start();
    }

    // ------------------------------------------------------------------ log

    void log(String msg) {
        Log.i(TAG, msg);
        String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + msg + "\n";
        ui.post(() -> {
            logText.append(line);
            logView.setText(logText);
            if (currentPage == PAGE_LOG) logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private void status(String s) {
        ui.post(() -> {
            lastStatus = s;
            statusView.setText(s);
        });
    }

    private void copyLog() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("EyeToy Cam log", logText.toString()));
        Toast.makeText(this, "Log copied. Paste it to Claude.", Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ USB setup

    private static boolean isEyeToy(UsbDevice d) {
        return d != null && d.getVendorId() == SONY_VID && (d.getProductId() == 0x0155 || d.getProductId() == 0x0154);
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent.getAction();
            UsbDevice d = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                    : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (ACTION_PERMISSION.equals(a)) {
                permAsking = false;
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    log("Permission granted.");
                    if (d == null) d = findEyeToy(false);
                    UsbDevice dev = d;
                    if (dev != null) worker.execute(() -> openAndStart(dev));
                } else {
                    if (d != null) pending.remove(d.getDeviceName());
                    log("Permission was refused. Tap Connect and choose Allow.");
                }
                askNextPermission();
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)) {
                // another camera plugged in (into the hub) while the app is open
                if (isEyeToy(d) && findCam(d.getDeviceName()) == null && !pending.contains(d.getDeviceName())) {
                    log("EyeToy plugged in.");
                    connect();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                if (d != null && d.getVendorId() == SONY_VID) {
                    pending.remove(d.getDeviceName());
                    final Cam c = findCam(d.getDeviceName());
                    if (c != null) {
                        log(camList().size() > 1 ? "Camera " + c.number() + " unplugged." : "EyeToy unplugged.");
                        worker.execute(() -> stopCam(c));
                    }
                }
            }
        }
    };

    private Cam findCam(String devName) {
        synchronized (cams) {
            for (Cam c : cams) if (c != null && c.devName.equals(devName)) return c;
        }
        return null;
    }

    private UsbDevice findEyeToy(boolean verbose) {
        java.util.List<UsbDevice> all = findEyeToys(verbose);
        return all.isEmpty() ? null : all.get(0);
    }

    /** Every EyeToy on the bus (directly or through a hub), in a stable order. */
    private java.util.List<UsbDevice> findEyeToys(boolean verbose) {
        java.util.List<UsbDevice> out = new java.util.ArrayList<>();
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (verbose) log(String.format("  USB device found: %04x:%04x %s", d.getVendorId(), d.getProductId(),
                    d.getProductName() == null ? "" : d.getProductName()));
            if (isEyeToy(d)) out.add(d);
        }
        java.util.Collections.sort(out, (x, y) -> x.getDeviceName().compareTo(y.getDeviceName()));
        return out;
    }

    /** Starts every EyeToy that isn't running yet, asking for permission one camera at a time. */
    private void connect() {
        log("Looking for EyeToys...");
        if (usb.getDeviceList().isEmpty()) {
            log("No USB devices at all. Check the adapter is plugged in fully, and that the phone isn't in charge-only mode.");
            Toast.makeText(this, "No camera found. Check the adapter.", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<UsbDevice> found = findEyeToys(true);
        if (found.isEmpty()) {
            log("Didn't find an EyeToy (054c:0155) in the list above.");
            Toast.makeText(this, "No EyeToy found.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (found.size() > 1) log(found.size() + " EyeToys found.");
        int started = 0;
        for (UsbDevice d : found) {
            String name = d.getDeviceName();
            if (findCam(name) != null || !pending.add(name)) continue;
            started++;
            if (usb.hasPermission(d)) {
                worker.execute(() -> openAndStart(d));
            } else {
                permQueue.add(d);
            }
        }
        if (started == 0) log(found.size() > 1 ? "All cameras are already running." : "Already streaming (or starting).");
        askNextPermission();
    }

    /** Android shows one permission box at a time, so cameras are asked about in turn. UI thread. */
    private void askNextPermission() {
        if (permAsking) return;
        UsbDevice d = permQueue.poll();
        if (d == null) return;
        permAsking = true;
        log("Asking for permission to use the camera...");
        Intent i = new Intent(ACTION_PERMISSION).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, i, flags));
    }

    /** The frame rate the camera itself should run at right now. */
    private int camFps() {
        return Prefs.MODE_TIMELAPSE.equals(mode) ? 5 : prefs.fps();
    }

    /** Stops and reopens every camera (main one first, so it gets the most USB bandwidth). */
    private void restartCamera() {
        worker.execute(() -> {
            java.util.List<UsbDevice> devs = new java.util.ArrayList<>();
            Cam m = main;
            if (m != null) devs.add(m.dev);
            for (Cam c : camList()) if (c != m) devs.add(c.dev);
            stopAll();
            for (UsbDevice d : devs) {
                pending.add(d.getDeviceName());
                openAndStart(d);
            }
            Cam first = m == null ? null : findCam(m.devName);
            if (first != null && first != main) {
                setMain(first);
                ui.post(this::layoutTiles);
            }
        });
    }

    /** The number this camera had last time, if it can be recognised and that number is free. Else -1. */
    private int rememberedSlot(UsbDevice d) {
        String model = Cam.modelOf(d);
        String id = Cam.stableId(Cam.serialOf(d), model, prefs.b("model_shared_" + model, false)
                || otherCamHasModel(null, model));
        if (id.isEmpty()) return -1;
        int s = prefs.i("slot_" + id, -1);
        if (s < 0 || s >= cams.length) return -1;
        synchronized (cams) { return cams[s] == null ? s : -1; }
    }

    private boolean otherCamHasModel(Cam self, String model) {
        for (Cam o : camList()) if (o != self && o.serial.isEmpty() && o.model.equals(model)) return true;
        return false;
    }

    /**
     * Two serial-less EyeToys reporting the same model can't be told apart, so from then on
     * cameras of that model are named by number (plug them in the same order each time).
     */
    private void noteModels(Cam c) {
        if (!c.serial.isEmpty()) return;
        boolean shared = prefs.b("model_shared_" + c.model, false);
        if (!shared && otherCamHasModel(c, c.model)) {
            shared = true;
            prefs.putB("model_shared_" + c.model, true);
            log("Two cameras report the same model, so they're told apart by number (CAM 1, CAM 2). "
                    + "Plug them in the same order each time to keep their names.");
            for (Cam o : camList()) if (o.serial.isEmpty() && o.model.equals(c.model)) o.modelShared = true;
        }
        c.modelShared = shared;
        Cam m = main;
        if (m != null) cameraKey = m.key();
    }

    private int freeSlot() {
        synchronized (cams) {
            for (int i = 0; i < cams.length; i++) if (cams[i] == null) return i;
        }
        return -1;
    }

    /** Runs on the worker thread. */
    private void openAndStart(UsbDevice d) {
        try {
            if (findCam(d.getDeviceName()) != null) return;
            int slot = rememberedSlot(d);
            if (slot < 0) slot = freeSlot();
            if (slot < 0) {
                log("This app shows up to " + IsoStream.MAX_SLOTS + " cameras at once; this one is left off.");
                return;
            }
            final Cam c = new Cam(slot, d);
            final int n = c.number();
            EyeToyDriver.Logger clog = slot == 0 && camList().isEmpty() ? this::log : m -> log("Cam " + n + ": " + m);
            clog.log("Opening camera...");
            clog.log("Camera ID: " + (c.serial.isEmpty() ? "(none given)" : c.serial)
                    + " · model " + c.model.replace('|', '/')
                    + " · " + d.getManufacturerName() + " / " + d.getProductName() + " · USB " + c.devName);
            int want = camFps();
            boolean ok = false;
            try {
                ok = c.open(usb, want, prefs.b("usb_share", false), clog);
            } catch (Exception e) {
                clog.log("ERROR: " + e.getMessage());
                Log.e(TAG, "open", e);
            }
            if (!ok) {
                c.close();
                return;
            }
            synchronized (cams) { cams[slot] = c; }
            noteModels(c);
            if (!c.stableId().isEmpty()) prefs.putI("slot_" + c.stableId(), slot);
            if (main == null) {
                startedFps = want;
                setMain(c);
            }
            clog.log("USB stream running. Waiting for pictures...");
            streaming = true;
            ui.post(this::layoutTiles);
            c.running = true;
            c.thread = new Thread(() -> frameLoop(c), "frames" + n);
            c.thread.start();
        } finally {
            pending.remove(d.getDeviceName());
        }
    }

    // ------------------------------------------------------------------ frames

    private static Bitmap decode(byte[] f, int sample) {
        try {
            if (sample <= 1) return BitmapFactory.decodeByteArray(f, 0, f.length);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(f, 0, f.length, o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** One per camera. Every camera feeds its own picture and, when set, its own video; the main one also sees waves and drives the combined video. */
    private void frameLoop(Cam c) {
        long lastStatus = 0, started = System.currentTimeMillis(), lastPictureAt = 0;
        int lastShown = 0;
        boolean warnedNoData = false;
        String tag = "Cam " + c.number() + ": ";
        while (c.running) {
            byte[] f = IsoStream.nativeGetFrame(c.slot);
            long now = System.currentTimeMillis();
            if (f != null) {
                boolean isMain = c == main;
                // side cameras are shown small, so half size is plenty and decodes faster
                int sample = isMain || recordingSides || camList().size() < 2 ? 1 : 2;
                Bitmap bmp = decode(f, sample);
                byte[] used = f;
                if (bmp == null && JpegFix.looksLikeJpeg(f)) {
                    byte[] fixed = JpegFix.addHuffmanTables(f);
                    if (fixed != f) {
                        bmp = decode(fixed, sample);
                        used = fixed;
                    }
                }
                if (bmp != null) {
                    lastPictureAt = now;
                    c.framesShown++;
                    c.lastJpeg = used;
                    c.lastBmp = bmp;
                    if (!c.live) {
                        c.live = true;
                        if (restarts.remove(c.devName) != null) log(tag + "Picture is back.");
                        if (resumeAfterRestart && c == main) {
                            resumeAfterRestart = false;
                            final boolean snd = resumeWithSound;
                            log("Carrying on with the " + (Prefs.MODE_TIMELAPSE.equals(mode) ? "time-lapse" : "recording")
                                    + " in a new file.");
                            worker.execute(() -> startRecording(snd));
                        }
                        log((camList().size() > 1 ? tag : "") + "First picture received! " + bmp.getWidth() + "x" + bmp.getHeight()
                                + (used != f ? " (needed Huffman tables added)" : ""));
                        ui.post(() -> {
                            onCameraLive();
                            layoutTiles();
                        });
                    }
                    if (isMain) {
                        framesShown++;
                        Recorder rec = recorder;
                        if (rec != null && rec.isRunning()) {
                            boolean due = true;
                            if (rec.isTimelapse()) {
                                long every = TL_SECONDS[tlIdx()] * 1000L;
                                due = now - lastTlMs >= every;
                                if (due) lastTlMs = now;
                            }
                            if (due) {
                                rec.drawFrame(bmp);
                                Recorder combo = comboRec;
                                if (combo != null && combo.isRunning()) drawCombo(combo);
                            }
                        }
                        if (prefs.b("wave", true) && !saveOverlay.isShowing() && !countingDown) detectWave(bmp, now);
                    } else {
                        Recorder sr = sideRecs[c.slot];
                        if (sr != null && sr.isRunning()) {
                            if (!sr.isTimelapse()) sr.drawFrame(bmp);
                            else if (now - c.lastTlMs >= TL_SECONDS[tlIdx()] * 1000L) {
                                c.lastTlMs = now;
                                sr.drawFrame(bmp);
                            }
                        }
                    }
                    final Bitmap show = Effects.render(bmp, look.effect, now);
                    ui.post(() -> {
                        if (c.view != null) c.view.setImageBitmap(show);
                    });
                } else {
                    c.framesBad++;
                    if (c == main) framesBad++;
                    if (c.framesBad <= 3)
                        log(tag + "Frame " + f.length + " bytes couldn't be decoded. Starts: " + JpegFix.hex(f, 24));
                }
            } else {
                try { Thread.sleep(10); } catch (InterruptedException ignored) { }
            }

            if (now - lastStatus >= 1000) {
                long[] s = IsoStream.nativeStats(c.slot);
                final int fps = c.framesShown - lastShown;
                lastShown = c.framesShown;
                lastStatus = now;
                c.liveFps = fps;
                if (c == main) statusTick(fps, s);
                ui.post(() -> {
                    if (c.label != null) c.label.setText(tileText(c, c == main));
                });
                if (!warnedNoData && now - started > 5000 && c.framesShown == 0) {
                    warnedNoData = true;
                    log(String.format(Locale.US, tag + "No picture after 5s. urbs %d, packets %d, data packets %d, bytes %d, frames %d, dropped %d, pkt errors %d, reap errors %d, submit errors %d, last errno %d",
                            s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7], s[8], s[9]));
                    log(IsoStream.nativeDebug(c.slot));
                    log("Open the Log tab, tap Copy log and send it to Claude.");
                }
                if (!IsoStream.nativeIsRunning(c.slot)) {
                    restartCam(c, tag + "USB stream stopped by itself (errno " + s[9] + ").");
                    break;
                }
                if (lastPictureAt > 0 && now - lastPictureAt > STALL_MS) {
                    restartCam(c, tag + "No picture for 5 seconds although the camera is still plugged in.");
                    break;
                }
            }
        }
    }

    /**
     * Stops a camera that stopped sending and, if it's still plugged in, starts it again
     * a moment later (up to MAX_RESTARTS times in a row). Unplugged cameras come back
     * through the USB "attached" message when they're plugged in again.
     */
    private void restartCam(Cam c, String why) {
        log(why);
        final UsbDevice d = c.dev;
        final String name = c.devName;
        worker.execute(() -> {
            if (c == main && isRecording()) {
                // the recording so far is saved by stopCam; a new file starts once the picture is back
                resumeAfterRestart = true;
                resumeWithSound = mic != null;
            }
            stopCam(c);
            int n = restarts.merge(name, 1, Integer::sum);
            if (n > MAX_RESTARTS) {
                restarts.remove(name);
                if (resumeAfterRestart) log("The recording was saved but couldn't carry on.");
                resumeAfterRestart = false;
                log("Gave up restarting the camera after " + MAX_RESTARTS + " tries. Unplug it and plug it back in.");
                return;
            }
            ui.postDelayed(() -> {
                if (isFinishing() || isDestroyed()) return;
                worker.execute(() -> {
                    if (!usb.getDeviceList().containsKey(name)) resumeAfterRestart = false;   // unplugged: don't surprise later
                    if (findCam(name) != null || !usb.getDeviceList().containsKey(name) || !usb.hasPermission(d)) return;
                    if (!pending.add(name)) return;
                    log("Restarting the camera (try " + n + " of " + MAX_RESTARTS + ")...");
                    openAndStart(d);
                });
            }, 1500);
        });
    }

    private int tlIdx() {
        return Math.max(0, Math.min(TL_SECONDS.length - 1, prefs.i("tl_idx", 2)));
    }

    private int tlStopIdx() {
        return Math.max(0, Math.min(TL_STOP_MIN.length - 1, prefs.i("tl_stop_idx", 0)));
    }

    // ------------------------------------------------------------------ time-lapse screen dimming

    private final Runnable dimNow = () -> setScreenDim(true);

    /** Dims the screen a while after the last touch, but only during a time-lapse with "Dim the screen" on. UI thread. */
    private void updateDim() {
        ui.removeCallbacks(dimNow);
        Recorder r = recorder;
        boolean want = prefs.b("tl_dim", false) && r != null && r.isRunning() && r.isTimelapse();
        if (!want) setScreenDim(false);
        else ui.postDelayed(dimNow, DIM_AFTER_MS);
    }

    private void setScreenDim(boolean dim) {
        if (dim == screenDimmed) return;
        screenDimmed = dim;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = dim ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (screenDimmed || ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
            boolean wasDim = screenDimmed;
            updateDim();
            if (wasDim) {
                setScreenDim(false);
                return true;   // the first touch only wakes the screen, it doesn't press anything
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private void statusTick(int fps, long[] s) {
        final Recorder rec = recorder;
        String recText = null;
        if (rec != null && rec.isRunning()) {
            if (rec.isTimelapse()) {
                long n = rec.framesDrawn();
                long every = TL_SECONDS[tlIdx()] * 1000L;
                long next = Math.max(0, every - (System.currentTimeMillis() - lastTlMs)) / 1000;
                recText = String.format(Locale.US, "TIME-LAPSE · %d frames · %.1f s", n, n / (double) TL_OUT_FPS);
                if (every >= 30_000) recText += String.format(Locale.US, " · next %d:%02d", next / 60, next % 60);
                int stopMin = TL_STOP_MIN[tlStopIdx()];
                if (stopMin > 0 && !tlAutoStopping && rec.elapsedMs() >= stopMin * 60_000L) {
                    tlAutoStopping = true;
                    log("Time-lapse reached its " + TL_STOP_NAMES[tlStopIdx()] + " limit, so it's being saved.");
                    worker.execute(() -> {
                        try { stopRecording(); } finally { tlAutoStopping = false; }
                    });
                }
            } else {
                long sec = rec.elapsedMs() / 1000;
                recText = String.format(Locale.US, "%s%d:%02d", recPart > 1 ? "PART " + recPart + " \u00B7 " : "",
                        sec / 60, sec % 60);
                int splitMin = SPLIT_MIN[prefs.i("split_idx", 0)];
                if (splitMin > 0 && !rotating && rec.elapsedMs() >= splitMin * 60_000L) {
                    rotating = true;
                    worker.execute(this::rotateRecording);
                }
            }
            if (freeBytes() < MIN_FREE_BYTES) {
                log("Storage is almost full, so the recording is being saved and stopped.");
                worker.execute(this::stopRecording);
            }
        }
        final String label = currentLabel();
        final String live = String.format(Locale.US, "%d FPS · %s", fps, label.toUpperCase(Locale.US));
        final String rt = recText;
        ui.post(() -> {
            hudLive = live;
            updateHudMode();
            if (rt != null) recSub.setText(rt);
        });
        status(String.format(Locale.US,
                "Streaming · %d fps · shown %d · bad %d · frames %d · dropped %d · data packets %d · KB %d · pkt err %d",
                fps, framesShown, framesBad, s[4], s[5], s[2], s[3] / 1024, s[6]));
    }

    private static int luma(int px) {
        return (((px >> 16) & 0xff) * 30 + ((px >> 8) & 0xff) * 59 + (px & 0xff) * 11) / 100;
    }

    private void detectWave(Bitmap bmp, long now) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        boolean mirror = look.mirror, flip = look.flip;
        int gsum = 0, gn = 0;
        for (int j = 0; j < 6; j++) {
            for (int i = 0; i < 8; i++) {
                gsum += luma(bmp.getPixel((i * 2 + 1) * (w - 1) / 16, (j * 2 + 1) * (h - 1) / 12));
                gn++;
            }
        }
        int idx = 0;
        for (int j = 0; j < WaveDetector.GY; j++) {
            for (int i = 0; i < WaveDetector.GX; i++) {
                float u = WaveDetector.ZX0 + (i + 0.5f) / WaveDetector.GX * (WaveDetector.ZX1 - WaveDetector.ZX0);
                float v = WaveDetector.ZY0 + (j + 0.5f) / WaveDetector.GY * (WaveDetector.ZY1 - WaveDetector.ZY0);
                // with zoom, the ring covers a smaller part of the camera's picture
                float uu = 0.5f + (u - 0.5f) / look.zoom, vv = 0.5f + (v - 0.5f) / look.zoom;
                int x = (int) ((mirror ? 1f - uu : uu) * (w - 1));
                int y = (int) ((flip ? 1f - vv : vv) * (h - 1));
                zoneBuf[idx++] = luma(bmp.getPixel(x, y));
            }
        }
        boolean trig = wave.update(zoneBuf, gsum / gn, now);
        final float c = wave.charge();
        if (trig || Math.abs(c - lastRingCharge) > 0.02f) {
            lastRingCharge = c;
            ui.post(() -> waveRing.setCharge(c));
        }
        if (trig) ui.post(this::onWaveTrigger);
    }

    // ------------------------------------------------------------------ shutter, wave, countdown

    private boolean isRecording() {
        Recorder r = recorder;
        return r != null && r.isRunning();
    }

    private void onShutterClick() {
        if (countingDown) {
            endCountdown();
            log("Countdown cancelled.");
            return;
        }
        fireShutter();
    }

    /** Runs on the UI thread. */
    private void fireShutter() {
        if (!streaming) {
            log("Connect the camera first.");
            Toast.makeText(this, "Connect the camera first.", Toast.LENGTH_SHORT).show();
            return;
        }
        int t = TIMER_S[prefs.i("timer_idx", 0)];
        if (Prefs.MODE_PHOTO.equals(mode) && t > 0 && !countingDown) {
            log("Photo in " + t + " seconds.");
            startCountdown(t, this::doShutter);
            return;
        }
        doShutter();
    }

    /** Runs on the UI thread. Takes the photo or starts/stops the recording now. */
    private void doShutter() {
        if (Prefs.MODE_PHOTO.equals(mode)) worker.execute(this::takePhoto);
        else toggleRecord();
    }

    private void onWaveTrigger() {
        if (!streaming || countingDown || saveOverlay.isShowing()) return;
        if (isRecording()) {
            log("Wave detected: stopping.");
            fireShutter();
        } else {
            log("Wave detected: starting in 3 seconds.");
            startCountdown(3, this::doShutter);
        }
    }

    private void startCountdown(int seconds, Runnable then) {
        countingDown = true;
        countdownView.setVisibility(View.VISIBLE);
        final int[] n = {seconds};
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (!countingDown || !streaming) {
                    endCountdown();
                    return;
                }
                if (n[0] > 0) {
                    countdownView.setText(String.valueOf(n[0]--));
                    ui.postDelayed(this, 1000);
                } else {
                    endCountdown();
                    then.run();
                }
            }
        });
    }

    private void endCountdown() {
        countingDown = false;
        countdownView.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------------ photos

    private String currentLabel() {
        Cam m = main;
        return m != null ? camName(m) : prefs.s("label_" + cameraKey, "EyeToy");
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    /** Takes a photo from every running camera at the same moment (just the main one when it's alone). */
    private void takePhoto() {
        // grab every camera's newest picture first, so they're all from the same instant
        java.util.List<Cam> list = camList();
        java.util.List<Cam> shot = new java.util.ArrayList<>();
        java.util.List<byte[]> jpgs = new java.util.ArrayList<>();
        Cam m = main;
        byte[] mj = m == null ? null : m.lastJpeg;
        if (mj != null) { shot.add(m); jpgs.add(mj); }
        for (Cam c : list) {
            byte[] j = c.lastJpeg;
            if (c != m && j != null) { shot.add(c); jpgs.add(j); }
        }
        if (shot.isEmpty()) {
            log("No picture yet.");
            return;
        }
        boolean multi = list.size() > 1;
        String when = stamp();
        ui.post(() -> {
            flash();
            saveOverlay.showSaving(shot.size() > 1 ? "Saving " + shot.size() + " photos..." : "Saving data...",
                    "Do not unplug the EyeToy.");
        });
        int saved = 0;
        String fail = null;
        for (int i = 0; i < shot.size(); i++) {
            Cam c = shot.get(i);
            try {
                savePhoto(jpgs.get(i), camName(c), c.sensorName,
                        Metadata.baseName(camName(c), when) + (multi ? "_cam" + c.number() : ""),
                        c == m);
                saved++;
            } catch (Exception e) {
                log((multi ? "Cam " + c.number() + ": " : "") + "Saving failed: " + e.getMessage());
                fail = String.valueOf(e.getMessage());
            }
        }
        if (saved > 0) ui.post(() -> saveOverlay.showDone("Pictures / EyeToyCam"));
        else {
            final String f = fail;
            ui.post(() -> saveOverlay.showFail(f));
        }
    }

    private void savePhoto(byte[] jpg, String label, String sensor, String base, boolean isMain) throws Exception {
        Bitmap src = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (src == null) throw new Exception("couldn't read the picture");
        Bitmap out = look.apply(src);

        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, base + ".jpg");
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/EyeToyCam");
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri u = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new Exception("couldn't create the file");
        try (OutputStream os = cr.openOutputStream(u)) {
            if (os == null) throw new Exception("couldn't open the file");
            out.compress(Bitmap.CompressFormat.JPEG, 95, os);
        }
        try (ParcelFileDescriptor pfd = cr.openFileDescriptor(u, "rw")) {
            Metadata.writePhotoExif(pfd.getFileDescriptor(), label, sensor, out.getWidth(), out.getHeight(),
                    "EyeToy Cam");
        } catch (Exception e) {
            log("Photo saved, but the camera info couldn't be added: " + e.getMessage());
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Images.Media.IS_PENDING, 0);
        cr.update(u, done, null, null);
        log("Saved photo to Pictures/EyeToyCam/" + base + ".jpg");
        if (isMain) setLast(u, false);
    }

    // ------------------------------------------------------------------ recording

    private long freeBytes() {
        try {
            return new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    /** Runs on the UI thread. */
    private void toggleRecord() {
        if (isRecording() || rotating) {
            worker.execute(this::stopRecording);
            return;
        }
        if (!streaming) {
            log("Connect the camera first, then tap the shutter.");
            return;
        }
        final boolean tl = Prefs.MODE_TIMELAPSE.equals(mode);
        final boolean wantSound = !tl && prefs.b("sound", true);
        pendingSound = wantSound;
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        if (wantSound && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            log("Asking for microphone permission (for sound)...");
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        // lets the "recording" notice show; recording works without it
        if (Build.VERSION.SDK_INT >= 33 && !prefs.b("asked_notif", false)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.putB("asked_notif", true);
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 1);
            return;
        }
        worker.execute(() -> startRecording(wantSound));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 2) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                log("No microphone permission, so the Wi-Fi webcam sends no sound.");
            return;
        }
        if (requestCode != 1) return;
        final boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (pendingSound && !mic) log("No microphone permission, so recording without sound.");
        final boolean snd = pendingSound && mic;
        if (streaming) worker.execute(() -> startRecording(snd));
    }

    /** Runs on the worker thread. */
    private void startRecording(boolean withSound) {
        if (!streaming || isRecording()) return;
        if (freeBytes() < MIN_FREE_BYTES) {
            log("Not enough free storage to record.");
            ui.post(() -> Toast.makeText(this, "Not enough free storage.", Toast.LENGTH_LONG).show());
            return;
        }
        recPart = 1;
        MicSource m = null;
        if (withSound && !Prefs.MODE_TIMELAPSE.equals(mode)) {
            m = new MicSource(this::log);
            try {
                m.start(this);
            } catch (Exception e) {
                log("Recording without sound: " + e.getMessage());
                m = null;
            }
        }
        mic = m;
        if (!openSet()) {
            if (m != null) m.stop();
            mic = null;
            return;
        }
        RecordService.start(this);
        startLedBlink();
        final boolean tl = recorder.isTimelapse();
        ui.post(() -> {
            recSub.setText(tl ? "TIME-LAPSE" : "0:00");
            updateRecUi(true);
        });
    }

    private String labelOf(Cam c) {
        return camName(c);
    }

    /** The camera's name: saved under its key, else under its number (how older versions saved it), else "EyeToy". */
    private String camName(Cam c) {
        String n = prefs.s("label_" + c.key(), "");
        if (n.isEmpty()) n = prefs.s("label_" + c.slotKey(), "");
        return n.isEmpty() ? "EyeToy" : n;
    }

    /**
     * Opens every file of one recording part: the main camera's, and with several cameras
     * (depending on Settings > Cameras) one per other camera and the combined one.
     * Sets {@link #recorder} last, so the recording only counts as running once all are open.
     */
    private boolean openSet() {
        Cam m = main;
        if (m == null) return false;
        java.util.List<Cam> list = camList();
        boolean multi = list.size() > 1;
        boolean all = multi && prefs.b("rec_all", true);
        int combo = multi ? prefs.i("rec_combo", 0) : 0;
        String when = stamp();
        lastTlMs = 0;
        Recorder r = openRecorder(m, when, all ? "_cam" + m.number() : "", 640, 480, labelOf(m), m.sensorName);
        if (r == null) return false;
        if (all) {
            for (Cam c : list) {
                if (c == m) continue;
                c.lastTlMs = 0;
                Recorder sr = openRecorder(c, when, "_cam" + c.number(), 640, 480, labelOf(c), c.sensorName);
                if (sr == null) log("Cam " + c.number() + ": its own video couldn't start; the others carry on.");
                sideRecs[c.slot] = sr;
            }
        }
        if (combo > 0) {
            java.util.List<Cam> order = new java.util.ArrayList<>();
            order.add(m);
            for (Cam c : list) if (c != m) order.add(c);
            boolean pip = combo == 2;
            int n = order.size();
            int w = pip ? 640 : 1280, h = pip ? 480 : (n <= 2 ? 480 : 960);
            comboCams = order.toArray(new Cam[0]);
            comboPip = pip;
            comboRec = openRecorder(null, when, pip ? "_pip" : "_grid", w, h, labelOf(m), m.sensorName);
            if (comboRec == null) log("The combined video couldn't start; the camera videos carry on.");
        }
        recordingSides = all || combo > 0;
        recorder = r;
        return true;
    }

    /** Opens one video file and starts it recording. c is null for the combined video. Returns null (and logs why) if it can't. */
    private Recorder openRecorder(Cam c, String when, String suffix, int w, int h, String label, String sensor) {
        boolean tl = Prefs.MODE_TIMELAPSE.equals(mode);
        String base = Metadata.baseName(c == null ? "EyeToy" : label, when) + suffix;
        int fps = tl ? TL_OUT_FPS : prefs.fps();
        String desc = c == null
                ? "Sony EyeToy (PS2) USB cameras - " + comboCams.length + " cameras in one " + (comboPip ? "picture-in-picture" : "grid")
                        + " video, " + w + "x" + h + ", " + fps + " fps"
                : Metadata.description(label, sensor, 640, 480, fps, tl);
        Recorder r = new Recorder(c == null ? this::log : msg -> log(camList().size() > 1 ? "Cam " + c.number() + ": " + msg : msg));
        try {
            r.start(this, w, h, fps, mic, look, base, desc, tl, TL_OUT_FPS,
                    prefs.b("hud_video", false), label);
            return r;
        } catch (Exception e) {
            log("Couldn't start recording " + base + ": " + e.getMessage());
            Log.e(TAG, "startRecording", e);
            r.stop();
            return null;
        }
    }

    /** Draws the combined video's next frame from every camera's newest picture. Main camera's frame thread. */
    private void drawCombo(Recorder combo) {
        Cam[] cc = comboCams;
        android.graphics.Bitmap[] b = new android.graphics.Bitmap[cc.length];
        String[] labels = new String[cc.length];
        for (int i = 0; i < cc.length; i++) {
            Cam c = cc[i];
            b[i] = c.running ? c.lastBmp : null;
            labels[i] = "CAM " + c.number() + " \u00B7 " + labelOf(c).toUpperCase(Locale.US);
        }
        combo.drawComposite(b, labels, comboPip);
    }

    /** Takes every running file of the recording out of play (main last) and returns them. */
    private java.util.List<Recorder> takeAll() {
        java.util.List<Recorder> out = new java.util.ArrayList<>();
        Recorder r = recorder;
        recorder = null;
        for (int i = 0; i < sideRecs.length; i++) {
            if (sideRecs[i] != null) out.add(sideRecs[i]);
            sideRecs[i] = null;
        }
        if (comboRec != null) out.add(comboRec);
        comboRec = null;
        recordingSides = false;
        if (r != null) out.add(0, r);
        return out;
    }

    /** Finishes the files; returns how many were saved. The main one (first) becomes the thumbnail. */
    private int finishAll(java.util.List<Recorder> recs) {
        int saved = 0;
        for (Recorder r : recs) {
            r.stop();
            if (r.savedUri() != null) saved++;
        }
        if (!recs.isEmpty() && recs.get(0).savedUri() != null) setLast(recs.get(0).savedUri(), true);
        return saved;
    }

    /** Runs on the worker thread. Finishes this part and carries straight on into new files. */
    private void rotateRecording() {
        try {
            if (!isRecording()) return;
            finishAll(takeAll());
            boolean next = streaming && freeBytes() >= MIN_FREE_BYTES && openSet();
            if (!next) {
                log("Couldn't carry on into a new file, so the recording has ended.");
                stopMic();
                stopLedBlink();
                RecordService.stop(this);
                ui.post(() -> {
                    updateRecUi(false);
                    saveOverlay.showDone("Movies / EyeToyCam");
                });
                return;
            }
            recPart++;
        } finally {
            rotating = false;
        }
    }

    private void stopMic() {
        MicSource m = mic;
        mic = null;
        if (m != null) m.stop();
    }

    /** Runs on the worker thread. */
    private void stopRecording() {
        java.util.List<Recorder> recs = takeAll();
        if (recs.isEmpty()) {
            stopMic();
            return;
        }
        stopLedBlink();
        final int files = recs.size();
        ui.post(() -> {
            saveOverlay.showSaving(files > 1 ? "Saving " + files + " videos..." : "Saving data...", "Do not unplug the EyeToy.");
            updateRecUi(false);
        });
        int saved = finishAll(recs);
        stopMic();
        RecordService.stop(this);
        final int n = saved;
        ui.post(() -> {
            if (n > 0) saveOverlay.showDone("Movies / EyeToyCam");
            else saveOverlay.showFail("The recording had no pictures.");
        });
    }

    /** Runs on the worker thread. Stops just one other camera's video (that camera went away). */
    private void stopSideRecording(Cam c) {
        Recorder r = sideRecs[c.slot];
        sideRecs[c.slot] = null;
        if (r != null) r.stop();
    }

    // ------------------------------------------------------------------ last photo / video

    /** Remembers the newest saved photo or video and shows its thumbnail. Any thread. */
    private void setLast(Uri u, boolean video) {
        lastUri = u;
        lastIsVideo = video;
        prefs.putS("last_uri", u.toString());
        prefs.putB("last_video", video);
        loadThumb(u);
    }

    /** Builds the thumbnail (do this off the UI thread) and puts it on screen. */
    private void loadThumb(Uri u) {
        Bitmap b = null;
        try {
            b = getContentResolver().loadThumbnail(u, new Size(200, 200), null);
        } catch (Exception ignored) { }
        final Bitmap bb = b;
        ui.post(() -> {
            lastThumb = bb;
            if (thumb != null) thumb.setImageBitmap(bb);
        });
    }

    /** After the gallery (or another app) deleted the newest file, show the newest one left. Worker thread. */
    private void refreshLast() {
        Uri u = lastUri;
        java.util.List<GalleryActivity.Item> items = GalleryActivity.query(getContentResolver());
        GalleryActivity.Item newest = items.isEmpty() ? null : items.get(0);
        if (newest == null) {
            if (u == null) return;
            lastUri = null;
            prefs.putS("last_uri", "");
            ui.post(() -> {
                lastThumb = null;
                if (thumb != null) thumb.setImageBitmap(null);
            });
        } else if (u == null || !newest.uri.equals(u)) {
            setLast(newest.uri, newest.video);
        }
    }

    // ------------------------------------------------------------------ camera light

    private void startLedBlink() {
        final Cam m = main;
        final EyeToyDriver d = m == null ? null : m.driver;
        if (d == null || !prefs.b("blink_led", false) || ledBlinking) return;
        ledBlinking = true;
        ledThread = new Thread(() -> {
            boolean on = false;
            while (ledBlinking) {
                on = !on;
                if (!d.setLed(on)) break;
                try { Thread.sleep(600); } catch (InterruptedException e) { break; }
            }
            d.setLed(true);
        }, "led");
        ledThread.start();
    }

    private void stopLedBlink() {
        ledBlinking = false;
        Thread t = ledThread;
        ledThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1500); } catch (InterruptedException ignored) { }
        }
    }

    // ------------------------------------------------------------------ teardown

    /** Stops one camera; if it was the main one, the next camera takes over. Worker thread. */
    private void stopCam(Cam c) {
        if (c == main) {
            stopRecording();
            stopLedBlink();
        }
        c.running = false;
        c.lastBmp = null;
        if (c != main) stopSideRecording(c);
        if (c.thread != null && c.thread != Thread.currentThread()) {
            try { c.thread.join(1000); } catch (InterruptedException ignored) { }
        }
        c.thread = null;
        c.close();
        synchronized (cams) {
            if (cams[c.slot] == c) cams[c.slot] = null;
        }
        java.util.List<Cam> left = camList();
        if (c == main) {
            setMain(left.isEmpty() ? null : left.get(0));
            if (!left.isEmpty()) log("Camera " + left.get(0).number() + " is now the main camera.");
        }
        if (left.isEmpty()) {
            boolean was = streaming;
            streaming = false;
            if (was) log("Stopped.");
            status("Not connected");
            ui.post(this::onCameraGone);
        } else {
            ui.post(() -> {
                layoutTiles();
                if (currentPage == PAGE_SETTINGS) fillSettings();
            });
        }
    }

    // ------------------------------------------------------------------ photo hotkeys

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean vol = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN;
        boolean photoKey = keyCode == KeyEvent.KEYCODE_CAMERA || keyCode == KeyEvent.KEYCODE_SPACE
                || keyCode == KeyEvent.KEYCODE_P || (vol && streaming && prefs.b("vol_photo", false));
        if (!photoKey) return super.onKeyDown(keyCode, event);
        if (event.getRepeatCount() == 0) hotkeyPhoto();
        return true;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        boolean vol = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN;
        if (vol && streaming && prefs.b("vol_photo", false)) return true;   // no volume change or beep
        return super.onKeyUp(keyCode, event);
    }

    /** A still photo right now, in any mode (also while recording a video). UI thread. */
    private void hotkeyPhoto() {
        if (!streaming) {
            Toast.makeText(this, "Connect the camera first.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (saveOverlay.isShowing()) return;
        log("Photo (hotkey).");
        worker.execute(this::takePhoto);
    }

    // ------------------------------------------------------------------ setup check

    /** Says whether the phone can use USB cameras and whether an EyeToy is plugged in. UI thread. */
    private void setupCheck(boolean firstRun) {
        if (isFinishing() || isDestroyed()) return;
        prefs.putB("setup_checked", true);
        String title, msg;
        boolean usbHost = getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST);
        java.util.List<UsbDevice> found = findEyeToys(false);
        if (firstRun && !streaming && (!pending.isEmpty() || permAsking || !camList().isEmpty())) {
            // the camera is already being connected (it was plugged in when the app opened): don't interrupt
            log("Setup check skipped: the camera is connecting.");
            return;
        }
        if (streaming) {
            log("Setup check: camera working.");
            if (!firstRun) Toast.makeText(this, "Setup check passed: the EyeToy is working.", Toast.LENGTH_SHORT).show();
            return;
        } else if (!usbHost) {
            title = "This phone can't use USB cameras";
            msg = "Android says this phone has no USB host (OTG) support, which the EyeToy needs. "
                    + "Some phones have an OTG switch in Settings; turn it on and try again.";
        } else if (found.isEmpty()) {
            title = "No EyeToy found";
            msg = "Plug the EyeToy into the phone with a USB OTG adapter (USB-C or micro-USB to USB-A).\n\n"
                    + "\u2022 It must be the PS2 EyeToy (USB ID 054c:0155).\n"
                    + "\u2022 Some phones need \"OTG\" switched on in Settings.\n"
                    + "\u2022 When Android asks, allow EyeToy Cam to use the camera.\n\n"
                    + "The app picks the camera up by itself when it's plugged in.";
        } else if (!usb.hasPermission(found.get(0))) {
            title = "EyeToy found";
            msg = "The EyeToy is plugged in. Tap Connect and choose Allow so the app can use it.";
        } else {
            title = "EyeToy found";
            msg = "The EyeToy is plugged in and allowed. Tap Connect to start the picture.";
        }
        log("Setup check: " + title + ".");
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setMessage(msg).setPositiveButton("OK", null).show();
    }

    // ------------------------------------------------------------------ Wi-Fi webcam

    /** Turns the Wi-Fi webcam on or off. UI thread. */
    private void setWifiOn(boolean on) {
        if (on == wifi.isRunning()) {
            fillSettingsIfShown();
            return;
        }
        if (on) {
            if (WifiServer.ipAddress() == null) {
                Toast.makeText(this, "Join a Wi-Fi network first (the PC must be on the same one).", Toast.LENGTH_LONG).show();
                log("Wi-Fi webcam: the phone isn't on a Wi-Fi network.");
                fillSettingsIfShown();
                return;
            }
            boolean snd = prefs.b("wifi_sound", true);
            if (!wifi.start(snd)) {
                Toast.makeText(this, "Couldn't start the Wi-Fi webcam. See the Log tab.", Toast.LENGTH_LONG).show();
                fillSettingsIfShown();
                return;
            }
            RecordService.setWifi(this, true);
            if (snd) askMicForWifi();
            String url = wifi.baseUrl();
            if (url != null) log("On the PC, open " + url + " in a browser, or in OBS add a Browser source with "
                    + url + "/view and a Media source with " + url + "/audio.");
            if (!streaming) log("Wi-Fi webcam is on but no camera is connected yet.");
            wifiTick.run();
        } else {
            ui.removeCallbacks(wifiTick);
            wifi.stop();
            RecordService.setWifi(this, false);
        }
        updateWifiBadge();
        fillSettingsIfShown();
    }

    private void fillSettingsIfShown() {
        if (currentPage == PAGE_SETTINGS) ui.post(this::fillSettings);
    }

    private void askMicForWifi() {
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            log("Asking for microphone permission (for Wi-Fi sound)...");
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33 && !prefs.b("asked_notif", false)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.putB("asked_notif", true);
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 2);
    }

    /** Keeps the on-screen address and viewer count up to date while streaming. */
    private final Runnable wifiTick = new Runnable() {
        @Override
        public void run() {
            updateWifiBadge();
            ui.removeCallbacks(this);
            if (wifi.isRunning()) ui.postDelayed(this, 2000);
        }
    };

    private void updateWifiBadge() {
        if (wifiBadge == null) return;
        if (!wifi.isRunning()) {
            wifiBadge.setText("WI-FI OFF");
            wifiBadge.setTextColor(Ps2Ui.HUD_DIM);
            wifiBadge.setBackground(Ps2Ui.panel(this, 0x66000000, 0x66FFFFFF, 12));
            wifiBadge.setVisibility(streaming && prefs.b("hud_screen", true) ? View.VISIBLE : View.GONE);
            return;
        }
        String url = wifi.baseUrl();
        int v = wifi.videoViewers();
        String who = v == 0 ? "waiting for PC" : v == 1 ? "1 watching" : v + " watching";
        wifiBadge.setText("WI-FI ON · " + who + "\n" + (url == null ? "no Wi-Fi network" : url.replace("http://", "")));
        wifiBadge.setTextColor(Ps2Ui.HUD);
        wifiBadge.setBackground(Ps2Ui.panel(this, 0xAA0B3D2A, 0xFF3DDC84, 12));
        wifiBadge.setVisibility(View.VISIBLE);
    }

    /** Plain-English instructions with this phone's real addresses. */
    private String wifiHelp() {
        String url = wifi.isRunning() ? wifi.baseUrl() : null;
        String base = url != null ? url : "http://<phone address>:" + WifiServer.PORT;
        StringBuilder sb = new StringBuilder();
        if (url == null) sb.append("Turn it on to see this phone's address. The PC must be on the same Wi-Fi.\n\n");
        sb.append("Quick check: open ").append(base).append(" in a web browser on the PC.\n\n");
        sb.append("OBS picture: Sources + > Browser. URL ").append(base).append("/view, width 640, height 480.\n");
        java.util.List<Cam> list = camList();
        if (list.size() > 1) {
            for (Cam c : list) sb.append("  CAM ").append(c.number()).append(": ").append(base).append("/view").append(c.number()).append("\n");
            sb.append("  (/view on its own follows the main camera.)\n");
        }
        sb.append("\nOBS sound: Sources + > Media Source. Untick Local File, Input ").append(base)
                .append("/audio, set Network Buffering to 0 MB.\n\n");
        sb.append("Or skip the setup: download ").append(base).append("/obs.json on the PC, then in OBS choose "
                + "Scene Collection > Import, pick that file, and Scene Collection > EyeToy Cam (phone).\n\n");
        sb.append("The picture is the camera's own, so Mirror, Flip, Zoom and FX aren't applied to it. Keep the app open on the Camera tab while streaming.");
        return sb.toString();
    }

    /** Safe to call any time, from the worker thread. */
    private void stopAll() {
        stopRecording();
        stopLedBlink();
        boolean was = streaming;
        // side cameras first, so the main one is never handed over on the way out
        java.util.List<Cam> list = camList();
        Cam m = main;
        for (Cam c : list) if (c != m) stopCam(c);
        if (m != null) stopCam(m);
        streaming = false;
        if (was && list.isEmpty()) log("Stopped.");
        status("Not connected");
        ui.post(this::onCameraGone);
    }
}
