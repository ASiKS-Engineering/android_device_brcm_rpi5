package com.asiks.hailovision;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import vendor.asiks.hailo.Detection;

/**
 * Turns per-frame detections into confirmed speed limit signs.
 *
 * A sign counts when it is seen in at least {@link #MIN_HITS} of the last {@link #WINDOW} frames with a
 * score of at least {@link #MIN_SCORE} and a minimum box height (far away signs are too unreliable).
 * A confirmed sign is reported once and then repeated every {@link #REPEAT_MS} while it stays visible,
 * so the receiver can treat repeats as a refresh. {@link #END} stands for a sign that lifts the limit.
 *
 * Labels are matched by name, so the class order of the model does not matter: "Tempo 50" is 50,
 * "Ende Tempo 80" and "Ende aller Streckenverbote" are {@link #END}. MTSD style names
 * ("regulatory--maximum-speed-limit-50--g1", "end-of-maximum-speed-limit-70") work as well.
 */
final class SpeedLimitFilter {
    static final int NONE = -1;
    static final int END = 0;

    static final int WINDOW = 6;       // frames, ~200 ms at 30 fps
    static final int MIN_HITS = 3;
    static final float MIN_SCORE = 0.6f;
    static final float MIN_BOX_HEIGHT = 0.03f; // of the frame height, ~14 px at 480
    static final long REPEAT_MS = 2000;

    private static final Pattern END_PATTERN =
            Pattern.compile("^(ende|end)\\b.*|.*\\bend-of-.*|.*streckenverbote.*");
    private static final Pattern LIMIT_PATTERN =
            Pattern.compile(".*(tempo|speed|geschwindigkeit|limit)\\D{0,12}(\\d{1,3})\\b.*");

    /** A confirmed sign. */
    static final class Result {
        final int speed;
        final float score;
        final String label;

        Result(int speed, float score, String label) {
            this.speed = speed;
            this.score = score;
            this.label = label;
        }
    }

    private static final class Hit {
        final int speed;
        final float score;
        final String label;

        Hit(int speed, float score, String label) {
            this.speed = speed;
            this.score = score;
            this.label = label;
        }
    }

    private final ArrayDeque<Hit> mWindow = new ArrayDeque<>();
    private int mLastSpeed = NONE;
    private long mLastReportMs;

    /** Speed in km/h, {@link #END} for an end-of-limit sign, {@link #NONE} if the label is no speed sign. */
    static int parse(String label) {
        if (label == null || label.isEmpty()) return NONE;
        final String l = label.toLowerCase(Locale.ROOT).trim();
        if (END_PATTERN.matcher(l).matches()) {
            // "Ende Tempo 30" / "Ende aller Streckenverbote" lift the limit; other "Ende ..." signs
            // (e.g. "Ende Überholverbot") do not.
            return l.contains("tempo") || l.contains("speed") || l.contains("geschwindigkeit")
                    || l.contains("streckenverbote") ? END : NONE;
        }
        final Matcher m = LIMIT_PATTERN.matcher(l);
        if (!m.matches()) return NONE;
        final int v = Integer.parseInt(m.group(2));
        return v >= 5 && v <= 150 && v % 5 == 0 ? v : NONE;
    }

    /** Feeds one frame; returns a sign to report now or null. */
    Result onFrame(Detection[] detections, long nowMs) {
        // Several speed signs in one frame (e.g. a truck limit next to the general one): take the biggest.
        Hit best = null;
        float bestHeight = 0f;
        for (Detection d : detections) {
            if (d.score < MIN_SCORE) continue;
            final float h = d.bottom - d.top;
            if (h < MIN_BOX_HEIGHT) continue;
            final int speed = parse(d.label);
            if (speed == NONE) continue;
            if (best == null || h > bestHeight) {
                best = new Hit(speed, d.score, d.label);
                bestHeight = h;
            }
        }
        mWindow.addLast(best != null ? best : new Hit(NONE, 0f, null));
        while (mWindow.size() > WINDOW) mWindow.removeFirst();
        if (best == null) return null;

        int hits = 0;
        float scoreSum = 0f;
        for (Hit h : mWindow) {
            if (h.speed == best.speed) {
                hits++;
                scoreSum += h.score;
            }
        }
        if (hits < MIN_HITS) return null;
        if (best.speed == mLastSpeed && nowMs - mLastReportMs < REPEAT_MS) return null;
        mLastSpeed = best.speed;
        mLastReportMs = nowMs;
        return new Result(best.speed, scoreSum / hits, best.label);
    }
}
