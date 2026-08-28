package com.dsoft.vrcentury.gl;

/**
 * A ball you can touch, bat and pick up with your bare hand.
 *
 * The only sensor is the rear camera, and the only tracker is
 * {@link HandTracker}'s skin blob - but the blob is published as a full mask
 * ({@link HandTracker.HandShape}), so the hand drawn in front of you is the
 * outline the camera actually sees: fingers spread, hand turned, wrist tilted.
 * Nothing here pretends to know finger joints, and depth is still a guess made
 * from how much of the frame the hand fills, so the shape is drawn as a flat
 * sheet at that distance rather than a fake skeleton.
 *
 * What the hand can do:
 *   - touch the ball anywhere on the silhouette and the ball is pushed away,
 *     with the speed the hand was moving (bat it, dribble it, tap it up),
 *   - close the hand while touching it to hold it, open to throw.
 *
 * State lives here; the renderer only reads positions and draws them.
 */
public class BallGame {

    /** Seconds of free flight before the ball comes back within reach. */
    private static final float RETURN_AFTER_S = 10f;
    private static final float GRAVITY = -1.1f;          // m/s^2, deliberately dreamy
    private static final float FLOOR_Y = -1.15f;
    private static final float BALL_R = 0.13f;           // m
    /**
     * How close, in angle, part of your hand has to come to the ball to touch
     * it. Depth from a skin blob is a guess made from how much of the frame the
     * hand fills, so demanding that the two actually meet in 3D made the ball
     * untouchable: you would be looking straight at your hand on the ball and
     * still be 30 cm out. Direction is the part the tracker gets right, so
     * contact is judged on direction plus a loose depth window.
     */
    private static final float TOUCH_SLACK = 0.09f;      // rad on top of the ball's radius
    private static final float GRAB_DEPTH = 0.60f;       // m
    /** Silhouette cells sampled for contact - the mask is finer than we need. */
    private static final int HIT_STRIDE = 2;
    /** Ceiling on cells drawn, so a badly lit frame cannot flood the buffer. */
    public static final int MAX_CELLS = 1400;
    /**
     * Quads are drawn well over their own cell size, so neighbours overlap and
     * the soft-edged discs drawn into them merge into one shape instead of a
     * grid of tiles. See buildHandMesh and the blob shader.
     */
    private static final float CELL_OVERLAP = 2.1f;
    /**
     * Frame uv -> metres at 1 m: tan(fov/2) for each axis, handed in by the
     * shell from what the lens actually reports (see
     * {@link #setCameraSpread(float, float)}). These are the fallbacks for
     * before that arrives; the hard-coded pair they replaced was a guess, and a
     * guessed field of view is why the drawn hand sat beside the real one
     * instead of on it.
     */
    private float spreadX = 0.60f, spreadY = 0.45f;

    private final float[] home = {0f, -0.20f, -0.95f};

    private final float[] ball = {0f, -0.20f, -0.95f};
    private final float[] vel = new float[3];

    private final float[] hand = new float[3];
    private final float[] handPrev = new float[3];
    private final float[] handVel = new float[3];
    private boolean handSeen = false;
    private boolean holding = false;
    /**
     * Sitting still at its home spot, waiting to be picked up. Without this the
     * ball started falling the instant it arrived home and ended up on the floor
     * every time - it has to stay where you can reach it.
     */
    private boolean parked = true;
    private float freeTime = 0f;
    private float returning = 0f;
    private float batCooldown = 0f;
    private int throwCount = 0;
    private int hitCount = 0;

    /** 0 = fist/pinch, 1 = wide open; only used for the fallback marker now. */
    private float openness = 1f;

    /** Latest mask, and where its centre landed before smoothing. */
    private volatile HandTracker.HandShape shape;
    private float shapeAnchorX, shapeAnchorY;

    private final float[] uv = new float[2];
    private final float[] nearest = new float[3];
    private float nearestDist = 0f;
    private float nearestAngle = 0f;
    private boolean haveNearest = false;

    public float[] ballPos()  { return ball; }
    public float ballRadius() { return BALL_R; }
    public float[] handPos()  { return hand; }
    public boolean handVisible() { return handSeen; }
    public boolean holding()  { return holding; }
    public float openness()   { return openness; }
    public int throwCount()   { return throwCount; }
    public int hitCount()     { return hitCount; }
    /** True once a real silhouette is being drawn, rather than the fallback dot. */
    public boolean hasShape() { return handSeen && shape != null; }

    public void reset() {
        System.arraycopy(home, 0, ball, 0, 3);
        vel[0] = vel[1] = vel[2] = 0f;
        holding = false;
        parked = true;
        freeTime = 0f;
        returning = 0f;
        batCooldown = 0f;
    }

    public boolean parked() { return parked; }

    /**
     * @param tracker live hand tracker, or null when the camera is not running
     * @param dtMs    frame time
     */
    public void update(HandTracker tracker, float dtMs) {
        float dt = Math.min(0.05f, dtMs / 1000f);        // one long frame must not teleport anything
        if (batCooldown > 0f) batCooldown -= dt;

        // readHand() re-measures the silhouette and decides about grabbing, so
        // the nearest-point search happens inside it, on this frame's shape.
        readHand(tracker, dt);

        if (holding) {
            // The ball sits in the hand. Its velocity is the hand's, measured
            // over the frame, so letting go throws it in the direction you were
            // actually moving.
            System.arraycopy(hand, 0, ball, 0, 3);
            System.arraycopy(handVel, 0, vel, 0, 3);
            freeTime = 0f;
            returning = 0f;
            return;
        }

        // An open hand that reaches the ball bats it away - this is most of the
        // game. Grabbing is one thing you can do to a ball; hitting it is the
        // thing you do without thinking.
        if (handSeen && batCooldown <= 0f && touchingBall()) bat();

        if (parked) {                                    // waiting to be picked up
            System.arraycopy(home, 0, ball, 0, 3);
            return;
        }

        if (returning > 0f) {
            returning -= dt;
            float k = Math.min(1f, dt * 3.5f);
            for (int i = 0; i < 3; i++) ball[i] += (home[i] - ball[i]) * k;
            vel[0] = vel[1] = vel[2] = 0f;
            if (returning <= 0f) reset();
            return;
        }

        for (int i = 0; i < 3; i++) ball[i] += vel[i] * dt;
        vel[1] += GRAVITY * dt;

        if (ball[1] < FLOOR_Y + BALL_R) {                // a soft floor, so it does not vanish
            ball[1] = FLOOR_Y + BALL_R;
            vel[1] = -vel[1] * 0.45f;
            vel[0] *= 0.8f;
            vel[2] *= 0.8f;
        }

        freeTime += dt;
        if (freeTime > RETURN_AFTER_S) returning = 0.9f;
    }

    /** Turns the blob into a point in front of the viewer, and reads the pinch. */
    private void readHand(HandTracker tracker, float dt) {
        System.arraycopy(hand, 0, handPrev, 0, 3);

        float size = tracker == null ? 0f : tracker.handSize();
        handSeen = tracker != null && tracker.handCount() > 0 && size > 0.004f;
        if (!handSeen) {
            shape = null;
            haveNearest = false;
            handVel[0] = handVel[1] = handVel[2] = 0f;
            if (holding) release();
            openness += (1f - openness) * Math.min(1f, dt * 6f);
            return;
        }

        // Camera frame -> a point roughly an arm's length ahead. The tracker
        // hands over screen-oriented coordinates, so image left is world left;
        // a bigger blob is a nearer hand, which maps to a shorter reach.
        shape = tracker.shape();
        float u = tracker.handX(), v = tracker.handY();
        float depth = 1.35f - Math.min(0.85f, size * 6.5f);   // ~0.5 m .. 1.35 m
        float x = planeX(u, depth);
        float y = planeY(v, depth);
        float k = Math.min(1f, dt * 12f);                     // smooth the blob's jitter
        hand[0] += (x - hand[0]) * k;
        hand[1] += (y - hand[1]) * k;
        hand[2] += (-depth - hand[2]) * k;
        // Where the un-smoothed centre sits, so the drawn mask can be shifted
        // onto the smoothed point instead of jittering around it.
        shapeAnchorX = x;
        shapeAnchorY = y;

        if (dt > 1e-4f) {
            handVel[0] = (hand[0] - handPrev[0]) / dt;
            handVel[1] = (hand[1] - handPrev[1]) / dt;
            handVel[2] = (hand[2] - handPrev[2]) / dt;
        }

        findNearestHandPoint();

        boolean closed = tracker.handClosed();
        float want = closed ? 0f : 1f;
        openness += (want - openness) * Math.min(1f, dt * 8f);

        if (closed && !holding && touchingBall()) {
            holding = true;
            parked = false;
        } else if (!closed && holding) {
            release();
        }
    }

    /**
     * The camera's half-angle tangents, x and y, already swapped for whatever
     * quarter turn the mask is being read at. Set every frame by the shell.
     */
    public void setCameraSpread(float sx, float sy) {
        if (sx > 0.05f && sx < 4f) spreadX = sx;
        if (sy > 0.05f && sy < 4f) spreadY = sy;
    }

    private float planeX(float u, float depth) { return (u - 0.5f) * 2f * depth * spreadX; }
    private float planeY(float v, float depth) { return (0.5f - v) * 2f * depth * spreadY - 0.10f; }

    private void release() {
        holding = false;
        parked = false;
        freeTime = 0f;
        throwCount++;
        // A blob-tracked hand moves in small steps; without a push the ball
        // would only ever be nudged.
        for (int i = 0; i < 3; i++) vel[i] *= 1.8f;
        clampSpeed(6f);
    }

    /** Hit the ball with whatever part of the hand reached it. */
    private void bat() {
        parked = false;
        freeTime = 0f;
        returning = 0f;
        hitCount++;
        batCooldown = 0.22f;

        // Away from the hand, plus whatever the hand was doing. The outward push
        // is what makes a slow, careful touch still move the ball.
        float nx = ball[0] - nearest[0], ny = ball[1] - nearest[1], nz = ball[2] - nearest[2];
        float n = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (n < 1e-4f) { nx = 0f; ny = 0.2f; nz = -1f; n = 1.02f; }
        nx /= n; ny /= n; nz /= n;

        float hs = (float) Math.sqrt(handVel[0] * handVel[0]
                + handVel[1] * handVel[1] + handVel[2] * handVel[2]);
        float push = 0.9f + Math.min(3.5f, hs * 1.3f);
        vel[0] = nx * push + handVel[0] * 0.7f;
        vel[1] = ny * push + handVel[1] * 0.7f + 0.35f;      // a touch of lift, so it arcs
        vel[2] = nz * push + handVel[2] * 0.7f;
        clampSpeed(6f);

        // Separate them, or the next frame counts as another hit.
        float reach = BALL_R + 0.04f;
        if (n < reach) {
            ball[0] = nearest[0] + nx * reach;
            ball[1] = nearest[1] + ny * reach;
            ball[2] = nearest[2] + nz * reach;
        }
    }

    private void clampSpeed(float max) {
        float speed = (float) Math.sqrt(vel[0] * vel[0] + vel[1] * vel[1] + vel[2] * vel[2]);
        if (speed > max) {
            float s = max / speed;
            for (int i = 0; i < 3; i++) vel[i] *= s;
        }
    }

    /**
     * Walks the silhouette and remembers the cell closest to the ball, both in
     * angle (which the tracker gets right) and in distance (which it guesses).
     */
    private void findNearestHandPoint() {
        haveNearest = false;
        if (!handSeen) return;

        HandTracker.HandShape s = shape;
        float bl = len(ball);
        if (bl < 1e-3f) return;

        if (s == null) {                                  // no mask: the point is all we have
            consider(hand[0], hand[1], hand[2], bl);
            return;
        }

        float depth = -hand[2];
        float ox = hand[0] - shapeAnchorX, oy = hand[1] - shapeAnchorY;
        for (int iy = 0; iy < s.h; iy += HIT_STRIDE) {
            for (int ix = 0; ix < s.w; ix += HIT_STRIDE) {
                if (!s.at(ix, iy)) continue;
                s.uv(ix, iy, uv);
                consider(planeX(uv[0], depth) + ox, planeY(uv[1], depth) + oy, -depth, bl);
            }
        }
    }

    private void consider(float x, float y, float z, float ballLen) {
        float pl = (float) Math.sqrt(x * x + y * y + z * z);
        if (pl < 1e-3f) return;
        float dot = (x * ball[0] + y * ball[1] + z * ball[2]) / (pl * ballLen);
        dot = Math.max(-1f, Math.min(1f, dot));
        float angle = (float) Math.acos(dot);
        if (haveNearest && angle >= nearestAngle) return;
        haveNearest = true;
        nearestAngle = angle;
        nearestDist = pl;
        nearest[0] = x; nearest[1] = y; nearest[2] = z;
    }

    /** Contact: something on the hand points at the ball, at about its distance. */
    private boolean touchingBall() {
        if (!haveNearest) return false;
        float bl = len(ball);
        if (bl < 0.15f || nearestDist < 0.15f) return true;    // both in your face
        float radius = (float) Math.atan(BALL_R / bl) + TOUCH_SLACK;
        return nearestAngle < radius && Math.abs(nearestDist - bl) < GRAB_DEPTH;
    }

    private static float len(float[] v) {
        return (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
    }

    /**
     * The hand as a sheet of little quads, one per skin cell, at the hand's
     * estimated distance: this is the drawing of your actual hand. Fills the
     * caller's buffer and returns how many vertices were written (3 floats
     * each, GL_TRIANGLES).
     *
     * The old version drew a square palm with five straight fingers that only
     * ever grew and shrank - a diagram of a hand, not your hand.
     */
    public int buildHandMesh(float[] out, float[] uvOut) {
        HandTracker.HandShape s = shape;
        if (!handSeen || s == null || s.count <= 0) return 0;

        int stride = 1;
        while (s.count / (stride * stride) > MAX_CELLS) stride++;

        float depth = -hand[2];
        float ox = hand[0] - shapeAnchorX, oy = hand[1] - shapeAnchorY;
        // Half a quad, in metres, at this distance - x and y separately, because
        // the camera frame is not square and a quarter turn swaps the axes. The
        // quad is bigger than its cell (CELL_OVERLAP) because what is drawn into
        // it is a disc with a soft rim: overlapping discs merge, and the only
        // hard edge left is the outside of the hand.
        float hw = s.cellW * depth * spreadX * CELL_OVERLAP * stride;
        float hh = s.cellH * depth * spreadY * CELL_OVERLAP * stride;

        int i = 0, j = 0;
        int room = out.length - 18;
        for (int iy = 0; iy < s.h && i <= room; iy += stride) {
            for (int ix = 0; ix < s.w && i <= room; ix += stride) {
                if (!s.at(ix, iy)) continue;
                s.uv(ix, iy, uv);
                float cx = planeX(uv[0], depth) + ox;
                float cy = planeY(uv[1], depth) + oy;
                float z = -depth;
                i = quad(out, i, cx - hw, cy - hh, cx + hw, cy + hh, z);
                j = quadUv(uvOut, j);
            }
        }
        return i / 3;
    }

    /** Two triangles, front-facing towards the viewer. */
    private int quad(float[] o, int i, float x0, float y0, float x1, float y1, float z) {
        o[i++] = x0; o[i++] = y0; o[i++] = z;
        o[i++] = x1; o[i++] = y0; o[i++] = z;
        o[i++] = x1; o[i++] = y1; o[i++] = z;
        o[i++] = x0; o[i++] = y0; o[i++] = z;
        o[i++] = x1; o[i++] = y1; o[i++] = z;
        o[i++] = x0; o[i++] = y1; o[i++] = z;
        return i;
    }

    /** Matching -1..1 corners, so the shader knows where the rim is. */
    private int quadUv(float[] o, int i) {
        o[i++] = -1f; o[i++] = -1f;
        o[i++] =  1f; o[i++] = -1f;
        o[i++] =  1f; o[i++] =  1f;
        o[i++] = -1f; o[i++] = -1f;
        o[i++] =  1f; o[i++] =  1f;
        o[i++] = -1f; o[i++] =  1f;
        return i;
    }

    /* ---- calibration target ------------------------------------------------
       A ring, deliberately off centre, that the user puts a hand inside while
       the app watches where the blob really is. One sample off centre is enough
       to tell which of the eight ways the camera image can be turned or
       mirrored is the right one - see VrShell.calibrateHand(). */

    private boolean calibOn = false;
    private float calibU = 0.72f, calibV = 0.68f;
    private final float[] calibPos = new float[3];

    public void setCalibTarget(boolean on, float u, float v) {
        calibOn = on;
        calibU = u;
        calibV = v;
    }

    public boolean calibTargetOn() { return calibOn; }

    /** Where to draw the ring, in world metres. */
    public float[] calibTargetPos() {
        float depth = 0.95f;
        calibPos[0] = planeX(calibU, depth);
        calibPos[1] = planeY(calibV, depth);
        calibPos[2] = -depth;
        return calibPos;
    }

    /**
     * Where the hand should be held, as a rectangle of line segments at the
     * usual reach. Drawn while no hand is being tracked: an experimental feature
     * that shows nothing at all is indistinguishable from a broken one.
     */
    public float[] guideLines() {
        float depth = 0.95f;
        float x = 0.45f * depth, y = 0.30f * depth, z = -depth;
        float yc = -0.10f;
        float[][] c = {{-x, yc - y}, {x, yc - y}, {x, yc + y}, {-x, yc + y}};
        float[] out = new float[3 * 2 * 4];
        int i = 0;
        for (int k = 0; k < 4; k++) {
            float[] a = c[k], b = c[(k + 1) % 4];
            out[i++] = a[0]; out[i++] = a[1]; out[i++] = z;
            out[i++] = b[0]; out[i++] = b[1]; out[i++] = z;
        }
        return out;
    }
}
