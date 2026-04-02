package com.pranav.screenreader;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.app.Activity;
import android.content.pm.ServiceInfo;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.function.Consumer;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Locale;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

/**
 * Foreground service that:
 *   - Shows a floating overlay button on top of all apps
 *   - Captures the screen via MediaProjection
 *   - Runs ML Kit OCR on captured screenshots
 *   - Reads results aloud via TTS
 *
 * Two modes:
 *   MANUAL  — tap the button to capture + read once
 *   AUTO    — continuously monitors the screen; when content changes,
 *             automatically reads the new content aloud
 */
public class ScreenCaptureService extends Service implements TextToSpeech.OnInitListener {

    private static final String TAG = "Service";

    private static final String CHANNEL_ID = "screen_reader_channel";
    private static final int NOTIFICATION_ID = 1001;

    /** How often to check for screen changes in auto mode (ms). */
    private static final long AUTO_SCAN_INTERVAL_MS = 3000;

    /** Minimum gap between auto-reads so TTS can finish (ms). */
    private static final long AUTO_MIN_READ_GAP_MS = 5000;

    // ── Modes ───────────────────────────────────────────────────

    public enum Mode { MANUAL, AUTO }

    private static boolean sRunning = false;
    private static Mode sCurrentMode = Mode.MANUAL;

    public static boolean isRunning() { return sRunning; }
    public static Mode getCurrentMode() { return sCurrentMode; }

    // ── UI ──────────────────────────────────────────────────────

    private WindowManager windowManager;
    private View floatingView;
    private ImageView btnRead;
    private TextView tvModeLabel;
    private View micFloatingView;
    private ImageView btnMic;

    // ── Speech recognition ──────────────────────────────────────

    private SpeechRecognizer speechRecognizer;
    private boolean isRecording = false;

    // ── Screen capture ──────────────────────────────────────────

    private MediaProjection mediaProjection;
    private int pendingResultCode = Activity.RESULT_CANCELED;
    private Intent pendingProjectionData = null;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private int screenWidth, screenHeight, screenDensity, statusBarHeight;

    // ── OCR + TTS ───────────────────────────────────────────────

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private TextRecognizer textRecognizer;
    private long ttsSpeakStartMs = 0;
    private int ttsSpeakWordCount = 0;

    // ── State ───────────────────────────────────────────────────

    private Handler mainHandler;
    private boolean isProcessing = false;
    private boolean isSpeaking = false;

    // ── Auto mode ───────────────────────────────────────────────

    private ScreenChangeDetector changeDetector;
    private final Runnable autoScanRunnable = this::autoScanTick;
    private boolean autoScanScheduled = false;
    private int autoScanCount = 0;
    private int autoChangeCount = 0;
    private int autoReadCount = 0;

    // ═════════════════════════════════════════════════════════════
    //  LIFECYCLE
    // ═════════════════════════════════════════════════════════════

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        AppLogger.lifecycle(TAG, "onCreate");

        mainHandler = new Handler(Looper.getMainLooper());
        changeDetector = new ScreenChangeDetector();

        // Init TTS
        AppLogger.d(TAG, "Initializing TextToSpeech engine...");
        tts = new TextToSpeech(this, this);

        // Init ML Kit
        AppLogger.d(TAG, "Initializing ML Kit TextRecognizer...");
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        AppLogger.d(TAG, "ML Kit TextRecognizer initialized (bundled model)");

        // Screen metrics
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        screenDensity = metrics.densityDpi;
        AppLogger.i(TAG, "Screen: %dx%d @ %d dpi", screenWidth, screenHeight, screenDensity);

        // Status bar height — we'll crop this out of every capture
        int sbResId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        statusBarHeight = sbResId > 0 ? getResources().getDimensionPixelSize(sbResId) : 0;
        AppLogger.i(TAG, "Status bar height: %d px (will be excluded from OCR)", statusBarHeight);

        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            AppLogger.w(TAG, "onStartCommand: null intent, ignoring");
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        AppLogger.lifecycle(TAG, "onStartCommand action=" + action);

        if ("STOP".equals(action)) {
            AppLogger.i(TAG, "STOP action received — shutting down");
            cleanup();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if ("TOGGLE_MODE".equals(action)) {
            toggleMode();
            return START_NOT_STICKY;
        }

        if ("START".equals(action)) {
            createNotificationChannel();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification());
            }
            AppLogger.d(TAG, "Foreground service started with notification (API %d)", Build.VERSION.SDK_INT);

            int resultCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED);
            Intent data = intent.getParcelableExtra("data");
            AppLogger.d(TAG, "MediaProjection resultCode=%d, data=%s", resultCode,
                    data != null ? "present" : "NULL");

            if (resultCode == Activity.RESULT_OK && data != null) {
                // Store credentials — MediaProjection is obtained lazily on first capture
                // so the screen-share privacy indicator doesn't appear until actually needed.
                pendingResultCode = resultCode;
                pendingProjectionData = data;
                AppLogger.i(TAG, "Projection credentials stored — MediaProjection deferred to first use");
                showFloatingButton();
                sRunning = true;
                sCurrentMode = Mode.MANUAL;
                AppLogger.i(TAG, "Service fully started in MANUAL mode (lazy MediaProjection)");
            } else {
                AppLogger.e(TAG, "Invalid resultCode or data — cannot start capture");
                stopSelf();
            }
        }

        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        AppLogger.lifecycle(TAG, "onDestroy");
        cleanup();
        super.onDestroy();
    }

    // ═════════════════════════════════════════════════════════════
    //  MODE MANAGEMENT
    // ═════════════════════════════════════════════════════════════

    private void toggleMode() {
        if (sCurrentMode == Mode.MANUAL) {
            sCurrentMode = Mode.AUTO;
            AppLogger.i(TAG, "═══ Switched to AUTO mode ═══");
            changeDetector.reset();
            autoScanCount = 0;
            autoChangeCount = 0;
            autoReadCount = 0;
            setupVirtualDisplay(); // AUTO needs VD running continuously
            startAutoScan();
        } else {
            sCurrentMode = Mode.MANUAL;
            AppLogger.i(TAG, "═══ Switched to MANUAL mode ═══");
            stopAutoScan();
            tearDownVirtualDisplay(); // MANUAL uses on-demand VD, release now
            changeDetector.reset();
        }
        updateOverlayUI();
        updateNotification();
    }

    // ═════════════════════════════════════════════════════════════
    //  NOTIFICATION
    // ═════════════════════════════════════════════════════════════

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Screen Reader", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Active while Screen Reader overlay is running");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        AppLogger.d(TAG, "Notification channel created");
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPending = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, ScreenCaptureService.class);
        stopIntent.setAction("STOP");
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        String modeText = (sCurrentMode == Mode.AUTO)
                ? "AUTO mode — watching for changes"
                : "MANUAL mode — tap button to read";

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Screen Reader Active")
                .setContentText(modeText)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(openPending)
                .addAction(new Notification.Action.Builder(null, "Stop", stopPending).build())
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIFICATION_ID, buildNotification());
    }

    // ═════════════════════════════════════════════════════════════
    //  VIRTUAL DISPLAY
    // ═════════════════════════════════════════════════════════════

    @SuppressLint("WrongConstant")
    /** Obtains MediaProjection on first call; no-op if already obtained. */
    private boolean ensureMediaProjection() {
        if (mediaProjection != null) return true;
        if (pendingProjectionData == null) {
            AppLogger.e(TAG, "No pending projection data — cannot obtain MediaProjection");
            return false;
        }
        MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        mediaProjection = mgr.getMediaProjection(pendingResultCode, pendingProjectionData);
        if (mediaProjection == null) {
            AppLogger.e(TAG, "getMediaProjection returned null");
            return false;
        }
        mediaProjection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                AppLogger.w(TAG, "MediaProjection stopped externally — shutting down service");
                mainHandler.post(() -> {
                    cleanup();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                });
            }
        }, mainHandler);
        AppLogger.i(TAG, "MediaProjection obtained lazily on first use");
        return true;
    }

    private void setupVirtualDisplay() {
        if (!ensureMediaProjection()) {
            AppLogger.e(TAG, "setupVirtualDisplay: MediaProjection unavailable, aborting");
            return;
        }
        AppLogger.d(TAG, "Creating ImageReader %dx%d RGBA_8888, maxImages=2",
                screenWidth, screenHeight);
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2);

        AppLogger.d(TAG, "Creating VirtualDisplay...");
        virtualDisplay = mediaProjection.createVirtualDisplay(
                "ScreenReader",
                screenWidth, screenHeight, screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null, null);
        AppLogger.i(TAG, "VirtualDisplay created successfully");
    }

    private void tearDownVirtualDisplay() {
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
            AppLogger.d(TAG, "VirtualDisplay released (on-demand teardown)");
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
            AppLogger.d(TAG, "ImageReader closed (on-demand teardown)");
        }
    }

    // ═════════════════════════════════════════════════════════════
    //  FLOATING OVERLAY
    // ═════════════════════════════════════════════════════════════

    @SuppressLint("ClickableViewAccessibility")
    private void showFloatingButton() {
        AppLogger.d(TAG, "Inflating floating overlay layout");
        LayoutInflater inflater = LayoutInflater.from(this);
        floatingView = inflater.inflate(R.layout.floating_button, null);
        btnRead = floatingView.findViewById(R.id.btn_read);
        tvModeLabel = floatingView.findViewById(R.id.tv_mode_label);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);

        params.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        params.x = 16;
        params.y = 0;

        // ── Drag + tap + long-press detection ───────────────────
        final int[] lastAction = {0};
        final float[] touchX = {0}, touchY = {0};
        final int[] origX = {0}, origY = {0};
        final long[] downTime = {0};
        final float DRAG_THRESHOLD = 10f;
        final long LONG_PRESS_MS = 600;
        boolean[] didDrag = {false};

        floatingView.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    touchX[0] = event.getRawX();
                    touchY[0] = event.getRawY();
                    origX[0] = params.x;
                    origY[0] = params.y;
                    downTime[0] = System.currentTimeMillis();
                    didDrag[0] = false;
                    lastAction[0] = MotionEvent.ACTION_DOWN;
                    return true;

                case MotionEvent.ACTION_MOVE:
                    float dx = touchX[0] - event.getRawX();
                    float dy = event.getRawY() - touchY[0];
                    if (Math.abs(dx) > DRAG_THRESHOLD || Math.abs(dy) > DRAG_THRESHOLD) {
                        didDrag[0] = true;
                    }
                    params.x = origX[0] + (int) dx;
                    params.y = origY[0] + (int) dy;
                    windowManager.updateViewLayout(floatingView, params);
                    lastAction[0] = MotionEvent.ACTION_MOVE;
                    return true;

                case MotionEvent.ACTION_UP:
                    long elapsed = System.currentTimeMillis() - downTime[0];
                    if (!didDrag[0]) {
                        if (elapsed >= LONG_PRESS_MS) {
                            AppLogger.d(TAG, "Long press detected (%d ms) — toggling mode", elapsed);
                            toggleMode();
                        } else {
                            AppLogger.d(TAG, "Tap detected (%d ms)", elapsed);
                            onReadButtonClicked();
                        }
                    } else {
                        AppLogger.v(TAG, "Drag ended at x=%d y=%d", params.x, params.y);
                    }
                    return true;
            }
            return false;
        });

        windowManager.addView(floatingView, params);
        updateOverlayUI();
        AppLogger.i(TAG, "Floating overlay added to WindowManager");

        showMicButton();
    }

    private void updateOverlayUI() {
        mainHandler.post(() -> {
            if (tvModeLabel == null) return;

            if (sCurrentMode == Mode.AUTO) {
                tvModeLabel.setText("AUTO");
                tvModeLabel.setVisibility(View.VISIBLE);
                tvModeLabel.setBackgroundColor(0xCC4CAF50);
            } else {
                tvModeLabel.setText("TAP");
                tvModeLabel.setVisibility(View.VISIBLE);
                tvModeLabel.setBackgroundColor(0xCC448AFF);
            }
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void showMicButton() {
        AppLogger.d(TAG, "Inflating mic button overlay");
        LayoutInflater inflater = LayoutInflater.from(this);
        micFloatingView = inflater.inflate(R.layout.floating_mic_button, null);
        btnMic = micFloatingView.findViewById(R.id.btn_mic);

        int offsetPx = (int) (72 * getResources().getDisplayMetrics().density);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        params.x = 16;
        params.y = offsetPx;

        final float[] touchX = {0}, touchY = {0};
        final int[] origX = {0}, origY = {0};
        final long[] downTime = {0};
        final float DRAG_THRESHOLD = 10f;
        final boolean[] didDrag = {false};

        micFloatingView.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    touchX[0] = event.getRawX();
                    touchY[0] = event.getRawY();
                    origX[0] = params.x;
                    origY[0] = params.y;
                    downTime[0] = System.currentTimeMillis();
                    didDrag[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = touchX[0] - event.getRawX();
                    float dy = event.getRawY() - touchY[0];
                    if (Math.abs(dx) > DRAG_THRESHOLD || Math.abs(dy) > DRAG_THRESHOLD) {
                        didDrag[0] = true;
                    }
                    params.x = origX[0] + (int) dx;
                    params.y = origY[0] + (int) dy;
                    windowManager.updateViewLayout(micFloatingView, params);
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!didDrag[0]) {
                        if (isRecording) {
                            stopSpeechRecognition();
                        } else {
                            startSpeechRecognition();
                        }
                    }
                    return true;
            }
            return false;
        });

        windowManager.addView(micFloatingView, params);
        AppLogger.i(TAG, "Mic floating button added to WindowManager at y+%dpx", offsetPx);
    }

    private void startSpeechRecognition() {
        if (isRecording) return;
        AppLogger.i(TAG, "Starting speech recognition");

        // Stop TTS if speaking — prevents TTS audio from feeding into the mic
        if (isSpeaking) {
            AppLogger.d(TAG, "Stopping TTS before mic recording starts");
            tts.stop();
            isSpeaking = false;
            isProcessing = false;
            updateButtonState(false);
        }

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(android.os.Bundle params) {
                    AppLogger.d(TAG, "SpeechRecognizer: ready for speech");
                }
                @Override public void onBeginningOfSpeech() {
                    AppLogger.d(TAG, "SpeechRecognizer: speech started");
                }
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {
                    AppLogger.d(TAG, "SpeechRecognizer: end of speech");
                }
                @Override public void onError(int error) {
                    AppLogger.e(TAG, "SpeechRecognizer error code: %d", error);
                    mainHandler.post(() -> {
                        isRecording = false;
                        updateMicButtonState(false);
                        Toast.makeText(ScreenCaptureService.this,
                                "Speech recognition error (" + error + ")", Toast.LENGTH_SHORT).show();
                    });
                }
                @Override public void onResults(android.os.Bundle results) {
                    ArrayList<String> matches =
                            results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (matches != null && !matches.isEmpty()) {
                        String text = matches.get(0);
                        AppLogger.i(TAG, "SpeechRecognizer result: %s", text);
                        mainHandler.post(() -> {
                            isRecording = false;
                            updateMicButtonState(false);
                            copyToClipboard(text);
                        });
                    } else {
                        AppLogger.w(TAG, "SpeechRecognizer: no matches");
                        mainHandler.post(() -> {
                            isRecording = false;
                            updateMicButtonState(false);
                        });
                    }
                }
                @Override public void onPartialResults(android.os.Bundle partialResults) {}
                @Override public void onEvent(int eventType, android.os.Bundle params) {}
            });
        }

        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);

        isRecording = true;
        updateMicButtonState(true);
        speechRecognizer.startListening(intent);
        AppLogger.i(TAG, "SpeechRecognizer listening...");
    }

    private void stopSpeechRecognition() {
        AppLogger.d(TAG, "Stopping speech recognition manually");
        if (speechRecognizer != null) {
            speechRecognizer.stopListening();
        }
        isRecording = false;
        updateMicButtonState(false);
    }

    private void copyToClipboard(String text) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("speech", text));
        Toast.makeText(this, "Copied: " + text, Toast.LENGTH_SHORT).show();
        AppLogger.i(TAG, "Copied to clipboard: %s", text);
    }

    private void updateMicButtonState(boolean recording) {
        mainHandler.post(() -> {
            if (btnMic == null) return;
            if (recording) {
                btnMic.setBackground(getResources().getDrawable(
                        R.drawable.fab_mic_recording_background, null));
                btnMic.setAlpha(0.85f);
            } else {
                btnMic.setBackground(getResources().getDrawable(
                        R.drawable.fab_mic_background, null));
                btnMic.setAlpha(1.0f);
            }
        });
    }

    // ═════════════════════════════════════════════════════════════
    //  MANUAL MODE — TAP TO READ
    // ═════════════════════════════════════════════════════════════

    private void onReadButtonClicked() {
        AppLogger.d(TAG, "Button clicked — mode=%s, isProcessing=%b, isSpeaking=%b",
                sCurrentMode, isProcessing, isSpeaking);

        if (isSpeaking) {
            AppLogger.d(TAG, "TTS is speaking — stopping playback");
            tts.stop();
            isSpeaking = false;
            isProcessing = false;
            updateButtonState(false);
            return;
        }

        if (sCurrentMode == Mode.MANUAL) {
            if (isProcessing) {
                AppLogger.w(TAG, "Already processing, ignoring tap");
                return;
            }
            isProcessing = true;
            updateButtonState(true);
            setupVirtualDisplay(); // create on-demand, torn down after frame is grabbed
            mainHandler.postDelayed(() -> captureAndProcess(false), 200);
        } else {
            // In auto mode, tap toggles scanning
            if (autoScanScheduled) {
                AppLogger.i(TAG, "Auto-scan paused by user tap");
                stopAutoScan();
            } else {
                AppLogger.i(TAG, "Auto-scan resumed by user tap");
                startAutoScan();
            }
        }
    }

    // ═════════════════════════════════════════════════════════════
    //  AUTO MODE — CONTINUOUS MONITORING
    // ═════════════════════════════════════════════════════════════

    private void startAutoScan() {
        if (autoScanScheduled) {
            AppLogger.v(TAG, "Auto-scan already scheduled, skipping");
            return;
        }
        autoScanScheduled = true;
        AppLogger.i(TAG, "Starting auto-scan (interval=%d ms)", AUTO_SCAN_INTERVAL_MS);
        mainHandler.postDelayed(autoScanRunnable, AUTO_SCAN_INTERVAL_MS);
    }

    private void stopAutoScan() {
        autoScanScheduled = false;
        mainHandler.removeCallbacks(autoScanRunnable);
        AppLogger.i(TAG, "Auto-scan stopped. Stats: scans=%d, changes=%d, reads=%d",
                autoScanCount, autoChangeCount, autoReadCount);
    }

    private void autoScanTick() {
        if (!autoScanScheduled || sCurrentMode != Mode.AUTO) {
            AppLogger.d(TAG, "autoScanTick: scan no longer active, bailing out");
            return;
        }

        autoScanCount++;
        AppLogger.v(TAG, "── Auto-scan tick #%d ──", autoScanCount);

        if (isProcessing || isSpeaking || isRecording) {
            AppLogger.d(TAG, "Skipping scan — busy (isProcessing=%b, isSpeaking=%b, isRecording=%b)",
                    isProcessing, isSpeaking, isRecording);
            scheduleNextAutoScan();
            return;
        }

        long sinceLastChange = System.currentTimeMillis() - changeDetector.getLastChangeTimestamp();
        if (changeDetector.getLastChangeTimestamp() > 0 && sinceLastChange < AUTO_MIN_READ_GAP_MS) {
            AppLogger.d(TAG, "Skipping scan — only %d ms since last read (min gap=%d ms)",
                    sinceLastChange, AUTO_MIN_READ_GAP_MS);
            scheduleNextAutoScan();
            return;
        }

        captureAndProcess(true);
    }

    private void scheduleNextAutoScan() {
        if (autoScanScheduled && sCurrentMode == Mode.AUTO) {
            mainHandler.postDelayed(autoScanRunnable, AUTO_SCAN_INTERVAL_MS);
        }
    }

    // ═════════════════════════════════════════════════════════════
    //  SCREEN CAPTURE → OCR → TTS PIPELINE
    // ═════════════════════════════════════════════════════════════

    private void captureAndProcess(boolean isAutoMode) {
        long captureStart = System.currentTimeMillis();
        AppLogger.d(TAG, "captureAndProcess: isAutoMode=%b", isAutoMode);

        if (imageReader == null) {
            AppLogger.e(TAG, "ImageReader is null — cannot capture");
            speak("Screen capture is not available.");
            isProcessing = false;
            updateButtonState(false);
            if (isAutoMode) scheduleNextAutoScan();
            return;
        }

        Image image = imageReader.acquireLatestImage();
        if (image == null) {
            AppLogger.w(TAG, "acquireLatestImage() returned null — no frame available");
            if (!isAutoMode) {
                speak("Could not capture screen. Please try again.");
            }
            isProcessing = false;
            updateButtonState(false);
            if (isAutoMode) scheduleNextAutoScan();
            return;
        }

        try {
            Image.Plane[] planes = image.getPlanes();
            ByteBuffer buffer = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * screenWidth;

            AppLogger.v(TAG, "Image plane: pixelStride=%d, rowStride=%d, rowPadding=%d, bufferSize=%d",
                    pixelStride, rowStride, rowPadding, buffer.remaining());

            int bitmapWidth = screenWidth + rowPadding / pixelStride;
            Bitmap fullBitmap = Bitmap.createBitmap(bitmapWidth, screenHeight, Bitmap.Config.ARGB_8888);
            fullBitmap.copyPixelsFromBuffer(buffer);
            image.close();
            // Bitmap is in memory — VD no longer needed in manual mode
            if (!isAutoMode) tearDownVirtualDisplay();

            Bitmap screenBitmap;
            if (rowPadding > 0) {
                screenBitmap = Bitmap.createBitmap(fullBitmap, 0, 0, screenWidth, screenHeight);
                fullBitmap.recycle();
                AppLogger.v(TAG, "Cropped bitmap from %dx%d to %dx%d",
                        bitmapWidth, screenHeight, screenWidth, screenHeight);
            } else {
                screenBitmap = fullBitmap;
            }

            // Crop out the status bar so its clock/icons are never OCR'd
            if (statusBarHeight > 0 && screenBitmap.getHeight() > statusBarHeight) {
                Bitmap cropped = Bitmap.createBitmap(
                        screenBitmap, 0, statusBarHeight,
                        screenBitmap.getWidth(), screenBitmap.getHeight() - statusBarHeight);
                screenBitmap.recycle();
                screenBitmap = cropped;
                AppLogger.v(TAG, "Cropped status bar (%d px) — OCR area: %dx%d",
                        statusBarHeight, screenBitmap.getWidth(), screenBitmap.getHeight());
            }

            AppLogger.perf(TAG, "screenCapture", captureStart);

            if (isAutoMode) {
                boolean changed = changeDetector.hasScreenChanged(screenBitmap);
                if (!changed) {
                    screenBitmap.recycle();
                    isProcessing = false;
                    scheduleNextAutoScan();
                    return;
                }
                autoChangeCount++;
                AppLogger.i(TAG, "Auto mode: visual change #%d detected, running OCR", autoChangeCount);
            }

            isProcessing = true;
            updateButtonState(true);
            runOCR(screenBitmap, isAutoMode);

        } catch (Exception e) {
            AppLogger.e(TAG, "Error during screen capture", e);
            image.close();
            if (!isAutoMode) speak("Error capturing screen.");
            isProcessing = false;
            updateButtonState(false);
            if (isAutoMode) scheduleNextAutoScan();
        }
    }

    private void runOCR(Bitmap bitmap, boolean isAutoMode) {
        long ocrStart = System.currentTimeMillis();
        AppLogger.d(TAG, "Starting ML Kit OCR on %dx%d bitmap", bitmap.getWidth(), bitmap.getHeight());

        InputImage inputImage = InputImage.fromBitmap(bitmap, 0);

        textRecognizer.process(inputImage)
                .addOnSuccessListener(text -> {
                    bitmap.recycle();
                    String recognized = text.getText().trim();
                    int blockCount = text.getTextBlocks().size();

                    AppLogger.perf(TAG, "ocrProcess", ocrStart);
                    AppLogger.i(TAG, "OCR result: %d blocks, %d chars", blockCount, recognized.length());

                    if (recognized.length() > 0) {
                        AppLogger.d(TAG, "=== RAW OCR TEXT ===\n%s\n=== END RAW ===", recognized);
                    }

                    if (recognized.isEmpty()) {
                        AppLogger.w(TAG, "OCR returned empty text");
                        if (!isAutoMode) speak("No text found on screen.");
                        else {
                            isProcessing = false;
                            updateButtonState(false);
                            scheduleNextAutoScan();
                        }
                        return;
                    }

                    if (isAutoMode) {
                        boolean textChanged = changeDetector.hasTextChanged(recognized);
                        if (!textChanged) {
                            AppLogger.d(TAG, "Auto mode: text not different enough, skipping read");
                            isProcessing = false;
                            updateButtonState(false);
                            scheduleNextAutoScan();
                            return;
                        }
                        autoReadCount++;
                        AppLogger.i(TAG, "Auto mode: reading change #%d aloud (%d chars)",
                                autoReadCount, recognized.length());
                    }

                    cleanTextWithAI(recognized, cleaned -> speak(cleaned, isAutoMode));
                })
                .addOnFailureListener(e -> {
                    bitmap.recycle();
                    AppLogger.e(TAG, "ML Kit OCR failed", e);
                    if (!isAutoMode) speak("Text recognition failed.");
                    else {
                        isProcessing = false;
                        updateButtonState(false);
                        scheduleNextAutoScan();
                    }
                });
    }

    // ═════════════════════════════════════════════════════════════
    //  TEXT-TO-SPEECH
    // ═════════════════════════════════════════════════════════════

    @Override
    public void onInit(int status) {
        if (status == TextToSpeech.SUCCESS) {
            int result = tts.setLanguage(Locale.US);
            ttsReady = (result != TextToSpeech.LANG_MISSING_DATA
                    && result != TextToSpeech.LANG_NOT_SUPPORTED);
            tts.setSpeechRate(0.85f);
            tts.setPitch(0.95f);
            AppLogger.i(TAG, "TTS initialized: ready=%b, language=%s, rate=0.85, pitch=0.95",
                    ttsReady, Locale.US);

            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    AppLogger.d(TAG, "TTS started speaking (id=%s)", utteranceId);
                    isSpeaking = true;
                }

                @Override
                public void onDone(String utteranceId) {
                    long elapsedMs = System.currentTimeMillis() - ttsSpeakStartMs;
                    if (elapsedMs > 0 && ttsSpeakWordCount > 0) {
                        int wpm = (int) (ttsSpeakWordCount / (elapsedMs / 60000.0));
                        AppLogger.i(TAG, "TTS finished: %d words in %.1fs = %d WPM",
                                ttsSpeakWordCount, elapsedMs / 1000.0, wpm);
                    }
                    mainHandler.post(() -> {
                        isSpeaking = false;
                        isProcessing = false;
                        updateButtonState(false);
                        if (sCurrentMode == Mode.AUTO) {
                            AppLogger.d(TAG, "TTS done in auto mode — scheduling next scan");
                            scheduleNextAutoScan();
                        }
                    });
                }

                @Override
                public void onError(String utteranceId) {
                    AppLogger.e(TAG, "TTS error on utterance %s", utteranceId);
                    mainHandler.post(() -> {
                        isSpeaking = false;
                        isProcessing = false;
                        updateButtonState(false);
                        if (sCurrentMode == Mode.AUTO) scheduleNextAutoScan();
                    });
                }
            });
        } else {
            AppLogger.e(TAG, "TTS init FAILED with status=%d", status);
        }
    }

    /**
     * Tries to clean text using Gemini API. Falls back to basic cleaning
     * if no API key is set or the call fails.
     */
    private void cleanTextWithAI(String rawText, Consumer<String> onResult) {
        String apiKey = BuildConfig.GROQ_API_KEY;
        if (apiKey == null || apiKey.isEmpty()) {
            AppLogger.w(TAG, "No Groq API key — using basic text cleaning");
            onResult.accept(cleanTextForSpeech(rawText));
            return;
        }
        new Thread(() -> {
            try {
                String cleaned = callGroq(apiKey, rawText);
                AppLogger.d(TAG, "=== GROQ CLEANED ===\n%s\n=== END ===", cleaned);
                mainHandler.post(() -> onResult.accept(cleaned));
            } catch (Exception e) {
                AppLogger.e(TAG, "Groq call failed (%s) — using basic cleaning", e.getMessage());
                mainHandler.post(() -> onResult.accept(cleanTextForSpeech(rawText)));
            }
        }).start();
    }

    private String callGroq(String apiKey, String rawText) throws Exception {
        String prompt = "Clean the following OCR text for text-to-speech. "
                + "STRICT RULES — do NOT add, invent, or expand any content:\n"
                + "- Only use words already present in the input\n"
                + "- Join words broken across lines (e.g. 'pause/\\nresume' → 'pause or resume')\n"
                + "- Remove UI button labels (START, STOP, TAP, SWITCH MODE) that are not real content\n"
                + "- Fix sentence flow — no period in the middle of a sentence\n"
                + "- Remove symbols that don't read well (arrows, bullets, brackets, slashes)\n"
                + "- Do NOT add filler words, summaries, or anything not in the original\n"
                + "- Return ONLY the cleaned text, nothing else\n\n"
                + "Text:\n" + rawText;

        JSONObject message = new JSONObject()
                .put("role", "user")
                .put("content", prompt);
        JSONObject body = new JSONObject()
                .put("model", "llama-3.1-8b-instant")
                .put("max_tokens", 1024)
                .put("temperature", 0)
                .put("messages", new JSONArray().put(message));

        URL url = new URL("https://api.groq.com/openai/v1/chat/completions");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(12000);
        conn.setDoOutput(true);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes("UTF-8"));
        }

        int code = conn.getResponseCode();
        if (code != 200) {
            throw new Exception("HTTP " + code);
        }

        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }

        // Response: {"choices":[{"message":{"content":"..."}}]}
        return new JSONObject(sb.toString())
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim();
    }

    /**
     * Cleans raw OCR text so TTS sounds natural:
     *  - Strips symbols that are mispronounced (arrows, bullets, brackets, etc.)
     *  - Joins wrapped lines into full sentences
     */
    private String cleanTextForSpeech(String raw) {
        // 1. Replace symbols TTS mispronounces
        String text = raw
                .replace("->", " ").replace("=>", " ").replace("-->", " ")
                .replace("<-", " ").replace("<--", " ")
                .replace(">>", " ").replace("<<", " ")
                .replace("•", " ").replace("·", " ").replace("●", " ")
                .replace("○", " ").replace("■", " ").replace("□", " ")
                .replace("▶", " ").replace("◀", " ").replace("▷", " ")
                .replace("★", " ").replace("☆", " ")
                .replace("✓", " ").replace("✗", " ").replace("✘", " ")
                .replace("×", " ").replace("†", " ").replace("‡", " ")
                .replace("|", " ").replace("\\", " ")
                .replace("[", " ").replace("]", " ")
                .replace("{", " ").replace("}", " ")
                .replace("<", " ").replace(">", " ")
                .replace("_", " ").replace("~", " ").replace("`", " ")
                .replace("#", " ").replace("^", " ").replace("*", " ")
                .replace("@", " at ").replace("/", " ");

        // 2. Smart line joining — each line without trailing punctuation
        //    is joined to the next as part of the same sentence
        String[] lines = text.split("\n");
        StringBuilder sb = new StringBuilder();
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                // blank line = paragraph break — ensure previous sentence ends
                if (sb.length() > 0) {
                    char last = sb.charAt(sb.length() - 1);
                    if (last != '.' && last != '!' && last != '?') {
                        sb.append('.');
                    }
                    sb.append(' ');
                }
                continue;
            }
            if (sb.length() > 0) {
                char last = sb.charAt(sb.length() - 1);
                if (last == '.' || last == '!' || last == '?' || last == ':' || last == ';') {
                    sb.append(' ');           // already ends sentence — just space
                } else {
                    sb.append(". ");          // force sentence boundary between lines
                }
            }
            sb.append(line);
        }

        // 3. Collapse multiple spaces, trim
        String cleaned = sb.toString().replaceAll(" {2,}", " ").trim();

        // 4. Ensure text ends with a period so TTS doesn't clip the last word
        if (!cleaned.isEmpty()) {
            char last = cleaned.charAt(cleaned.length() - 1);
            if (last != '.' && last != '!' && last != '?') {
                cleaned += '.';
            }
        }

        AppLogger.d(TAG, "=== CLEANED TEXT ===\n%s\n=== END CLEANED ===", cleaned);
        return cleaned;
    }

    private void speak(String text) {
        speak(text, false);
    }

    private void speak(String text, boolean isAutoMode) {
        if (tts == null || !ttsReady) {
            AppLogger.e(TAG, "TTS not ready — cannot speak");
            Toast.makeText(this, "TTS not ready", Toast.LENGTH_SHORT).show();
            isProcessing = false;
            isSpeaking = false;
            updateButtonState(false);
            if (isAutoMode) scheduleNextAutoScan();
            return;
        }

        ttsSpeakWordCount = text.trim().split("\\s+").length;
        ttsSpeakStartMs = System.currentTimeMillis();
        AppLogger.i(TAG, "Speaking %d chars / ~%d words", text.length(), ttsSpeakWordCount);
        isSpeaking = true;
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "screen_read_" + System.currentTimeMillis());
    }

    // ═════════════════════════════════════════════════════════════
    //  UI HELPERS
    // ═════════════════════════════════════════════════════════════

    private void updateButtonState(boolean reading) {
        mainHandler.post(() -> {
            if (btnRead == null) return;

            if (reading) {
                btnRead.setAlpha(0.6f);
                btnRead.setImageResource(android.R.drawable.ic_media_pause);
            } else {
                btnRead.setAlpha(1.0f);
                btnRead.setImageResource(android.R.drawable.ic_btn_speak_now);
            }
        });
    }

    // ═════════════════════════════════════════════════════════════
    //  CLEANUP
    // ═════════════════════════════════════════════════════════════

    private void cleanup() {
        AppLogger.lifecycle(TAG, "cleanup — tearing down all resources");
        sRunning = false;

        stopAutoScan();

        if (floatingView != null) {
            try {
                windowManager.removeView(floatingView);
                AppLogger.d(TAG, "Floating view removed");
            } catch (Exception e) {
                AppLogger.w(TAG, "Error removing floating view: %s", e.getMessage());
            }
            floatingView = null;
            btnRead = null;
            tvModeLabel = null;
        }

        if (micFloatingView != null) {
            try {
                windowManager.removeView(micFloatingView);
                AppLogger.d(TAG, "Mic floating view removed");
            } catch (Exception e) {
                AppLogger.w(TAG, "Error removing mic floating view: %s", e.getMessage());
            }
            micFloatingView = null;
            btnMic = null;
        }

        if (speechRecognizer != null) {
            speechRecognizer.destroy();
            speechRecognizer = null;
            AppLogger.d(TAG, "SpeechRecognizer destroyed");
        }

        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
            AppLogger.d(TAG, "VirtualDisplay released");
        }

        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
            AppLogger.d(TAG, "ImageReader closed");
        }

        if (mediaProjection != null) {
            mediaProjection.stop();
            mediaProjection = null;
            AppLogger.d(TAG, "MediaProjection stopped");
        }

        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
            AppLogger.d(TAG, "TTS shut down");
        }

        if (textRecognizer != null) {
            textRecognizer.close();
            textRecognizer = null;
            AppLogger.d(TAG, "TextRecognizer closed");
        }

        if (changeDetector != null) {
            changeDetector.reset();
            AppLogger.d(TAG, "ChangeDetector reset");
        }

        AppLogger.i(TAG, "Cleanup complete");
    }
}
