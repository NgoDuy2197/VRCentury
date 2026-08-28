package com.dsoft.vrcentury.gl;

import android.opengl.GLES20;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.FloatBuffer;

/**
 * A Wavefront .obj model, parsed by hand.
 *
 * The project has no external dependencies, and .obj is the one 3D format that
 * is plain text and self-contained: vertices, normals, faces. Materials and
 * textures are ignored - the model is drawn in one colour with a single
 * directional light, which is enough to read its shape. Anything referencing an
 * .mtl or a texture atlas still loads; it just comes out plain.
 *
 * Everything is normalised into a unit cube centred on the origin, so a model
 * authored in millimetres and one authored in metres both arrive the same size
 * and the caller only has to decide how big to draw it.
 *
 * Parsing is pure Java arrays and can run off the GL thread; the buffers it
 * produces are client-side, so there is nothing to upload and no GL object to
 * own.
 */
public final class ObjModel {

    /** Hard ceiling, so a 300 MB scan cannot take the app down with it. */
    private static final int MAX_TRIS = 120000;

    private final FloatBuffer positions;
    private final FloatBuffer normals;
    private final int vertexCount;
    private final int triangleCount;
    private final boolean truncated;

    private ObjModel(float[] pos, float[] nrm, int floats, int tris, boolean truncated) {
        this.positions = GLUtil.floats(java.util.Arrays.copyOf(pos, floats));
        this.normals = GLUtil.floats(java.util.Arrays.copyOf(nrm, floats));
        this.vertexCount = floats / 3;
        this.triangleCount = tris;
        this.truncated = truncated;
    }

    public int triangleCount() { return triangleCount; }
    public boolean truncated() { return truncated; }

    public void draw(int aPos, int aNormal) {
        positions.position(0);
        normals.position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glEnableVertexAttribArray(aNormal);
        GLES20.glVertexAttribPointer(aNormal, 3, GLES20.GL_FLOAT, false, 0, normals);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, vertexCount);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aNormal);
    }

    /** Growable float array; ArrayList&lt;Float&gt; on a million vertices is not an option. */
    private static final class Floats {
        float[] a = new float[3072];
        int n = 0;

        void add(float v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, a.length * 2);
            a[n++] = v;
        }

        float get(int i) { return a[i]; }
    }

    /**
     * @return the model, or null when the stream holds no usable triangles.
     */
    public static ObjModel parse(InputStream in) throws IOException {
        Floats vs = new Floats();          // v  x y z
        Floats vns = new Floats();         // vn x y z
        // Faces are kept as indices first, because .obj may declare all its
        // vertices before any face and may index them from either end.
        Floats fpos = new Floats();
        Floats fnrm = new Floats();
        int tris = 0;
        boolean truncated = false;

        BufferedReader r = new BufferedReader(new InputStreamReader(in), 1 << 16);
        String line;
        int[] vi = new int[64];
        int[] ni = new int[64];
        while ((line = r.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            if (line.startsWith("v ")) {
                addTriple(line, 2, vs);
            } else if (line.startsWith("vn ")) {
                addTriple(line, 3, vns);
            } else if (line.startsWith("f ")) {
                if (tris >= MAX_TRIS) { truncated = true; continue; }
                int count = 0;
                int i = 2, len = line.length();
                while (i < len && count < vi.length) {
                    while (i < len && line.charAt(i) == ' ') i++;
                    int start = i;
                    while (i < len && line.charAt(i) != ' ') i++;
                    if (i <= start) break;
                    String tok = line.substring(start, i);
                    int s1 = tok.indexOf('/');
                    int vIdx, nIdx = 0;
                    if (s1 < 0) {
                        vIdx = intOf(tok);
                    } else {
                        vIdx = intOf(tok.substring(0, s1));
                        int s2 = tok.indexOf('/', s1 + 1);
                        nIdx = s2 < 0 ? 0 : intOf(tok.substring(s2 + 1));
                    }
                    vi[count] = vIdx;
                    ni[count] = nIdx;
                    count++;
                }
                // Fan-triangulate whatever polygon this was.
                for (int k = 2; k < count && tris < MAX_TRIS; k++) {
                    if (!emit(vs, vns, fpos, fnrm, vi[0], vi[k - 1], vi[k],
                              ni[0], ni[k - 1], ni[k])) continue;
                    tris++;
                }
                if (tris >= MAX_TRIS) truncated = true;
            }
        }
        if (tris == 0) return null;

        normalise(fpos);
        return new ObjModel(fpos.a, fnrm.a, fpos.n, tris, truncated);
    }

    /** Appends one triangle, resolving .obj's 1-based (or negative) indices. */
    private static boolean emit(Floats vs, Floats vns, Floats pos, Floats nrm,
                                int a, int b, int c, int na, int nb, int nc) {
        int va = resolve(a, vs.n / 3), vb = resolve(b, vs.n / 3), vc = resolve(c, vs.n / 3);
        if (va < 0 || vb < 0 || vc < 0) return false;

        float ax = vs.get(va * 3), ay = vs.get(va * 3 + 1), az = vs.get(va * 3 + 2);
        float bx = vs.get(vb * 3), by = vs.get(vb * 3 + 1), bz = vs.get(vb * 3 + 2);
        float cx = vs.get(vc * 3), cy = vs.get(vc * 3 + 1), cz = vs.get(vc * 3 + 2);

        // Face normal, used whenever the file did not supply per-vertex ones.
        float ux = bx - ax, uy = by - ay, uz = bz - az;
        float wx = cx - ax, wy = cy - ay, wz = cz - az;
        float fx = uy * wz - uz * wy, fy = uz * wx - ux * wz, fz = ux * wy - uy * wx;
        float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (fl < 1e-12f) return false;                 // degenerate
        fx /= fl; fy /= fl; fz /= fl;

        int nCount = vns.n / 3;
        put(pos, ax, ay, az); putNormal(nrm, vns, resolve(na, nCount), fx, fy, fz);
        put(pos, bx, by, bz); putNormal(nrm, vns, resolve(nb, nCount), fx, fy, fz);
        put(pos, cx, cy, cz); putNormal(nrm, vns, resolve(nc, nCount), fx, fy, fz);
        return true;
    }

    private static void put(Floats f, float x, float y, float z) {
        f.add(x); f.add(y); f.add(z);
    }

    private static void putNormal(Floats out, Floats vns, int idx,
                                  float fx, float fy, float fz) {
        if (idx >= 0 && idx * 3 + 2 < vns.n) {
            out.add(vns.get(idx * 3));
            out.add(vns.get(idx * 3 + 1));
            out.add(vns.get(idx * 3 + 2));
        } else {
            out.add(fx); out.add(fy); out.add(fz);
        }
    }

    /** .obj indices are 1-based; negative counts back from the end. 0 = absent. */
    private static int resolve(int idx, int count) {
        if (idx == 0 || count == 0) return -1;
        int i = idx > 0 ? idx - 1 : count + idx;
        return (i >= 0 && i < count) ? i : -1;
    }

    /** Centre on the origin and scale the longest side to 1. */
    private static void normalise(Floats pos) {
        if (pos.n < 3) return;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i + 2 < pos.n; i += 3) {
            float x = pos.a[i], y = pos.a[i + 1], z = pos.a[i + 2];
            if (x < minX) minX = x; if (x > maxX) maxX = x;
            if (y < minY) minY = y; if (y > maxY) maxY = y;
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
        }
        float cx = (minX + maxX) * 0.5f, cy = (minY + maxY) * 0.5f, cz = (minZ + maxZ) * 0.5f;
        float ext = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        float k = ext > 1e-6f ? 1f / ext : 1f;
        for (int i = 0; i + 2 < pos.n; i += 3) {
            pos.a[i] = (pos.a[i] - cx) * k;
            pos.a[i + 1] = (pos.a[i + 1] - cy) * k;
            pos.a[i + 2] = (pos.a[i + 2] - cz) * k;
        }
    }

    private static void addTriple(String line, int from, Floats out) {
        int i = from, len = line.length(), got = 0;
        while (i < len && got < 3) {
            while (i < len && line.charAt(i) == ' ') i++;
            int start = i;
            while (i < len && line.charAt(i) != ' ') i++;
            if (i <= start) break;
            out.add(floatOf(line.substring(start, i)));
            got++;
        }
        while (got++ < 3) out.add(0f);
    }

    private static float floatOf(String s) {
        try {
            return Float.parseFloat(s);
        } catch (NumberFormatException e) {
            return 0f;
        }
    }

    private static int intOf(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
