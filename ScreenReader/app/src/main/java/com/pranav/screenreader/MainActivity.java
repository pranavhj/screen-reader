package com.pranav.screenreader;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";

    private MediaProjectionManager projectionManager;
    private Button btnStart, btnStop, btnToggleMode;
    private TextView tvStatus;

    // ── Permission launchers ────────────────────────────────────

    private final ActivityResultLauncher<Intent> projectionLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        AppLogger.d(TAG, "MediaProjection result: code=%d, data=%s",
                                result.getResultCode(),
                                result.getData() != null ? "present" : "null");
                        if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                            startCaptureService(result.getResultCode(), result.getData());
                        } else {
                            AppLogger.w(TAG, "Screen capture permission denied by user");
                            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show();
                        }
                    });

    private final ActivityResultLauncher<Intent> overlayLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        boolean canDraw = Settings.canDrawOverlays(this);
                        AppLogger.d(TAG, "Overlay permission result: canDrawOverlays=%b", canDraw);
                        if (canDraw) {
                            requestMediaProjection();
                        } else {
                            Toast.makeText(this, "Overlay permission is required", Toast.LENGTH_SHORT).show();
                        }
                    });

    private final ActivityResultLauncher<String> notificationLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.RequestPermission(),
                    granted -> {
                        AppLogger.d(TAG, "Notification permission: granted=%b", granted);
                        checkRecordAudioAndContinue();
                    });

    private final ActivityResultLauncher<String> recordAudioLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.RequestPermission(),
                    granted -> {
                        AppLogger.d(TAG, "RECORD_AUDIO permission: granted=%b", granted);
                        checkOverlayAndStart();
                    });

    // ── Lifecycle ───────────────────────────────────────────────

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLogger.lifecycle(TAG, "onCreate");
        setContentView(R.layout.activity_main);

        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        btnStart = findViewById(R.id.btn_start);
        btnStop = findViewById(R.id.btn_stop);
        btnToggleMode = findViewById(R.id.btn_toggle_mode);
        tvStatus = findViewById(R.id.tv_status);

        btnStart.setOnClickListener(v -> {
            AppLogger.d(TAG, "START button pressed");
            startFlow();
        });

        btnStop.setOnClickListener(v -> {
            AppLogger.d(TAG, "STOP button pressed");
            stopService();
        });

        btnToggleMode.setOnClickListener(v -> {
            AppLogger.d(TAG, "TOGGLE MODE button pressed");
            Intent toggleIntent = new Intent(this, ScreenCaptureService.class);
            toggleIntent.setAction("TOGGLE_MODE");
            startService(toggleIntent);

            // Delay UI update slightly to let service process
            tvStatus.postDelayed(() -> updateUI(ScreenCaptureService.isRunning()), 200);
        });

        updateUI(ScreenCaptureService.isRunning());
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppLogger.lifecycle(TAG, "onResume");
        updateUI(ScreenCaptureService.isRunning());
    }

    // ── Permission flow ─────────────────────────────────────────

    private void startFlow() {
        AppLogger.d(TAG, "Starting permission flow");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            AppLogger.d(TAG, "Android 13+ — requesting POST_NOTIFICATIONS");
            notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS);
        } else {
            checkRecordAudioAndContinue();
        }
    }

    private void checkRecordAudioAndContinue() {
        boolean hasAudio = ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        AppLogger.d(TAG, "RECORD_AUDIO granted=%b", hasAudio);
        if (!hasAudio) {
            AppLogger.i(TAG, "Requesting RECORD_AUDIO for speech-to-text button");
            recordAudioLauncher.launch(android.Manifest.permission.RECORD_AUDIO);
        } else {
            checkOverlayAndStart();
        }
    }

    private void checkOverlayAndStart() {
        boolean canDraw = Settings.canDrawOverlays(this);
        AppLogger.d(TAG, "canDrawOverlays=%b", canDraw);

        if (!canDraw) {
            AppLogger.i(TAG, "Requesting overlay permission from system settings");
            Toast.makeText(this, "Please grant overlay permission", Toast.LENGTH_LONG).show();
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            overlayLauncher.launch(intent);
        } else {
            requestMediaProjection();
        }
    }

    private void requestMediaProjection() {
        AppLogger.d(TAG, "Requesting MediaProjection permission");
        projectionLauncher.launch(projectionManager.createScreenCaptureIntent());
    }

    // ── Service management ──────────────────────────────────────

    private void startCaptureService(int resultCode, Intent data) {
        AppLogger.i(TAG, "Starting ScreenCaptureService");

        Intent serviceIntent = new Intent(this, ScreenCaptureService.class);
        serviceIntent.putExtra("resultCode", resultCode);
        serviceIntent.putExtra("data", data);
        serviceIntent.setAction("START");
        startForegroundService(serviceIntent);

        updateUI(true);
        moveTaskToBack(true);
        AppLogger.d(TAG, "Moved task to back — user should see overlay now");
    }

    private void stopService() {
        AppLogger.i(TAG, "Stopping ScreenCaptureService");
        Intent serviceIntent = new Intent(this, ScreenCaptureService.class);
        serviceIntent.setAction("STOP");
        startService(serviceIntent);
        updateUI(false);
    }

    // ── UI ──────────────────────────────────────────────────────

    private void updateUI(boolean running) {
        AppLogger.v(TAG, "updateUI: running=%b", running);

        if (running) {
            ScreenCaptureService.Mode mode = ScreenCaptureService.getCurrentMode();
            String modeStr = (mode == ScreenCaptureService.Mode.AUTO) ? "AUTO" : "MANUAL";

            tvStatus.setText("● Screen Reader is ACTIVE  [" + modeStr + " mode]\n\n" +
                    "A floating button is on your screen.\n\n" +
                    "• Tap → read screen (manual) or pause/resume (auto)\n" +
                    "• Long-press → switch between Manual ↔ Auto mode\n" +
                    "• Drag → reposition the button");
            btnStart.setEnabled(false);
            btnStop.setEnabled(true);
            btnToggleMode.setEnabled(true);
        } else {
            tvStatus.setText("Screen Reader is stopped.\n\n" +
                    "MANUAL mode: Tap the floating button to read your screen.\n\n" +
                    "AUTO mode: The app watches your screen continuously and " +
                    "reads aloud whenever the content changes — perfect for " +
                    "slides that advance automatically.");
            btnStart.setEnabled(true);
            btnStop.setEnabled(false);
            btnToggleMode.setEnabled(false);
        }
    }
}
