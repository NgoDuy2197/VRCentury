package com.dsoft.vrcentury.gl;

import android.opengl.GLES20;

import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * Inward-facing UV sphere used for 360/180 photo and video backgrounds,
 * and for the procedural "void grid" environment.
 */
public class SphereMesh {

    private final FloatBuffer verts;
    private final FloatBuffer uvs;
    private final ShortBuffer idx;
    private final int idxCount;

    public SphereMesh(float radius, int rings, int sectors, float horizontalSpanDeg) {
        int nr = rings + 1, ns = sectors + 1;
        float[] v = new float[nr * ns * 3];
        float[] t = new float[nr * ns * 2];
        int vi = 0, ti = 0;

        double span = Math.toRadians(horizontalSpanDeg);
        double start = -span / 2.0;

        for (int r = 0; r < nr; r++) {
            double phi = Math.PI * r / rings;             // 0 top .. PI bottom
            double sinPhi = Math.sin(phi), cosPhi = Math.cos(phi);
            for (int s = 0; s < ns; s++) {
                double theta = start + span * s / sectors;
                double x = sinPhi * Math.sin(theta);
                double y = cosPhi;
                double z = -sinPhi * Math.cos(theta);
                v[vi++] = (float) (x * radius);
                v[vi++] = (float) (y * radius);
                v[vi++] = (float) (z * radius);
                t[ti++] = s / (float) sectors;
                t[ti++] = r / (float) rings;
            }
        }

        short[] ix = new short[rings * sectors * 6];
        int k = 0;
        for (int r = 0; r < rings; r++) {
            for (int s = 0; s < sectors; s++) {
                short a = (short) (r * ns + s);
                short b = (short) (r * ns + s + 1);
                short c = (short) ((r + 1) * ns + s);
                short d = (short) ((r + 1) * ns + s + 1);
                // wound so the inside faces the viewer
                ix[k++] = a; ix[k++] = b; ix[k++] = c;
                ix[k++] = b; ix[k++] = d; ix[k++] = c;
            }
        }

        verts = GLUtil.floats(v);
        uvs = GLUtil.floats(t);
        idx = GLUtil.shorts(ix);
        idxCount = ix.length;
    }

    /** Positions only, for shaders that do not sample a texture. */
    public void drawPositions(int aPosLoc) {
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 3, GLES20.GL_FLOAT, false, 0, verts);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, idxCount, GLES20.GL_UNSIGNED_SHORT, idx);
        GLES20.glDisableVertexAttribArray(aPosLoc);
    }

    public void draw(int aPosLoc, int aUvLoc) {
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 3, GLES20.GL_FLOAT, false, 0, verts);
        GLES20.glEnableVertexAttribArray(aUvLoc);
        GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, 0, uvs);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, idxCount, GLES20.GL_UNSIGNED_SHORT, idx);
        GLES20.glDisableVertexAttribArray(aPosLoc);
        GLES20.glDisableVertexAttribArray(aUvLoc);
    }
}
