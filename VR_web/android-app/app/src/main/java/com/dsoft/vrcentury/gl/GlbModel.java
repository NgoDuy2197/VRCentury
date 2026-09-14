package com.dsoft.vrcentury.gl;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A glTF 2.0 model in a .glb file: geometry AND its textures, in one file.
 *
 * Parsed by hand, like everything else here - glTF's binary container is a
 * header, a JSON chunk and a blob, and the JSON parser is already in the
 * framework (org.json), so this needs no library either.
 *
 * What it reads: every triangle primitive of every mesh reachable from the
 * scene, with POSITION, NORMAL and TEXCOORD_0, node transforms flattened into
 * the vertices, plus each material's base colour and base colour texture (any
 * image the file carries itself, or a data: URI). Normals are computed per face
 * when the file has none.
 *
 * What it does not read: animation, skinning, morph targets, cameras, lights,
 * KHR_draco compression, and any texture or buffer stored as a separate file
 * next to the .glb - a single file is the point.
 *
 * It is also the shape every textured model ends up in: {@link FbxModel} reads
 * a completely different container and hands its parts to {@link #of}, so the
 * renderer has one textured-model type to draw rather than one per format.
 */
public final class GlbModel {

    private static final String TAG = "GlbModel";

    /** Component types, from the spec. */
    private static final int BYTE = 5120, UBYTE = 5121, SHORT = 5122,
            USHORT = 5123, UINT = 5125, FLOAT = 5126;

    /** One draw call: a triangle list with one material. */
    public static final class Part {
        public FloatBuffer pos, nrm, uv;
        public ShortBuffer idx;          // null = draw arrays
        public int vertexCount;          // vertices in pos
        public int indexCount;
        public final float[] color = {1f, 1f, 1f, 1f};
        public Bitmap texture;           // null = flat colour
        public int texId = 0;            // uploaded lazily, on the GL thread
    }

    private final List<Part> parts = new ArrayList<>();
    private boolean truncated = false;

    public List<Part> parts() { return parts; }
    public boolean truncated() { return truncated; }
    public int triangleCount() {
        int n = 0;
        for (Part p : parts) n += (p.idx != null ? p.indexCount : p.vertexCount) / 3;
        return n;
    }
    public boolean hasTexture() {
        for (Part p : parts) if (p.texture != null || p.texId != 0) return true;
        return false;
    }

    // ---- drawing ---------------------------------------------------------

    /** Uploads any texture that has not reached the GPU yet. GL thread only. */
    private void ensureTextures() {
        for (Part p : parts) {
            if (p.texId != 0 || p.texture == null) continue;
            p.texId = GLUtil.newTexture2D();
            GLUtil.upload(p.texId, p.texture);
            p.texture.recycle();
            p.texture = null;
        }
    }

    public void draw(int aPos, int aNormal, int aUv, int uColor, int uHasTex, int uTex) {
        ensureTextures();
        for (Part p : parts) {
            if (p.pos == null) continue;
            GLES20.glUniform4f(uColor, p.color[0], p.color[1], p.color[2], p.color[3]);

            boolean tex = p.texId != 0 && p.uv != null;
            GLES20.glUniform1f(uHasTex, tex ? 1f : 0f);
            if (tex) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, p.texId);
                GLES20.glUniform1i(uTex, 0);
            }

            p.pos.position(0);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, p.pos);

            if (p.nrm != null) {
                p.nrm.position(0);
                GLES20.glEnableVertexAttribArray(aNormal);
                GLES20.glVertexAttribPointer(aNormal, 3, GLES20.GL_FLOAT, false, 0, p.nrm);
            }
            if (p.uv != null) {
                p.uv.position(0);
                GLES20.glEnableVertexAttribArray(aUv);
                GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, p.uv);
            }

            if (p.idx != null) {
                p.idx.position(0);
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, p.indexCount,
                        GLES20.GL_UNSIGNED_SHORT, p.idx);
            } else {
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, p.vertexCount);
            }

            GLES20.glDisableVertexAttribArray(aPos);
            if (p.nrm != null) GLES20.glDisableVertexAttribArray(aNormal);
            if (p.uv != null) GLES20.glDisableVertexAttribArray(aUv);
        }
    }

    public void release() {
        for (Part p : parts) {
            if (p.texId != 0) { GLUtil.deleteTexture(p.texId); p.texId = 0; }
            if (p.texture != null) { p.texture.recycle(); p.texture = null; }
        }
        parts.clear();
    }

    // ---- parsing ---------------------------------------------------------

    /**
     * Wraps parts produced by another reader - .fbx, which is a completely
     * different container but ends in exactly this: triangle lists, each with a
     * colour and maybe a texture. Normalising, uploading and drawing are shared
     * from here on, so the renderer only ever sees one kind of textured model.
     *
     * @return the model, or null when none of the parts are drawable.
     */
    public static GlbModel of(List<Part> parts, boolean truncated) {
        GlbModel out = new GlbModel();
        for (Part p : parts) {
            if (p != null && p.pos != null && p.vertexCount >= 3) out.parts.add(p);
        }
        if (out.parts.isEmpty()) return null;
        out.truncated = truncated;
        out.normalise();
        return out;
    }

    /** @return the model, or null when the stream holds nothing drawable. */
    public static GlbModel parse(InputStream in) throws IOException {
        byte[] all = readAll(in);
        if (all.length < 20) return null;

        ByteBuffer bb = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt();
        if (magic != 0x46546C67) {          // "glTF"
            Log.w(TAG, "not a glb container");
            return null;
        }
        bb.getInt();                         // version
        bb.getInt();                         // total length

        String json = null;
        byte[] bin = null;
        while (bb.remaining() >= 8) {
            int len = bb.getInt();
            int type = bb.getInt();
            if (len < 0 || len > bb.remaining()) break;
            byte[] chunk = new byte[len];
            bb.get(chunk);
            if (type == 0x4E4F534A) {
                // The spec pads this chunk with spaces; exporters exist that pad
                // with zeros instead, and a JSON reader refuses either as
                // trailing garbage. Cut whatever it is.
                String raw = new String(chunk, "UTF-8");
                int end = raw.length();
                while (end > 0) {
                    char c = raw.charAt(end - 1);
                    if (c == ' ' || c == 0 || c == '\n' || c == '\r' || c == '\t') end--;
                    else break;
                }
                json = raw.substring(0, end);
            }
            else if (type == 0x004E4942) bin = chunk;                     // BIN
            int pad = (4 - (len & 3)) & 3;
            bb.position(Math.min(bb.limit(), bb.position() + pad));
        }
        if (json == null) return null;

        try {
            return build(new JSONObject(json), bin);
        } catch (Exception e) {
            Log.w(TAG, "glb parse failed", e);
            return null;
        }
    }

    private static GlbModel build(JSONObject g, byte[] bin) throws Exception {
        GlbModel out = new GlbModel();

        JSONArray accessors = g.optJSONArray("accessors");
        JSONArray views = g.optJSONArray("bufferViews");
        JSONArray buffers = g.optJSONArray("buffers");
        JSONArray meshes = g.optJSONArray("meshes");
        JSONArray nodes = g.optJSONArray("nodes");
        if (accessors == null || views == null || meshes == null) return null;

        byte[][] bufferData = new byte[buffers == null ? 0 : buffers.length()][];
        for (int i = 0; i < bufferData.length; i++) {
            JSONObject b = buffers.getJSONObject(i);
            String uri = b.optString("uri", "");
            if (uri.isEmpty()) {
                bufferData[i] = bin;                       // the GLB's own blob
            } else if (uri.startsWith("data:")) {
                int comma = uri.indexOf(',');
                bufferData[i] = comma < 0 ? null
                        : Base64.decode(uri.substring(comma + 1), Base64.DEFAULT);
            } else {
                Log.w(TAG, "buffer in a separate file, ignored: " + uri);
            }
        }

        // ---- which nodes to walk, and with what transform ----
        float[] identity = new float[16];
        Matrix.setIdentityM(identity, 0);
        List<int[]> roots = new ArrayList<>();
        JSONArray scenes = g.optJSONArray("scenes");
        int sceneIdx = g.optInt("scene", 0);
        if (scenes != null && sceneIdx < scenes.length()) {
            JSONArray rn = scenes.getJSONObject(sceneIdx).optJSONArray("nodes");
            for (int i = 0; rn != null && i < rn.length(); i++) roots.add(new int[]{rn.getInt(i)});
        }
        if (roots.isEmpty() && nodes != null) {
            for (int i = 0; i < nodes.length(); i++) roots.add(new int[]{i});
        }

        for (int[] r : roots) {
            walk(out, g, nodes, meshes, accessors, views, bufferData, r[0], identity, 0);
        }
        if (out.parts.isEmpty()) return null;

        out.normalise();
        return out;
    }

    /** Depth-first through the node tree, multiplying transforms as it goes. */
    private static void walk(GlbModel out, JSONObject g, JSONArray nodes, JSONArray meshes,
                             JSONArray accessors, JSONArray views, byte[][] bufs,
                             int nodeIdx, float[] parent, int depth) throws Exception {
        if (nodes == null || nodeIdx < 0 || nodeIdx >= nodes.length() || depth > 32) return;
        JSONObject n = nodes.getJSONObject(nodeIdx);

        float[] local = new float[16];
        JSONArray m = n.optJSONArray("matrix");
        if (m != null && m.length() == 16) {
            for (int i = 0; i < 16; i++) local[i] = (float) m.getDouble(i);   // column major
        } else {
            Matrix.setIdentityM(local, 0);
            JSONArray t = n.optJSONArray("translation");
            JSONArray r = n.optJSONArray("rotation");
            JSONArray s = n.optJSONArray("scale");
            if (t != null) Matrix.translateM(local, 0,
                    (float) t.getDouble(0), (float) t.getDouble(1), (float) t.getDouble(2));
            if (r != null) {
                // quaternion x,y,z,w -> matrix, then multiply in
                float x = (float) r.getDouble(0), y = (float) r.getDouble(1);
                float z = (float) r.getDouble(2), w = (float) r.getDouble(3);
                float[] q = {
                        1 - 2 * (y * y + z * z), 2 * (x * y + z * w), 2 * (x * z - y * w), 0,
                        2 * (x * y - z * w), 1 - 2 * (x * x + z * z), 2 * (y * z + x * w), 0,
                        2 * (x * z + y * w), 2 * (y * z - x * w), 1 - 2 * (x * x + y * y), 0,
                        0, 0, 0, 1};
                float[] tmp = new float[16];
                Matrix.multiplyMM(tmp, 0, local, 0, q, 0);
                System.arraycopy(tmp, 0, local, 0, 16);
            }
            if (s != null) Matrix.scaleM(local, 0,
                    (float) s.getDouble(0), (float) s.getDouble(1), (float) s.getDouble(2));
        }

        float[] world = new float[16];
        Matrix.multiplyMM(world, 0, parent, 0, local, 0);

        if (n.has("mesh")) {
            readMesh(out, g, meshes.getJSONObject(n.getInt("mesh")),
                    accessors, views, bufs, world);
        }
        JSONArray kids = n.optJSONArray("children");
        for (int i = 0; kids != null && i < kids.length(); i++) {
            walk(out, g, nodes, meshes, accessors, views, bufs, kids.getInt(i), world, depth + 1);
        }
    }

    private static void readMesh(GlbModel out, JSONObject g, JSONObject mesh,
                                 JSONArray accessors, JSONArray views, byte[][] bufs,
                                 float[] world) throws Exception {
        JSONArray prims = mesh.optJSONArray("primitives");
        for (int i = 0; prims != null && i < prims.length(); i++) {
            JSONObject prim = prims.getJSONObject(i);
            if (prim.optInt("mode", 4) != 4) continue;          // triangles only
            JSONObject attrs = prim.optJSONObject("attributes");
            if (attrs == null || !attrs.has("POSITION")) continue;

            float[] pos = readFloats(accessors, views, bufs, attrs.getInt("POSITION"), 3);
            if (pos == null || pos.length < 9) continue;
            float[] nrm = attrs.has("NORMAL")
                    ? readFloats(accessors, views, bufs, attrs.getInt("NORMAL"), 3) : null;
            float[] uv = attrs.has("TEXCOORD_0")
                    ? readFloats(accessors, views, bufs, attrs.getInt("TEXCOORD_0"), 2) : null;
            int[] index = prim.has("indices")
                    ? readInts(accessors, views, bufs, prim.getInt("indices")) : null;

            // Node transform baked in: one flat model is cheaper to draw than a
            // matrix per part, and nothing here animates.
            float[] p4 = new float[4];
            for (int v = 0; v + 2 < pos.length; v += 3) {
                p4[0] = pos[v]; p4[1] = pos[v + 1]; p4[2] = pos[v + 2]; p4[3] = 1f;
                float[] r = new float[4];
                Matrix.multiplyMV(r, 0, world, 0, p4, 0);
                pos[v] = r[0]; pos[v + 1] = r[1]; pos[v + 2] = r[2];
            }
            if (nrm != null) {
                for (int v = 0; v + 2 < nrm.length; v += 3) {
                    p4[0] = nrm[v]; p4[1] = nrm[v + 1]; p4[2] = nrm[v + 2]; p4[3] = 0f;
                    float[] r = new float[4];
                    Matrix.multiplyMV(r, 0, world, 0, p4, 0);
                    float len = (float) Math.sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2]);
                    if (len < 1e-8f) len = 1f;
                    nrm[v] = r[0] / len; nrm[v + 1] = r[1] / len; nrm[v + 2] = r[2] / len;
                }
            }

            Part part = new Part();
            // GLES2 index buffers are 16-bit, so a primitive with more vertices
            // than that gets expanded into a plain triangle list instead.
            boolean expand = index != null && pos.length / 3 > 65535;
            if (index != null && !expand) {
                short[] s = new short[index.length];
                for (int k = 0; k < index.length; k++) s[k] = (short) index[k];
                part.idx = GLUtil.shorts(s);
                part.indexCount = index.length;
                part.pos = GLUtil.floats(pos);
                part.nrm = nrm != null ? GLUtil.floats(nrm) : GLUtil.floats(faceNormals(pos, null));
                if (uv != null) part.uv = GLUtil.floats(uv);
                part.vertexCount = pos.length / 3;
            } else {
                float[] fp = expandArray(pos, index, 3);
                float[] fn = nrm != null ? expandArray(nrm, index, 3) : faceNormals(fp, null);
                float[] fu = uv != null ? expandArray(uv, index, 2) : null;
                part.pos = GLUtil.floats(fp);
                part.nrm = GLUtil.floats(fn);
                if (fu != null) part.uv = GLUtil.floats(fu);
                part.vertexCount = fp.length / 3;
                if (expand) out.truncated = false;
            }

            readMaterial(part, g, prim, views, bufs);
            out.parts.add(part);
        }
    }

    /** Base colour and base colour texture. Anything else in the PBR set is ignored. */
    private static void readMaterial(Part part, JSONObject g, JSONObject prim,
                                     JSONArray views, byte[][] bufs) {
        try {
            if (!prim.has("material")) return;
            JSONArray materials = g.optJSONArray("materials");
            if (materials == null) return;
            JSONObject mat = materials.getJSONObject(prim.getInt("material"));
            JSONObject pbr = mat.optJSONObject("pbrMetallicRoughness");
            if (pbr == null) return;

            JSONArray bc = pbr.optJSONArray("baseColorFactor");
            if (bc != null && bc.length() >= 4) {
                for (int i = 0; i < 4; i++) part.color[i] = (float) bc.getDouble(i);
            }

            JSONObject bct = pbr.optJSONObject("baseColorTexture");
            if (bct == null) return;
            JSONArray textures = g.optJSONArray("textures");
            JSONArray images = g.optJSONArray("images");
            if (textures == null || images == null) return;
            JSONObject t = textures.getJSONObject(bct.getInt("index"));
            if (!t.has("source")) return;
            JSONObject img = images.getJSONObject(t.getInt("source"));

            byte[] data = null;
            if (img.has("bufferView")) {
                data = viewBytes(views, bufs, img.getInt("bufferView"));
            } else {
                String uri = img.optString("uri", "");
                if (uri.startsWith("data:")) {
                    int comma = uri.indexOf(',');
                    if (comma > 0) data = Base64.decode(uri.substring(comma + 1), Base64.DEFAULT);
                } else if (!uri.isEmpty()) {
                    Log.w(TAG, "texture in a separate file, ignored: " + uri);
                }
            }
            if (data == null) return;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inScaled = false;
            part.texture = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Exception e) {
            Log.w(TAG, "material failed", e);
        }
    }

    // ---- accessors -------------------------------------------------------

    private static byte[] viewBytes(JSONArray views, byte[][] bufs, int viewIdx) throws Exception {
        JSONObject v = views.getJSONObject(viewIdx);
        int buf = v.optInt("buffer", 0);
        if (buf >= bufs.length || bufs[buf] == null) return null;
        int off = v.optInt("byteOffset", 0);
        int len = v.optInt("byteLength", 0);
        if (off < 0 || len <= 0 || off + len > bufs[buf].length) return null;
        byte[] out = new byte[len];
        System.arraycopy(bufs[buf], off, out, 0, len);
        return out;
    }

    /** Reads a VEC2/VEC3 float accessor, honouring byteStride and integer types. */
    private static float[] readFloats(JSONArray accessors, JSONArray views, byte[][] bufs,
                                      int accIdx, int comps) throws Exception {
        JSONObject a = accessors.getJSONObject(accIdx);
        int count = a.optInt("count", 0);
        if (count <= 0 || !a.has("bufferView")) return null;
        JSONObject v = views.getJSONObject(a.getInt("bufferView"));
        int buf = v.optInt("buffer", 0);
        if (buf >= bufs.length || bufs[buf] == null) return null;
        ByteBuffer bb = ByteBuffer.wrap(bufs[buf]).order(ByteOrder.LITTLE_ENDIAN);

        int compType = a.optInt("componentType", FLOAT);
        int compSize = sizeOf(compType);
        int base = v.optInt("byteOffset", 0) + a.optInt("byteOffset", 0);
        int stride = v.optInt("byteStride", 0);
        if (stride <= 0) stride = compSize * comps;
        boolean norm = a.optBoolean("normalized", false);

        float[] out = new float[count * comps];
        for (int i = 0; i < count; i++) {
            int p = base + i * stride;
            for (int c = 0; c < comps; c++) {
                int at = p + c * compSize;
                if (at + compSize > bufs[buf].length) return out;
                out[i * comps + c] = readComp(bb, at, compType, norm);
            }
        }
        return out;
    }

    private static int[] readInts(JSONArray accessors, JSONArray views, byte[][] bufs,
                                  int accIdx) throws Exception {
        JSONObject a = accessors.getJSONObject(accIdx);
        int count = a.optInt("count", 0);
        if (count <= 0 || !a.has("bufferView")) return null;
        JSONObject v = views.getJSONObject(a.getInt("bufferView"));
        int buf = v.optInt("buffer", 0);
        if (buf >= bufs.length || bufs[buf] == null) return null;
        ByteBuffer bb = ByteBuffer.wrap(bufs[buf]).order(ByteOrder.LITTLE_ENDIAN);

        int compType = a.optInt("componentType", USHORT);
        int compSize = sizeOf(compType);
        int base = v.optInt("byteOffset", 0) + a.optInt("byteOffset", 0);
        int stride = v.optInt("byteStride", 0);
        if (stride <= 0) stride = compSize;

        int[] out = new int[count];
        for (int i = 0; i < count; i++) {
            int at = base + i * stride;
            if (at + compSize > bufs[buf].length) return out;
            switch (compType) {
                case UBYTE: out[i] = bb.get(at) & 0xFF; break;
                case USHORT: out[i] = bb.getShort(at) & 0xFFFF; break;
                case UINT: out[i] = bb.getInt(at); break;
                case SHORT: out[i] = bb.getShort(at); break;
                default: out[i] = bb.get(at); break;
            }
        }
        return out;
    }

    private static float readComp(ByteBuffer bb, int at, int type, boolean norm) {
        switch (type) {
            case FLOAT: return bb.getFloat(at);
            case UBYTE: { int u = bb.get(at) & 0xFF; return norm ? u / 255f : u; }
            case BYTE: { int b = bb.get(at); return norm ? Math.max(-1f, b / 127f) : b; }
            case USHORT: { int u = bb.getShort(at) & 0xFFFF; return norm ? u / 65535f : u; }
            case SHORT: { int sh = bb.getShort(at); return norm ? Math.max(-1f, sh / 32767f) : sh; }
            case UINT: return bb.getInt(at);
            default: return 0f;
        }
    }

    private static int sizeOf(int compType) {
        switch (compType) {
            case BYTE: case UBYTE: return 1;
            case SHORT: case USHORT: return 2;
            default: return 4;
        }
    }

    /** index != null: gather; index == null: copy. */
    private static float[] expandArray(float[] src, int[] index, int comps) {
        if (index == null) return src;
        float[] out = new float[index.length * comps];
        for (int i = 0; i < index.length; i++) {
            int s = index[i] * comps;
            for (int c = 0; c < comps; c++) {
                out[i * comps + c] = (s + c < src.length) ? src[s + c] : 0f;
            }
        }
        return out;
    }

    /** Flat normals for a plain triangle list, when the file supplied none. */
    private static float[] faceNormals(float[] pos, float[] unused) {
        float[] out = new float[pos.length];
        for (int t = 0; t + 8 < pos.length; t += 9) {
            float ux = pos[t + 3] - pos[t], uy = pos[t + 4] - pos[t + 1], uz = pos[t + 5] - pos[t + 2];
            float wx = pos[t + 6] - pos[t], wy = pos[t + 7] - pos[t + 1], wz = pos[t + 8] - pos[t + 2];
            float nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1e-9f) { nx = 0; ny = 1; nz = 0; len = 1; }
            for (int k = 0; k < 3; k++) {
                out[t + k * 3] = nx / len;
                out[t + k * 3 + 1] = ny / len;
                out[t + k * 3 + 2] = nz / len;
            }
        }
        return out;
    }

    /** Centre on the origin and scale the longest side to 1, over ALL parts. */
    private void normalise() {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (Part p : parts) {
            FloatBuffer b = p.pos;
            if (b == null) continue;
            for (int i = 0; i + 2 < b.capacity(); i += 3) {
                float x = b.get(i), y = b.get(i + 1), z = b.get(i + 2);
                if (x < minX) minX = x; if (x > maxX) maxX = x;
                if (y < minY) minY = y; if (y > maxY) maxY = y;
                if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
            }
        }
        if (minX > maxX) return;
        float cx = (minX + maxX) * 0.5f, cy = (minY + maxY) * 0.5f, cz = (minZ + maxZ) * 0.5f;
        float ext = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        float k = ext > 1e-6f ? 1f / ext : 1f;
        for (Part p : parts) {
            FloatBuffer b = p.pos;
            if (b == null) continue;
            for (int i = 0; i + 2 < b.capacity(); i += 3) {
                b.put(i, (b.get(i) - cx) * k);
                b.put(i + 1, (b.get(i + 1) - cy) * k);
                b.put(i + 2, (b.get(i + 2) - cz) * k);
            }
            b.position(0);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
        byte[] buf = new byte[1 << 15];
        int n;
        // 64 MB is a generous ceiling for something a person picked by hand, and
        // a hard stop against a file that would take the app down with it.
        while ((n = in.read(buf)) > 0 && bos.size() < 64 * 1024 * 1024) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
