package com.pranav.screenreader;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * Detects whether the screen content has changed meaningfully
 * between two captures.
 *
 * Strategy:
 *   1. Fast pixel-level diff on a downscaled version (cheap)
 *   2. If pixels changed enough → run OCR
 *   3. Compare OCR text to last-read text (avoid re-reading same content)
 *
 * Thresholds are tunable — log output shows the diff percentages
 * so you can calibrate in real use.
 */
public class ScreenChangeDetector {

    private static final String TAG = "ChangeDetector";

    // ── Tunable thresholds ──────────────────────────────────────

    /** Minimum % of pixels that must differ to consider it a "visual change". */
    private static final double PIXEL_DIFF_THRESHOLD = 8.0;   // percent

    /** Minimum Levenshtein-based text change ratio to trigger a new read. */
    private static final double TEXT_DIFF_THRESHOLD = 15.0;    // percent

    /** Downscale factor for pixel comparison (4 = quarter resolution). */
    private static final int DOWNSCALE_FACTOR = 4;

    /** Per-pixel color distance threshold to count as "different". */
    private static final int COLOR_DISTANCE_THRESHOLD = 30;

    // ── State ───────────────────────────────────────────────────

    private Bitmap lastBitmap;
    private String lastOcrText = "";
    private long lastChangeTimestamp = 0;

    // ── Public API ──────────────────────────────────────────────

    /**
     * Compare a new screenshot against the previous one.
     * Returns true if the screen looks meaningfully different.
     * The caller should only run OCR when this returns true.
     */
    public boolean hasScreenChanged(Bitmap current) {
        long startMs = System.currentTimeMillis();

        if (lastBitmap == null) {
            AppLogger.d(TAG, "No previous bitmap — first capture, treating as changed");
            saveBitmap(current);
            return true;
        }

        // Downscale both for fast comparison
        Bitmap smallCurrent = downscale(current);
        Bitmap smallLast = downscale(lastBitmap);

        double diffPercent = computePixelDiff(smallLast, smallCurrent);

        smallCurrent.recycle();
        smallLast.recycle();

        AppLogger.d(TAG, "Pixel diff = %.2f%% (threshold = %.2f%%)", diffPercent, PIXEL_DIFF_THRESHOLD);
        AppLogger.perf(TAG, "pixelDiff", startMs);

        if (diffPercent >= PIXEL_DIFF_THRESHOLD) {
            AppLogger.i(TAG, "✓ Screen CHANGED (pixel diff %.2f%% >= %.2f%%)",
                    diffPercent, PIXEL_DIFF_THRESHOLD);
            saveBitmap(current);
            return true;
        } else {
            AppLogger.v(TAG, "✗ Screen unchanged (pixel diff %.2f%% < %.2f%%)",
                    diffPercent, PIXEL_DIFF_THRESHOLD);
            return false;
        }
    }

    /**
     * After OCR completes, check if the recognized text is meaningfully
     * different from what was last read aloud. This prevents re-reading
     * when, say, only a clock or notification badge changed on screen.
     */
    public boolean hasTextChanged(String newText) {
        if (newText == null || newText.trim().isEmpty()) {
            AppLogger.d(TAG, "New OCR text is empty — skipping");
            return false;
        }

        if (lastOcrText.isEmpty()) {
            AppLogger.d(TAG, "No previous OCR text — treating as changed");
            lastOcrText = newText;
            lastChangeTimestamp = System.currentTimeMillis();
            return true;
        }

        double textDiff = computeTextDiffPercent(lastOcrText, newText);
        AppLogger.d(TAG, "Text diff = %.2f%% (threshold = %.2f%%)", textDiff, TEXT_DIFF_THRESHOLD);
        AppLogger.d(TAG, "Old text length=%d, new text length=%d", lastOcrText.length(), newText.length());

        // Log a snippet of what changed
        if (newText.length() > 0) {
            String snippet = newText.substring(0, Math.min(120, newText.length()));
            AppLogger.d(TAG, "New text snippet: \"%s\"", snippet);
        }

        if (textDiff >= TEXT_DIFF_THRESHOLD) {
            AppLogger.i(TAG, "✓ Text CHANGED (%.2f%% >= %.2f%%)", textDiff, TEXT_DIFF_THRESHOLD);
            lastOcrText = newText;
            lastChangeTimestamp = System.currentTimeMillis();
            return true;
        } else {
            AppLogger.v(TAG, "✗ Text unchanged (%.2f%% < %.2f%%)", textDiff, TEXT_DIFF_THRESHOLD);
            return false;
        }
    }

    /** Reset state (e.g., when switching modes). */
    public void reset() {
        AppLogger.d(TAG, "Resetting change detector state");
        if (lastBitmap != null) {
            lastBitmap.recycle();
            lastBitmap = null;
        }
        lastOcrText = "";
        lastChangeTimestamp = 0;
    }

    public long getLastChangeTimestamp() {
        return lastChangeTimestamp;
    }

    public String getLastOcrText() {
        return lastOcrText;
    }

    // ── Pixel-level comparison ──────────────────────────────────

    private double computePixelDiff(Bitmap a, Bitmap b) {
        int w = Math.min(a.getWidth(), b.getWidth());
        int h = Math.min(a.getHeight(), b.getHeight());

        if (w == 0 || h == 0) {
            AppLogger.w(TAG, "Bitmap dimensions zero: a=%dx%d, b=%dx%d",
                    a.getWidth(), a.getHeight(), b.getWidth(), b.getHeight());
            return 100.0;
        }

        int totalPixels = w * h;
        int diffPixels = 0;

        int[] pixelsA = new int[w];
        int[] pixelsB = new int[w];

        for (int y = 0; y < h; y++) {
            a.getPixels(pixelsA, 0, w, 0, y, w, 1);
            b.getPixels(pixelsB, 0, w, 0, y, w, 1);

            for (int x = 0; x < w; x++) {
                if (colorDistance(pixelsA[x], pixelsB[x]) > COLOR_DISTANCE_THRESHOLD) {
                    diffPixels++;
                }
            }
        }

        return (diffPixels * 100.0) / totalPixels;
    }

    private int colorDistance(int c1, int c2) {
        int dr = Math.abs(Color.red(c1) - Color.red(c2));
        int dg = Math.abs(Color.green(c1) - Color.green(c2));
        int db = Math.abs(Color.blue(c1) - Color.blue(c2));
        return (dr + dg + db) / 3;
    }

    private Bitmap downscale(Bitmap src) {
        int newW = src.getWidth() / DOWNSCALE_FACTOR;
        int newH = src.getHeight() / DOWNSCALE_FACTOR;
        if (newW < 1) newW = 1;
        if (newH < 1) newH = 1;
        return Bitmap.createScaledBitmap(src, newW, newH, true);
    }

    // ── Text-level comparison (simplified Levenshtein ratio) ────

    private double computeTextDiffPercent(String oldText, String newText) {
        // For very long text, compare character-level ratio rather than
        // full Levenshtein (which is O(n*m) and could be slow on slides
        // with a lot of text).
        int maxLen = Math.max(oldText.length(), newText.length());
        if (maxLen == 0) return 0;

        // Quick check: length difference alone
        int lenDiff = Math.abs(oldText.length() - newText.length());

        // For long text, use a sampled character comparison
        if (maxLen > 2000) {
            return computeSampledDiff(oldText, newText);
        }

        // For short/medium text, compute edit distance
        int editDist = levenshteinDistance(oldText, newText);
        return (editDist * 100.0) / maxLen;
    }

    private double computeSampledDiff(String a, String b) {
        // Sample every Nth character for a fast approximation
        int sampleSize = 500;
        int stepA = Math.max(1, a.length() / sampleSize);
        int stepB = Math.max(1, b.length() / sampleSize);

        StringBuilder sampleA = new StringBuilder();
        StringBuilder sampleB = new StringBuilder();

        for (int i = 0; i < a.length(); i += stepA) sampleA.append(a.charAt(i));
        for (int i = 0; i < b.length(); i += stepB) sampleB.append(b.charAt(i));

        int dist = levenshteinDistance(sampleA.toString(), sampleB.toString());
        int maxLen = Math.max(sampleA.length(), sampleB.length());
        if (maxLen == 0) return 0;

        double result = (dist * 100.0) / maxLen;
        AppLogger.v(TAG, "Sampled diff: sampled %d chars from each, dist=%d, diff=%.2f%%",
                sampleSize, dist, result);
        return result;
    }

    private int levenshteinDistance(String a, String b) {
        int n = a.length(), m = b.length();
        // Use two-row optimization to save memory
        int[] prev = new int[m + 1];
        int[] curr = new int[m + 1];

        for (int j = 0; j <= m; j++) prev[j] = j;

        for (int i = 1; i <= n; i++) {
            curr[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = (a.charAt(i - 1) == b.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[m];
    }

    // ── Bitmap state management ─────────────────────────────────

    private void saveBitmap(Bitmap newBitmap) {
        if (lastBitmap != null) {
            lastBitmap.recycle();
        }
        // Store a downscaled copy to save memory
        lastBitmap = downscale(newBitmap);
        AppLogger.v(TAG, "Saved reference bitmap (%dx%d)",
                lastBitmap.getWidth(), lastBitmap.getHeight());
    }
}
