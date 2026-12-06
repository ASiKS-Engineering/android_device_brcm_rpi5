package com.asiks.hailovision;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import vendor.asiks.hailo.Detection;

/**
 * Turns per-frame detections into speed limit signs, each with an estimate of where it stands.
 *
 * <p>Every speed sign gets a track that follows it from frame to frame. A track is decided only when it ends
 * (the sign has left the picture), so the whole way of the sign through the picture is known:
 * <ul>
 *   <li>the value is a vote over all frames (a single 30/80 confusion does not count),</li>
 *   <li>the position comes from the biggest (= nearest) view of the sign: with the standard sign size
 *       ({@link Geometry#signM}) the box gives the lateral offset from the camera axis and the height above the
 *       camera without knowing the focal length; the distance additionally needs {@link Geometry#hfovDeg}.</li>
 * </ul>
 *
 * <p>Signs that end within {@link #GROUP_MS} of each other belong to one place (a gantry with one sign per lane,
 * the same sign left and right, a main road sign next to an exit sign). They are reported together as one
 * {@link Result}; the candidate with the smallest lateral offset is chosen, i.e. the one above or next to the
 * own lane. The receiver gets all candidates, so it can decide with map knowledge (exits) itself.
 *
 * <p>A sign that stays in view for {@link #STATIONARY_MS} (vehicle stopped in front of it) is reported without
 * waiting for the end of its track.
 *
 * <p>Labels are matched by name, so the class order of the model does not matter: "Tempo 50" is 50,
 * "Ende Tempo 80" and "Ende aller Streckenverbote" are {@link #END}. MTSD style names
 * ("regulatory--maximum-speed-limit-50--g1", "end-of-maximum-speed-limit-70") work as well.
 *
 * <p>Not thread safe; call from one thread.
 */
final class SpeedSignTracker {
    static final int NONE = -1;
    static final int END = 0;

    static final String MOUNT_OVERHEAD = "overhead";
    static final String MOUNT_LEFT = "left";
    static final String MOUNT_RIGHT = "right";

    /** Detections below this score are ignored completely. */
    static final float MIN_DETECTION_SCORE = 0.45f;
    /** A track needs this many frames with its winning value ... */
    static final int MIN_HITS = 3;
    /** ... with at least this mean score ... */
    static final float MIN_TRACK_SCORE = 0.6f;
    /** ... and once a box of at least this height (of the frame), far away signs alone are too unreliable. */
    static final float MIN_BOX_HEIGHT = 0.03f;
    /** Frames without a matching detection before a track ends (~270 ms at 30 fps). */
    static final int MAX_MISSED = 8;
    static final float MIN_IOU = 0.2f;
    static final long GROUP_MS = 1200;
    static final long STATIONARY_MS = 4000;
    /** Boxes closer than this to the frame edge are cut off and give a wrong position. */
    private static final float EDGE_MARGIN = 0.005f;
    /** Size and position tolerance for tiny boxes (of the frame, ~5 px at 480). */
    private static final float SMALL_BOX_SLACK = 0.01f;
    /** Clean views kept per track (~7 s at 30 fps). */
    private static final int MAX_OBSERVATIONS = 200;
    /** Views of at least this fraction of the biggest box count as near views for the position. */
    private static final float NEAR_FRACTION = 0.6f;
    /** Candidates of one place with the same value and less than this lateral distance are one sign. */
    static final float SAME_SIGN_M = 1.5f;
    /**
     * Within this time after a report, a further place whose sign stands clearly further from the own lane
     * than the reported one (by {@link #SAME_SIGN_M}) is the far side of the same place, seen leaving later;
     * one with the same value at the same offset is the rest of a broken track. Both are not reported again.
     */
    static final long SAME_PLACE_MS = 5000;

    private static final Pattern END_PATTERN =
            Pattern.compile("^(ende|end)\\b.*|.*\\bend-of-.*|.*streckenverbote.*");
    private static final Pattern LIMIT_PATTERN =
            Pattern.compile(".*(tempo|speed|geschwindigkeit|limit)\\D{0,12}(\\d{1,3})\\b.*");

    /** Camera geometry for the position estimate; all coordinates normalized to the frame (0..1). */
    static final class Geometry {
        /** Frame width / height. */
        final float aspect;
        /** Vanishing point of the road straight ahead (camera axis). */
        final float vpX;
        final float vpY;
        /** Diameter of a round sign in m (600 in town, 750 standard, 900 on motorways). */
        final float signM;
        /** Horizontal field of view in degrees, only used for the distance. */
        final float hfovDeg;
        /** A sign at least this far above the camera hangs over the road (gantry). */
        final float overheadM;

        Geometry(float aspect, float vpX, float vpY, float signM, float hfovDeg, float overheadM) {
            this.aspect = aspect;
            this.vpX = vpX;
            this.vpY = vpY;
            this.signM = signM;
            this.hfovDeg = hfovDeg;
            this.overheadM = overheadM;
        }

        static Geometry defaults(float aspect) {
            return new Geometry(aspect, 0.5f, 0.45f, 0.75f, 55f, 2.5f);
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "aspect %.3f vp (%.2f, %.2f) sign %.2f m hfov %.0f overhead %.1f m",
                    aspect, vpX, vpY, signM, hfovDeg, overheadM);
        }
    }

    /** One sign of a {@link Result}. */
    static final class Candidate {
        final int trackId;
        final int speed;
        final float score;
        final String label;
        final int hits;
        final String mount;
        /** Offset from the camera axis in m, positive = right. */
        final float lateralM;
        /** Height of the sign centre above the camera in m. */
        final float heightM;
        /** Distance at the nearest view in m. */
        final float distanceM;

        Candidate(int trackId, int speed, float score, String label, int hits, String mount, float lateralM,
                float heightM, float distanceM) {
            this.trackId = trackId;
            this.speed = speed;
            this.score = score;
            this.label = label;
            this.hits = hits;
            this.mount = mount;
            this.lateralM = lateralM;
            this.heightM = heightM;
            this.distanceM = distanceM;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "#%d %s (%s, %.2f, %d hits) %s x %+.1f m h %+.1f m d %.0f m",
                    trackId, speed == END ? "end" : String.valueOf(speed), label, score, hits, mount,
                    lateralM, heightM, distanceM);
        }
    }

    /** Signs of one place; {@link #chosen} is the one for the own lane. */
    static final class Result {
        final Candidate chosen;
        /** All signs of the place, nearest to the own lane first; contains {@link #chosen}. */
        final List<Candidate> candidates;

        Result(Candidate chosen, List<Candidate> candidates) {
            this.chosen = chosen;
            this.candidates = candidates;
        }
    }

    private static final class Track {
        final int id;
        final long firstMs;
        // last box and its per-frame change, for the prediction
        float l, t, r, b;
        float dl, dt, dr, db;
        int missed;
        boolean reported;
        // votes per value: index into the lists below
        final List<Integer> speeds = new ArrayList<>();
        final List<Float> scoreSums = new ArrayList<>();
        final List<Integer> counts = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        // boxes {centre x, centre y, height} not touching the frame edge, and the biggest box height at all
        final List<float[]> clean = new ArrayList<>();
        float maxHeight;
        float[] biggestAny;

        Track(int id, long nowMs, Detection d) {
            this.id = id;
            this.firstMs = nowMs;
            l = d.left;
            t = d.top;
            r = d.right;
            b = d.bottom;
        }

        void vote(int speed, float score, String label) {
            final int i = speeds.indexOf(speed);
            if (i < 0) {
                speeds.add(speed);
                scoreSums.add(score);
                counts.add(1);
                labels.add(label);
            } else {
                scoreSums.set(i, scoreSums.get(i) + score);
                counts.set(i, counts.get(i) + 1);
                labels.set(i, label);
            }
        }

        /** Index of the value with the highest score sum, -1 without votes. */
        int winner() {
            int w = -1;
            for (int i = 0; i < speeds.size(); i++) {
                if (w < 0 || scoreSums.get(i) > scoreSums.get(w)) w = i;
            }
            return w;
        }

        boolean valid() {
            final int w = winner();
            return w >= 0 && counts.get(w) >= MIN_HITS && scoreSums.get(w) / counts.get(w) >= MIN_TRACK_SCORE
                    && maxHeight >= MIN_BOX_HEIGHT;
        }

        void observe(float l, float t, float r, float b) {
            final float[] o = {(l + r) / 2, (t + b) / 2, b - t};
            if (o[2] <= 0) return;
            if (o[2] > maxHeight) {
                maxHeight = o[2];
                biggestAny = o;
            }
            if (l > EDGE_MARGIN && t > EDGE_MARGIN && r < 1 - EDGE_MARGIN && b < 1 - EDGE_MARGIN) {
                clean.add(o);
                if (clean.size() > MAX_OBSERVATIONS) clean.remove(0);
            }
        }

        /**
         * The near views for the position: clean boxes of at least {@link #NEAR_FRACTION} of the biggest clean
         * height. Several views instead of only the biggest one, because the biggest box is mostly one that
         * the noise made too big, which would put the sign too close to the axis.
         */
        List<float[]> nearViews() {
            float maxClean = 0f;
            for (float[] o : clean) maxClean = Math.max(maxClean, o[2]);
            final List<float[]> near = new ArrayList<>();
            for (float[] o : clean) {
                if (o[2] >= NEAR_FRACTION * maxClean) near.add(o);
            }
            if (near.isEmpty()) near.add(biggestAny);
            return near;
        }

        float predL() { return l + dl * (missed + 1); }
        float predT() { return t + dt * (missed + 1); }
        float predR() { return r + dr * (missed + 1); }
        float predB() { return b + db * (missed + 1); }
    }

    private Geometry mGeometry = Geometry.defaults(4f / 3f);
    private final List<Track> mTracks = new ArrayList<>();
    private final List<Candidate> mPending = new ArrayList<>();
    private long mGroupDeadlineMs = -1;
    private int mNextId = 1;
    private Candidate mLastReport;
    private long mLastReportMs;
    private Result mSuppressed;

    void setGeometry(Geometry g) {
        mGeometry = g;
    }

    Geometry geometry() {
        return mGeometry;
    }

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

    /** Feeds one frame; returns the signs of a place to report now, or null. */
    Result onFrame(Detection[] detections, long nowMs) {
        // speed sign detections of this frame
        final List<Detection> dets = new ArrayList<>();
        final List<Integer> values = new ArrayList<>();
        for (Detection d : detections) {
            if (d.score < MIN_DETECTION_SCORE) continue;
            final int v = parse(d.label);
            if (v == NONE) continue;
            dets.add(d);
            values.add(v);
        }

        // greedy matching, best pairs first
        final List<float[]> pairs = new ArrayList<>(); // {cost, track index, detection index}
        for (int ti = 0; ti < mTracks.size(); ti++) {
            final Track tr = mTracks.get(ti);
            for (int di = 0; di < dets.size(); di++) {
                final float m = match(tr, dets.get(di));
                if (m > 0) pairs.add(new float[] {m, ti, di});
            }
        }
        Collections.sort(pairs, (a, c) -> Float.compare(c[0], a[0]));
        final boolean[] trackUsed = new boolean[mTracks.size()];
        final boolean[] detUsed = new boolean[dets.size()];
        for (float[] p : pairs) {
            final int ti = (int) p[1];
            final int di = (int) p[2];
            if (trackUsed[ti] || detUsed[di]) continue;
            trackUsed[ti] = true;
            detUsed[di] = true;
            update(mTracks.get(ti), dets.get(di), values.get(di));
        }
        for (int ti = 0; ti < mTracks.size(); ti++) {
            if (!trackUsed[ti]) mTracks.get(ti).missed++;
        }
        for (int di = 0; di < dets.size(); di++) {
            if (detUsed[di]) continue;
            final Detection d = dets.get(di);
            final Track tr = new Track(mNextId++, nowMs, d);
            tr.vote(values.get(di), d.score, d.label);
            tr.observe(d.left, d.top, d.right, d.bottom);
            mTracks.add(tr);
        }

        // ended tracks and signs in view for a long time
        for (Iterator<Track> it = mTracks.iterator(); it.hasNext(); ) {
            final Track tr = it.next();
            if (tr.missed > MAX_MISSED) {
                it.remove();
                if (!tr.reported && tr.valid()) addPending(tr, nowMs);
            } else if (!tr.reported && nowMs - tr.firstMs >= STATIONARY_MS && tr.valid()) {
                addPending(tr, nowMs);
            }
        }

        if (mGroupDeadlineMs < 0 || nowMs < mGroupDeadlineMs) return null;
        // Signs of the same place that are still in view (further from the axis signs leave the picture
        // earlier, at low speed the near ones may still be visible) belong to the place as well.
        for (Track tr : mTracks) {
            if (!tr.reported && tr.valid()) addPending(tr, nowMs);
        }
        final List<Candidate> candidates = mergeFragments(mPending);
        mPending.clear();
        mGroupDeadlineMs = -1;
        Collections.sort(candidates, (a, c) -> {
            final int byOffset = Float.compare(Math.abs(a.lateralM), Math.abs(c.lateralM));
            return byOffset != 0 ? byOffset : Float.compare(c.score, a.score);
        });
        final Candidate chosen = candidates.get(0);
        if (mLastReport != null && nowMs - mLastReportMs < SAME_PLACE_MS
                && (Math.abs(chosen.lateralM) > Math.abs(mLastReport.lateralM) + SAME_SIGN_M
                        || (chosen.speed == mLastReport.speed
                                && Math.abs(chosen.lateralM - mLastReport.lateralM) < SAME_SIGN_M))) {
            mSuppressed = new Result(chosen, candidates);
            return null;
        }
        mLastReport = chosen;
        mLastReportMs = nowMs;
        return new Result(chosen, candidates);
    }

    /** The place last held back as the far side of the reported one (for the log), or null; clears it. */
    Result takeSuppressed() {
        final Result r = mSuppressed;
        mSuppressed = null;
        return r;
    }

    /**
     * A sign whose track broke up (missed detections, tiny noisy boxes far away) yields several candidates
     * with the same value at about the same place; keep the one seen most often.
     */
    private static List<Candidate> mergeFragments(List<Candidate> in) {
        final List<Candidate> sorted = new ArrayList<>(in);
        Collections.sort(sorted, (a, c) -> Integer.compare(c.hits, a.hits));
        final List<Candidate> out = new ArrayList<>();
        for (Candidate c : sorted) {
            boolean fragment = false;
            for (Candidate o : out) {
                if (o.speed == c.speed && Math.abs(o.lateralM - c.lateralM) < SAME_SIGN_M) {
                    fragment = true;
                    break;
                }
            }
            if (!fragment) out.add(c);
        }
        return out;
    }

    /** Tracks that still follow a sign (for tests and logs). */
    int trackCount() {
        return mTracks.size();
    }

    /** > 0 if the detection may continue the track, higher is better. */
    private static float match(Track tr, Detection d) {
        final float l = tr.predL(), t = tr.predT(), r = tr.predR(), b = tr.predB();
        final float iw = Math.min(r, d.right) - Math.max(l, d.left);
        final float ih = Math.min(b, d.bottom) - Math.max(t, d.top);
        final float inter = iw > 0 && ih > 0 ? iw * ih : 0f;
        final float union = (r - l) * (b - t) + (d.right - d.left) * (d.bottom - d.top) - inter;
        final float iou = union > 0 ? inter / union : 0f;
        if (iou >= MIN_IOU) return iou;
        // Near signs move fast at the frame edge, and far signs are only a few pixels big, so the box noise
        // decides the overlap: accept a close centre with a similar size, ranked low. The absolute tolerances
        // keep tiny boxes from falling apart into several tracks.
        final float h = b - t;
        final float dh = d.bottom - d.top;
        if (h <= 0 || dh <= 0) return 0f;
        if (Math.abs(dh - h) > Math.max(0.5f * Math.min(h, dh), SMALL_BOX_SLACK)) return 0f;
        final float dx = (d.left + d.right - l - r) / 2;
        final float dy = (d.top + d.bottom - t - b) / 2;
        final float dist = (float) Math.sqrt(dx * dx + dy * dy);
        final float maxDist = Math.max(Math.max(h, dh), 2 * SMALL_BOX_SLACK);
        return dist <= maxDist ? 0.1f * (1 - dist / maxDist) + 1e-4f : 0f;
    }

    private static void update(Track tr, Detection d, int value) {
        // per-frame change, smoothed; spread over the frames the sign was missed
        final float n = tr.missed + 1;
        tr.dl = 0.5f * tr.dl + 0.5f * (d.left - tr.l) / n;
        tr.dt = 0.5f * tr.dt + 0.5f * (d.top - tr.t) / n;
        tr.dr = 0.5f * tr.dr + 0.5f * (d.right - tr.r) / n;
        tr.db = 0.5f * tr.db + 0.5f * (d.bottom - tr.b) / n;
        tr.l = d.left;
        tr.t = d.top;
        tr.r = d.right;
        tr.b = d.bottom;
        tr.missed = 0;
        tr.vote(value, d.score, d.label);
        tr.observe(d.left, d.top, d.right, d.bottom);
    }

    private void addPending(Track tr, long nowMs) {
        tr.reported = true;
        mPending.add(candidate(tr, mGeometry));
        if (mGroupDeadlineMs < 0) mGroupDeadlineMs = nowMs + GROUP_MS;
    }

    private static Candidate candidate(Track tr, Geometry g) {
        final int w = tr.winner();
        // Pinhole camera: offset = pixel offset * real size / pixel size; the focal length cancels out.
        final List<float[]> views = tr.nearViews();
        final float[] lateral = new float[views.size()];
        final float[] height = new float[views.size()];
        float maxH = 0f;
        for (int i = 0; i < views.size(); i++) {
            final float[] o = views.get(i);
            lateral[i] = (o[0] - g.vpX) * g.aspect / o[2] * g.signM;
            height[i] = (g.vpY - o[1]) / o[2] * g.signM;
            maxH = Math.max(maxH, o[2]);
        }
        final float lateralM = median(lateral);
        final float heightM = median(height);
        final float distanceM =
                (float) (g.aspect / (2 * Math.tan(Math.toRadians(g.hfovDeg) / 2)) * g.signM / maxH);
        final String mount = heightM >= g.overheadM ? MOUNT_OVERHEAD : lateralM < 0 ? MOUNT_LEFT : MOUNT_RIGHT;
        return new Candidate(tr.id, tr.speeds.get(w), tr.scoreSums.get(w) / tr.counts.get(w), tr.labels.get(w),
                tr.counts.get(w), mount, lateralM, heightM, distanceM);
    }

    private static float median(float[] v) {
        final float[] s = v.clone();
        java.util.Arrays.sort(s);
        final int n = s.length;
        return n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2;
    }
}
