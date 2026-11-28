package com.dsoft.vrcentury.gl;

import android.opengl.GLES20;
import android.opengl.Matrix;

import com.dsoft.vrcentury.source.ContentSource;

import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * A virtual screen living on a cylinder around the viewer.
 *
 * Geometry is defined by:
 *  - radius          distance from the eye, in meters
 *  - spanDeg         horizontal angular width (this is the "zoom" control)
 *  - aspect          content aspect ratio (w/h) -> derives the height
 *  - yawDeg/pitchDeg where it sits around the viewer
 *  - curve           0 = flat plane, 1 = fully wrapped to the cylinder
 */
public class Panel {

    public final int id;
    public ContentSource source;
    public String title = "";

    public float radius = 3.0f;
    public float spanDeg = 78f;
    /**
     * Ceiling for spanDeg, 0 = none. The cinema-sized zoom is meant for video
     * and the desktop stream; blowing a page of buttons up to 200 degrees just
     * pushes most of them outside the field of view.
     */
    public float maxSpanDeg = 0f;
    public float aspect = 16f / 9f;
    public float yawDeg = 0f;
    public float pitchDeg = 0f;
    public float curve = 1.0f;
    public float alpha = 1.0f;
    public boolean visible = true;
    public boolean interactive = true;
    /** Panels flagged as UI stay pinned in front of the viewer (they follow the head yaw). */
    public boolean headLocked = false;
    /**
     * True for panels showing an incoming PICTURE (desktop stream, photo,
     * video) - those obey the srcFlipX/srcFlipY switches. False for the app's
     * own web panels: mirroring their text would only ever be a bug.
     */
    public boolean flipContent = false;
    /**
     * True for the app's own furniture - the control board, the ceiling tab
     * strip, the bottom dock, the status card. Gaze dwell only ever presses
     * these: auto-clicking a website just because you read part of it is not
     * navigation, it is a trap.
     */
    public boolean uiPanel = false;
    /** Source owned by someone else (the shared camera); closing must not release it. */
    public boolean sharedSource = false;
    /**
     * Drawn last, with the depth test off, and hit-tested first: the buttons.
     * Screens go behind them whatever distance either is at - otherwise pulling
     * a window closer than the dock (the distance slider goes down to 1.2 m)
     * puts the picture in front of the controls, and the controls cannot be
     * pressed because the picture is also what the gaze ray hits first.
     */
    public boolean onTop = false;
    /**
     * Whether the "screen edge" style applies. On for screens - the desktop,
     * a video, a photo, a web page. Off for a picture that is not a screen
     * (the image overlaid on the camera), and never used for the app's own
     * button boards, which must stay readable to the last pixel.
     */
    public boolean softEdge = true;

    /**
     * Extra ring of surface outside the picture, in the same 0..1 units as the
     * texture coordinates (so 0.05 = 5% of the width / height). Only the halo
     * edge style needs it: that one draws beyond the picture's own rectangle.
     */
    private float marginX = 0f, marginY = 0f;

    private int segX = 32, segY = 16;
    private FloatBuffer verts, uvs;
    private ShortBuffer idx;
    private int idxCount;
    private boolean dirty = true;

    private float builtSpan, builtAspect, builtRadius, builtCurve;
    private float builtMarginX, builtMarginY;

    private final float[] model = new float[16];
    private final float[] mvp = new float[16];

    public Panel(int id) { this.id = id; }

    public void invalidate() { dirty = true; }

    /** See {@link #marginX}. The mesh is rebuilt on the next draw if this changed. */
    public void setMargin(float mx, float my) {
        marginX = Math.max(0f, mx);
        marginY = Math.max(0f, my);
    }

    public float arcWidth()  { return (float) (radius * Math.toRadians(spanDeg)); }
    public float height()    { return arcWidth() / Math.max(0.1f, aspect); }

    private void build() {
        float w = arcWidth();
        float h = height();
        float halfSpan = (float) Math.toRadians(spanDeg) * 0.5f;

        // With a margin there is one more row / column on every side, and the
        // ones at exactly 0 and 1 stay: the picture's own border has to be a
        // line of vertices, or the clamped texture coordinate would smear the
        // picture's last cells instead of only the ring outside it.
        boolean ring = marginX > 0f || marginY > 0f;
        int pad = ring ? 1 : 0;
        int nx = segX + 1 + pad * 2, ny = segY + 1 + pad * 2;
        float[] fxs = new float[nx], fys = new float[ny];
        for (int i = 0; i <= segX; i++) fxs[pad + i] = i / (float) segX;   // 0 left -> 1 right
        for (int j = 0; j <= segY; j++) fys[pad + j] = j / (float) segY;   // 0 top -> 1 bottom
        if (ring) {
            fxs[0] = -marginX; fxs[nx - 1] = 1f + marginX;
            fys[0] = -marginY; fys[ny - 1] = 1f + marginY;
        }

        float[] v = new float[nx * ny * 3];
        float[] t = new float[nx * ny * 2];
        int vi = 0, ti = 0;
        for (int j = 0; j < ny; j++) {
            float fy = fys[j];
            float y = (0.5f - fy) * h;
            for (int i = 0; i < nx; i++) {
                float fx = fxs[i];
                float ang = (fx - 0.5f) * 2f * halfSpan;
                // The ring sits a hair further away than the picture. It is
                // mostly transparent, and at the very same depth it would win
                // the depth test against the edge of a neighbouring window
                // drawn after it and cut a notch out of that window.
                boolean outside = fx < 0f || fx > 1f || fy < 0f || fy > 1f;
                float radius = outside ? this.radius * 1.004f : this.radius;

                float cx = (float) (radius * Math.sin(ang));
                float cz = (float) (-radius * Math.cos(ang));
                float px = (fx - 0.5f) * w;
                float pz = -radius;

                v[vi++] = cx * curve + px * (1f - curve);
                v[vi++] = y;
                v[vi++] = cz * curve + pz * (1f - curve);

                t[ti++] = fx;
                t[ti++] = fy;
            }
        }
        short[] ix = new short[(nx - 1) * (ny - 1) * 6];
        int k = 0;
        for (int j = 0; j < ny - 1; j++) {
            for (int i = 0; i < nx - 1; i++) {
                short a = (short) (j * nx + i);
                short b = (short) (j * nx + i + 1);
                short c = (short) ((j + 1) * nx + i);
                short d = (short) ((j + 1) * nx + i + 1);
                ix[k++] = a; ix[k++] = c; ix[k++] = b;
                ix[k++] = b; ix[k++] = c; ix[k++] = d;
            }
        }
        verts = GLUtil.floats(v);
        uvs = GLUtil.floats(t);
        idx = GLUtil.shorts(ix);
        idxCount = ix.length;

        builtSpan = spanDeg; builtAspect = aspect; builtRadius = radius; builtCurve = curve;
        builtMarginX = marginX; builtMarginY = marginY;
        dirty = false;
    }

    private void ensureMesh() {
        if (dirty || verts == null
                || builtSpan != spanDeg || builtAspect != aspect
                || builtRadius != radius || builtCurve != curve
                || builtMarginX != marginX || builtMarginY != marginY) {
            build();
        }
    }

    /** Model matrix: rotate the (already cylinder-shaped) mesh into place. */
    public float[] modelMatrix(float headYawDeg) {
        Matrix.setIdentityM(model, 0);
        float yaw = headLocked ? headYawDeg + yawDeg : yawDeg;
        Matrix.rotateM(model, 0, yaw, 0f, 1f, 0f);
        Matrix.rotateM(model, 0, pitchDeg, 1f, 0f, 0f);
        return model;
    }

    public void draw(int program, int aPosLoc, int aUvLoc, int uMvpLoc,
                     float[] viewProj, float headYawDeg) {
        ensureMesh();
        float[] m = modelMatrix(headYawDeg);
        Matrix.multiplyMM(mvp, 0, viewProj, 0, m, 0);
        GLES20.glUniformMatrix4fv(uMvpLoc, 1, false, mvp, 0);

        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 3, GLES20.GL_FLOAT, false, 0, verts);
        GLES20.glEnableVertexAttribArray(aUvLoc);
        GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, 0, uvs);

        GLES20.glDrawElements(GLES20.GL_TRIANGLES, idxCount, GLES20.GL_UNSIGNED_SHORT, idx);

        GLES20.glDisableVertexAttribArray(aPosLoc);
        GLES20.glDisableVertexAttribArray(aUvLoc);
    }

    /**
     * A horizontal band of the panel's own surface, as triangles in panel-local
     * space (so the caller draws it with {@link #modelMatrix}). Used for the
     * scroll pads along the top and bottom edges: they have to sit exactly on
     * the curved surface, at the exact place the gaze hit-test calls the edge,
     * or the button and the thing it does are in different places.
     *
     * @return vertex count written; 3 floats each, GL_TRIANGLES.
     */
    public int bandVerts(float v0, float v1, int segs, float[] out) {
        if (out.length < segs * 18) return 0;
        float w = arcWidth();
        float h = height();
        float halfSpan = (float) Math.toRadians(spanDeg) * 0.5f;
        int i = 0;
        for (int k = 0; k < segs; k++) {
            float fx0 = k / (float) segs, fx1 = (k + 1) / (float) segs;
            i = corner(out, i, fx0, v0, halfSpan, w, h);
            i = corner(out, i, fx1, v0, halfSpan, w, h);
            i = corner(out, i, fx1, v1, halfSpan, w, h);
            i = corner(out, i, fx0, v0, halfSpan, w, h);
            i = corner(out, i, fx1, v1, halfSpan, w, h);
            i = corner(out, i, fx0, v1, halfSpan, w, h);
        }
        return i / 3;
    }

    /** One point of the panel surface at (fx, fv), both 0..1. */
    private int corner(float[] out, int i, float fx, float fv,
                       float halfSpan, float w, float h) {
        float ang = (fx - 0.5f) * 2f * halfSpan;
        float cx = (float) (radius * Math.sin(ang));
        float cz = (float) (-radius * Math.cos(ang));
        float px = (fx - 0.5f) * w;
        float pz = -radius;
        // A hair towards the eye, so the pad is never swallowed by the panel it
        // sits on.
        float lift = 0.994f;
        out[i++] = (cx * curve + px * (1f - curve)) * lift;
        out[i++] = (0.5f - fv) * h;
        out[i++] = (cz * curve + pz * (1f - curve)) * lift;
        return i;
    }

    /**
     * Intersects a gaze ray (origin at eye, direction in world space) with this panel.
     * Returns {u, v} in 0..1 or null when the ray misses.
     */
    public float[] hit(float dx, float dy, float dz, float headYawDeg) {
        return hit(0f, 0f, 0f, dx, dy, dz, headYawDeg);
    }

    /**
     * Same, from an eye that is not at the origin.
     *
     * Once the viewer can move (position tracking), the ray no longer starts at
     * the centre of the cylinder, so "distance to the surface" stops being
     * radius/|horizontal| and becomes a quadratic. Skipping that would leave the
     * cursor pointing at one button while the eye is looking at another - a
     * half-metre of lean is about ten degrees at three metres.
     */
    public float[] hit(float ox, float oy, float oz,
                       float dx, float dy, float dz, float headYawDeg) {
        float yaw = headLocked ? headYawDeg + yawDeg : yawDeg;

        // Move the ray - origin AND direction - into panel-local space.
        float ry = (float) Math.toRadians(-yaw);
        float cy = (float) Math.cos(ry), sy = (float) Math.sin(ry);
        float lx = dx * cy + dz * sy;
        float lz = -dx * sy + dz * cy;
        float ly = dy;
        float px = ox * cy + oz * sy;
        float pz = -ox * sy + oz * cy;
        float py = oy;

        float rp = (float) Math.toRadians(-pitchDeg);
        float cp = (float) Math.cos(rp), sp = (float) Math.sin(rp);
        float ny = ly * cp - lz * sp;
        float nz = ly * sp + lz * cp;
        ly = ny; lz = nz;
        float qy = py * cp - pz * sp;
        float qz = py * sp + pz * cp;
        py = qy; pz = qz;

        float h = height();
        float u, v;

        if (curve > 0.5f) {
            // |(p + t d)| in the xz plane == radius
            float a = lx * lx + lz * lz;
            if (a < 1e-9f) return null;
            float b = 2f * (px * lx + pz * lz);
            float c = px * px + pz * pz - radius * radius;
            float disc = b * b - 4f * a * c;
            if (disc < 0f) return null;
            float sq = (float) Math.sqrt(disc);
            float t = (-b + sq) / (2f * a);                 // the far side: in front
            if (t <= 1e-4f) {
                t = (-b - sq) / (2f * a);
                if (t <= 1e-4f) return null;
            }
            float hx = px + lx * t, hy = py + ly * t, hz = pz + lz * t;
            if (hz >= -1e-4f && Math.abs(hx) < 1e-4f) return null;
            float ang = (float) Math.atan2(hx, -hz);
            float halfSpan = (float) Math.toRadians(spanDeg) * 0.5f;
            if (ang < -halfSpan || ang > halfSpan) return null;
            if (hy < -h * 0.5f || hy > h * 0.5f) return null;
            u = (ang + halfSpan) / (2f * halfSpan);
            v = 0.5f - hy / h;
        } else {
            if (lz >= -1e-6f) return null;
            float t = (-radius - pz) / lz;                   // plane z = -radius
            if (t <= 0f) return null;
            float hx = px + lx * t, hy = py + ly * t;
            float w = arcWidth();
            if (hx < -w * 0.5f || hx > w * 0.5f) return null;
            if (hy < -h * 0.5f || hy > h * 0.5f) return null;
            u = hx / w + 0.5f;
            v = 0.5f - hy / h;
        }
        return new float[]{u, v};
    }
}
