package com.dsoft.vrcentury.gl;

import android.graphics.BitmapFactory;
import android.opengl.Matrix;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * An Autodesk .fbx model, parsed by hand like the rest of this package.
 *
 * FBX is a tree of named records, and it comes in two containers that hold the
 * same tree: a binary one (7.x, arrays optionally zlib-deflated) and a plain
 * text one. Both are read here into one {@link Node} tree, and everything after
 * that is container-agnostic.
 *
 * The end product is a {@link GlbModel} - triangle lists, each with a base
 * colour and an optional texture - because that is exactly what the .glb reader
 * already produces and what the renderer already knows how to draw. Only the
 * container differs; normalisation, texture upload and drawing are shared.
 *
 * What it reads: every mesh in Objects, its polygons fan-triangulated, normals
 * and UVs in any of FBX's mapping/reference combinations, the per-polygon
 * material split, each material's diffuse colour, and a texture when the file
 * carries the image inside itself (an embedded Video/Content blob).
 *
 * What it does not read: animation, skinning, blend shapes, NURBS and other
 * non-mesh geometry, and any texture stored as a separate file beside the .fbx
 * - the model arrives through a content picker as one file, so its neighbours
 * are not reachable. Node transforms are taken as translation, pre-rotation,
 * rotation and scale plus the geometric offset; FBX's rotation/scaling pivots
 * and offsets are ignored, which exporters leave at zero in all but rigged
 * scenes.
 */
public final class FbxModel {

    private static final String TAG = "FbxModel";

    /** Hard ceiling, so a scan the size of a building cannot take the app down. */
    private static final int MAX_TRIS = 250000;

    /** Same generous ceiling as the .glb reader: a file a person picked by hand. */
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    private static final String BINARY_MAGIC = "Kaydara FBX Binary";

    private FbxModel() { }

    /** @return the model, or null when the stream holds nothing drawable. */
    public static GlbModel parse(InputStream in) throws IOException {
        byte[] all = readAll(in);
        if (all.length < 32) return null;

        Node root;
        try {
            root = looksBinary(all) ? readBinary(all) : readAscii(new String(all, "UTF-8"));
        } catch (Throwable t) {
            Log.w(TAG, "fbx read failed", t);
            return null;
        }
        if (root == null) return null;

        try {
            return build(root);
        } catch (Throwable t) {
            Log.w(TAG, "fbx build failed", t);
            return null;
        }
    }

    // ---- the record tree ---------------------------------------------------

    /** One FBX record: a name, a flat property list and nested records. */
    private static final class Node {
        String name = "";
        final List<Object> props = new ArrayList<>();
        final List<Node> kids = new ArrayList<>();

        Node kid(String n) {
            for (Node k : kids) if (k.name.equals(n)) return k;
            return null;
        }

        Object prop(int i) { return i >= 0 && i < props.size() ? props.get(i) : null; }

        String str(int i) {
            Object o = prop(i);
            return o instanceof String ? (String) o : "";
        }

        /** The last string property, which is where FBX puts the sub-type. */
        String subType() {
            for (int i = props.size() - 1; i >= 0; i--) {
                if (props.get(i) instanceof String) return (String) props.get(i);
            }
            return "";
        }
    }

    // ---- binary container --------------------------------------------------

    private static boolean looksBinary(byte[] b) {
        if (b.length < BINARY_MAGIC.length()) return false;
        for (int i = 0; i < BINARY_MAGIC.length(); i++) {
            if (b[i] != (byte) BINARY_MAGIC.charAt(i)) return false;
        }
        return true;
    }

    private static Node readBinary(byte[] b) {
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(23);
        int version = bb.getInt();
        // 7.5 widened every offset in the container from 32 to 64 bits.
        boolean wide = version >= 7500;
        bb.position(27);

        Node root = new Node();
        int sentinel = wide ? 25 : 13;
        while (bb.remaining() >= sentinel) {
            Node n = readNode(bb, wide, 0);
            if (n == null) break;
            root.kids.add(n);
        }
        return root;
    }

    /** @return the record, or null at the all-zero record that ends a list. */
    private static Node readNode(ByteBuffer bb, boolean wide, int depth) {
        if (depth > 64) return null;
        long end, numProps, propLen;
        if (wide) {
            end = bb.getLong(); numProps = bb.getLong(); propLen = bb.getLong();
        } else {
            end = bb.getInt() & 0xFFFFFFFFL;
            numProps = bb.getInt() & 0xFFFFFFFFL;
            propLen = bb.getInt() & 0xFFFFFFFFL;
        }
        int nameLen = bb.get() & 0xFF;
        if (end == 0) return null;                       // the list terminator
        if (end > bb.limit() || end < bb.position() + nameLen) return null;

        byte[] nm = new byte[nameLen];
        bb.get(nm);
        Node n = new Node();
        n.name = new String(nm, java.nio.charset.StandardCharsets.UTF_8);

        long propsEnd = Math.min(bb.position() + propLen, end);
        for (long i = 0; i < numProps && bb.position() < propsEnd; i++) {
            Object v = readProp(bb);
            if (v == UNREADABLE) break;                  // length unknown: give up on the rest
            n.props.add(v);
        }
        bb.position((int) Math.min(propsEnd, bb.limit()));

        int sentinel = wide ? 25 : 13;
        while (bb.position() + sentinel <= end) {
            Node c = readNode(bb, wide, depth + 1);
            if (c == null) break;
            n.kids.add(c);
        }
        bb.position((int) Math.min(end, bb.limit()));
        return n;
    }

    /** A property type this reader does not know: its length is unknown too. */
    private static final Object UNREADABLE = new Object();

    private static Object readProp(ByteBuffer bb) {
        char t = (char) (bb.get() & 0xFF);
        switch (t) {
            case 'Y': return (long) bb.getShort();
            case 'C': return bb.get() != 0;
            case 'I': return (long) bb.getInt();
            case 'F': return (double) bb.getFloat();
            case 'D': return bb.getDouble();
            case 'L': return bb.getLong();
            case 'S':
            case 'R': {
                int len = bb.getInt();
                if (len < 0 || len > bb.remaining()) return UNREADABLE;
                byte[] d = new byte[len];
                bb.get(d);
                return t == 'S'
                        ? (Object) new String(d, java.nio.charset.StandardCharsets.UTF_8)
                        : (Object) d;
            }
            case 'f': case 'd': case 'l': case 'i': case 'b': {
                int count = bb.getInt();
                int enc = bb.getInt();
                int comp = bb.getInt();
                if (count < 0 || count > (1 << 26) || comp < 0 || comp > bb.remaining()) {
                    return UNREADABLE;
                }
                byte[] raw = new byte[comp];
                bb.get(raw);
                byte[] data = enc == 1 ? inflate(raw, count * unitOf(t)) : raw;
                if (data == null) return UNREADABLE;
                return decodeArray(t, data, count);
            }
            default: return UNREADABLE;
        }
    }

    private static int unitOf(char t) {
        if (t == 'd' || t == 'l') return 8;
        return t == 'b' ? 1 : 4;
    }

    /** float/double arrays come back as double[]; everything else as int[]. */
    private static Object decodeArray(char t, byte[] data, int count) {
        int unit = unitOf(t);
        int n = Math.min(count, data.length / unit);
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (t == 'f' || t == 'd') {
            double[] out = new double[n];
            for (int i = 0; i < n; i++) {
                out[i] = t == 'f' ? b.getFloat(i * 4) : b.getDouble(i * 8);
            }
            return out;
        }
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            switch (t) {
                case 'b': out[i] = data[i]; break;
                case 'l': out[i] = (int) b.getLong(i * 8); break;
                default: out[i] = b.getInt(i * 4); break;
            }
        }
        return out;
    }

    private static byte[] inflate(byte[] src, int hint) {
        Inflater inf = new Inflater();
        inf.setInput(src);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(1024, hint));
        byte[] buf = new byte[1 << 15];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                bos.write(buf, 0, n);
            }
        } catch (DataFormatException e) {
            Log.w(TAG, "bad deflate block");
            return null;
        } finally {
            inf.end();
        }
        return bos.toByteArray();
    }

    // ---- text container ----------------------------------------------------

    /**
     * The same tree, written as "Name: values { children }". Arrays are a lone
     * "a:" child in the text form; {@link #hoistArray} moves them onto the node
     * itself so everything downstream sees what the binary form produces.
     */
    private static Node readAscii(String s) {
        Node root = new Node();
        parseAscii(s, new int[]{0}, root, 0);
        return root;
    }

    private static void parseAscii(String s, int[] p, Node parent, int depth) {
        int len = s.length();
        while (true) {
            skipBlank(s, p);
            if (p[0] >= len) return;
            if (s.charAt(p[0]) == '}') { p[0]++; return; }

            int start = p[0];
            while (p[0] < len) {
                char c = s.charAt(p[0]);
                if (c == ':' || c == '\n' || c == '\r' || c == '{' || c == '}') break;
                p[0]++;
            }
            if (p[0] >= len) return;
            if (s.charAt(p[0]) != ':') { p[0]++; continue; }   // not a record header

            Node n = new Node();
            n.name = s.substring(start, p[0]).trim();
            p[0]++;
            boolean block = readAsciiProps(s, p, n, depth);
            if (!block) {
                // A writer that puts the brace on the next line.
                int save = p[0];
                skipBlank(s, p);
                if (p[0] < len && s.charAt(p[0]) == '{') {
                    p[0]++;
                    if (depth > 64) skipBlock(s, p); else parseAscii(s, p, n, depth + 1);
                } else {
                    p[0] = save;
                }
            }
            hoistArray(n);
            if (!n.name.isEmpty()) parent.kids.add(n);
        }
    }

    /** @return true when this record's brace block was consumed. */
    private static boolean readAsciiProps(String s, int[] p, Node n, int depth) {
        int len = s.length();
        // A value list ends at the newline - unless the line ended on a comma,
        // which is how the text form wraps a long array over many lines.
        boolean wrapped = false;
        while (true) {
            while (p[0] < len) {
                char c = s.charAt(p[0]);
                if (c == ' ' || c == '\t') p[0]++;
                else if (c == ';') { while (p[0] < len && s.charAt(p[0]) != '\n') p[0]++; }
                else if (c == '\n' || c == '\r') { if (!wrapped) return false; p[0]++; }
                else break;
            }
            if (p[0] >= len) return false;

            char c = s.charAt(p[0]);
            if (c == '}') return false;
            if (c == '{') {
                p[0]++;
                if (depth > 64) skipBlock(s, p); else parseAscii(s, p, n, depth + 1);
                return true;
            }
            if (c == ',') { p[0]++; wrapped = true; continue; }
            if (c == '*') {                       // "*24" - the array length, not a value
                p[0]++;
                while (p[0] < len && Character.isDigit(s.charAt(p[0]))) p[0]++;
                wrapped = false;
                continue;
            }
            if (c == '"') {
                p[0]++;
                int st = p[0];
                while (p[0] < len && s.charAt(p[0]) != '"') p[0]++;
                n.props.add(s.substring(st, Math.min(p[0], len)));
                if (p[0] < len) p[0]++;
                wrapped = false;
                continue;
            }
            int st = p[0];
            while (p[0] < len) {
                char d = s.charAt(p[0]);
                if (d == ',' || d == '{' || d == '}' || d == ' ' || d == '\t'
                        || d == '\n' || d == '\r' || d == ';') break;
                p[0]++;
            }
            if (p[0] > st) n.props.add(value(s.substring(st, p[0])));
            wrapped = false;
        }
    }

    private static Object value(String tok) {
        if (tok.equals("T") || tok.equals("Y")) return Boolean.TRUE;
        if (tok.equals("F") || tok.equals("N")) return Boolean.FALSE;
        try {
            boolean whole = tok.indexOf('.') < 0 && tok.indexOf('e') < 0 && tok.indexOf('E') < 0;
            return whole ? (Object) Long.valueOf(tok) : (Object) Double.valueOf(tok);
        } catch (NumberFormatException e) {
            return tok;
        }
    }

    private static void skipBlank(String s, int[] p) {
        int len = s.length();
        while (p[0] < len) {
            char c = s.charAt(p[0]);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') p[0]++;
            else if (c == ';') { while (p[0] < len && s.charAt(p[0]) != '\n') p[0]++; }
            else break;
        }
    }

    /** Past the matching close brace, ignoring braces inside strings. */
    private static void skipBlock(String s, int[] p) {
        int len = s.length(), open = 1;
        while (p[0] < len && open > 0) {
            char c = s.charAt(p[0]++);
            if (c == '"') {
                while (p[0] < len && s.charAt(p[0]) != '"') p[0]++;
                if (p[0] < len) p[0]++;
            } else if (c == '{') open++;
            else if (c == '}') open--;
        }
    }

    private static void hoistArray(Node n) {
        if (n.kids.size() != 1) return;
        Node a = n.kids.get(0);
        if (!"a".equals(a.name) || !a.kids.isEmpty()) return;
        n.props.clear();
        n.props.addAll(a.props);
        n.kids.clear();
    }

    // ---- reading values off the tree ---------------------------------------

    private static double[] doubles(Node n) {
        if (n == null) return null;
        Object p0 = n.prop(0);
        if (p0 instanceof double[]) return (double[]) p0;
        if (p0 instanceof int[]) {
            int[] a = (int[]) p0;
            double[] out = new double[a.length];
            for (int i = 0; i < a.length; i++) out[i] = a[i];
            return out;
        }
        int c = 0;
        for (Object o : n.props) if (o instanceof Number) c++;
        if (c == 0) return null;
        double[] out = new double[c];
        int i = 0;
        for (Object o : n.props) if (o instanceof Number) out[i++] = ((Number) o).doubleValue();
        return out;
    }

    private static int[] ints(Node n) {
        if (n == null) return null;
        Object p0 = n.prop(0);
        if (p0 instanceof int[]) return (int[]) p0;
        if (p0 instanceof double[]) {
            double[] a = (double[]) p0;
            int[] out = new int[a.length];
            for (int i = 0; i < a.length; i++) out[i] = (int) a[i];
            return out;
        }
        int c = 0;
        for (Object o : n.props) if (o instanceof Number) c++;
        if (c == 0) return null;
        int[] out = new int[c];
        int i = 0;
        for (Object o : n.props) if (o instanceof Number) out[i++] = ((Number) o).intValue();
        return out;
    }

    private static String text(Node n) { return n == null ? "" : n.str(0); }

    /** The property block, whichever generation of the format wrote it. */
    private static Node propsOf(Node n) {
        if (n == null) return null;
        Node p = n.kid("Properties70");
        return p != null ? p : n.kid("Properties60");
    }

    /**
     * The trailing numbers of one named entry, e.g. the x/y/z of
     * {@code P: "Lcl Translation", "Lcl Translation", "", "A", 0, 90, 0}.
     */
    private static double[] pVals(Node props, String name) {
        if (props == null) return null;
        for (Node p : props.kids) {
            if (!"P".equals(p.name) && !"Property".equals(p.name)) continue;
            if (!name.equals(p.str(0))) continue;
            int n = 0;
            for (int i = p.props.size() - 1; i >= 0; i--) {
                if (p.props.get(i) instanceof Number) n++; else break;
            }
            if (n == 0) return null;
            double[] out = new double[n];
            int base = p.props.size() - n;
            for (int i = 0; i < n; i++) out[i] = ((Number) p.props.get(base + i)).doubleValue();
            return out;
        }
        return null;
    }

    private static double pVal(Node props, String name, double fallback) {
        double[] v = pVals(props, name);
        return v == null || v.length == 0 ? fallback : v[0];
    }

    // ---- building the model ------------------------------------------------

    private static GlbModel build(Node root) {
        Node objects = root.kid("Objects");
        if (objects == null) return null;

        Map<Object, Node> byId = new HashMap<>();
        for (Node o : objects.kids) {
            Object id = idOf(o);
            if (id != null) byId.put(id, o);
        }

        // child -> parents, and parent -> children in the order FBX wrote them,
        // which is the order a mesh's material slots are numbered in.
        Map<Object, List<Object>> childrenOf = new LinkedHashMap<>();
        Map<Object, List<Object>> parentsOf = new HashMap<>();
        Map<String, String> linkProp = new HashMap<>();
        Node conns = root.kid("Connections");
        for (Node c : conns == null ? new ArrayList<Node>() : conns.kids) {
            if (!"C".equals(c.name) && !"Connect".equals(c.name)) continue;
            Object child = key(c.prop(1));
            Object parent = key(c.prop(2));
            if (child == null || parent == null) continue;
            list(childrenOf, parent).add(child);
            list(parentsOf, child).add(parent);
            String prop = c.str(3);
            if (!prop.isEmpty()) linkProp.put(child + ">" + parent, prop);
        }

        float[] rootM = upAxisFix(root);

        List<GlbModel.Part> parts = new ArrayList<>();
        int[] budget = {MAX_TRIS};

        // Anything in Objects carrying vertices is a mesh - which covers both the
        // modern split (Geometry holds the mesh, Model holds the transform) and
        // the old form where Model held both.
        for (Node geom : objects.kids) {
            if (geom.kid("Vertices") == null) continue;
            Node model = "Model".equals(geom.name)
                    ? geom
                    : firstParentNamed(geom, parentsOf, byId, "Model");

            float[] world = new float[16];
            System.arraycopy(rootM, 0, world, 0, 16);
            if (model != null) {
                float[] chain = worldOf(model, parentsOf, byId);
                float[] tmp = new float[16];
                Matrix.multiplyMM(tmp, 0, rootM, 0, chain, 0);
                System.arraycopy(tmp, 0, world, 0, 16);
            }

            List<Node> mats = materialsOf(model, childrenOf, byId);
            readMesh(parts, geom, world, mats, childrenOf, linkProp, byId, budget);
            if (budget[0] <= 0) break;
        }

        return GlbModel.of(parts, budget[0] <= 0);
    }

    private static Object idOf(Node o) {
        Object p0 = o.prop(0);
        return key(p0);
    }

    /** 7.x connects objects by integer id, 6.x by "Class::Name" string. */
    private static Object key(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) return o;
        return null;
    }

    private static List<Object> list(Map<Object, List<Object>> m, Object k) {
        List<Object> l = m.get(k);
        if (l == null) { l = new ArrayList<>(); m.put(k, l); }
        return l;
    }

    private static Node firstParentNamed(Node n, Map<Object, List<Object>> parentsOf,
                                         Map<Object, Node> byId, String name) {
        Object id = idOf(n);
        List<Object> ps = id == null ? null : parentsOf.get(id);
        if (ps == null) return null;
        for (Object p : ps) {
            Node cand = byId.get(p);
            if (cand != null && name.equals(cand.name)) return cand;
        }
        return null;
    }

    /** The model's own transform with every ancestor model's applied above it. */
    private static float[] worldOf(Node model, Map<Object, List<Object>> parentsOf,
                                   Map<Object, Node> byId) {
        List<Node> chain = new ArrayList<>();
        Node cur = model;
        for (int guard = 0; cur != null && guard < 64; guard++) {
            chain.add(cur);
            cur = firstParentNamed(cur, parentsOf, byId, "Model");
        }
        float[] out = new float[16];
        Matrix.setIdentityM(out, 0);
        for (int i = chain.size() - 1; i >= 0; i--) {     // outermost first
            float[] tmp = new float[16];
            Matrix.multiplyMM(tmp, 0, out, 0, localOf(chain.get(i)), 0);
            System.arraycopy(tmp, 0, out, 0, 16);
        }
        // The geometric transform belongs to the mesh alone: it is not inherited
        // by children, so it is applied last, on the model that owns the mesh.
        Node props = propsOf(model);
        double[] gt = pVals(props, "GeometricTranslation");
        double[] gr = pVals(props, "GeometricRotation");
        double[] gs = pVals(props, "GeometricScaling");
        if (gt != null || gr != null || gs != null) {
            if (gt != null && gt.length >= 3) {
                Matrix.translateM(out, 0, (float) gt[0], (float) gt[1], (float) gt[2]);
            }
            if (gr != null) rotateEuler(out, gr);
            if (gs != null && gs.length >= 3) {
                Matrix.scaleM(out, 0, (float) gs[0], (float) gs[1], (float) gs[2]);
            }
        }
        return out;
    }

    private static float[] localOf(Node model) {
        float[] m = new float[16];
        Matrix.setIdentityM(m, 0);
        Node props = propsOf(model);
        if (props == null) return m;
        double[] t = pVals(props, "Lcl Translation");
        double[] pre = pVals(props, "PreRotation");
        double[] r = pVals(props, "Lcl Rotation");
        double[] s = pVals(props, "Lcl Scaling");
        if (t != null && t.length >= 3) {
            Matrix.translateM(m, 0, (float) t[0], (float) t[1], (float) t[2]);
        }
        if (pre != null) rotateEuler(m, pre);
        if (r != null) rotateEuler(m, r);
        if (s != null && s.length >= 3) {
            Matrix.scaleM(m, 0, (float) s[0], (float) s[1], (float) s[2]);
        }
        return m;
    }

    /** FBX's default rotation order is XYZ, i.e. the matrix product Rz*Ry*Rx. */
    private static void rotateEuler(float[] m, double[] e) {
        if (e == null || e.length < 3) return;
        Matrix.rotateM(m, 0, (float) e[2], 0f, 0f, 1f);
        Matrix.rotateM(m, 0, (float) e[1], 0f, 1f, 0f);
        Matrix.rotateM(m, 0, (float) e[0], 1f, 0f, 0f);
    }

    /**
     * FBX scenes are often authored Z-up. Everything else here is Y-up, so a
     * Z-up scene is turned upright once, at the root.
     */
    private static float[] upAxisFix(Node root) {
        float[] m = new float[16];
        Matrix.setIdentityM(m, 0);
        Node gs = propsOf(root.kid("GlobalSettings"));
        if (gs == null) return m;
        int up = (int) pVal(gs, "UpAxis", 1);
        int sign = (int) pVal(gs, "UpAxisSign", 1);
        if (up == 2) Matrix.rotateM(m, 0, sign < 0 ? 90f : -90f, 1f, 0f, 0f);
        return m;
    }

    private static List<Node> materialsOf(Node model, Map<Object, List<Object>> childrenOf,
                                          Map<Object, Node> byId) {
        List<Node> out = new ArrayList<>();
        if (model == null) return out;
        Object id = idOf(model);
        List<Object> kids = id == null ? null : childrenOf.get(id);
        if (kids == null) return out;
        for (Object k : kids) {
            Node n = byId.get(k);
            if (n != null && "Material".equals(n.name)) out.add(n);
        }
        return out;
    }

    // ---- one mesh ----------------------------------------------------------

    /** Growable float array; a boxed list on a million vertices is not an option. */
    private static final class Floats {
        float[] a = new float[3072];
        int n = 0;

        void add(float v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, a.length * 2);
            a[n++] = v;
        }

        float[] trimmed() { return java.util.Arrays.copyOf(a, n); }
    }

    /** Everything destined for one material slot, i.e. one draw call. */
    private static final class Bucket {
        final Floats pos = new Floats();
        final Floats nrm = new Floats();
        final Floats uv = new Floats();
        boolean anyUv = false;
    }

    private static void readMesh(List<GlbModel.Part> out, Node geom, float[] world,
                                 List<Node> mats, Map<Object, List<Object>> childrenOf,
                                 Map<String, String> linkProp, Map<Object, Node> byId,
                                 int[] budget) {
        double[] verts = doubles(geom.kid("Vertices"));
        int[] pvi = ints(geom.kid("PolygonVertexIndex"));
        if (verts == null || pvi == null || verts.length < 9 || pvi.length < 3) return;

        Node ln = geom.kid("LayerElementNormal");
        double[] normals = ln == null ? null : doubles(ln.kid("Normals"));
        int[] nIdx = ln == null ? null : ints(ln.kid("NormalsIndex"));
        String nMap = text(ln == null ? null : ln.kid("MappingInformationType"));
        String nRef = text(ln == null ? null : ln.kid("ReferenceInformationType"));

        Node lu = geom.kid("LayerElementUV");
        double[] uvs = lu == null ? null : doubles(lu.kid("UV"));
        int[] uvIdx = lu == null ? null : ints(lu.kid("UVIndex"));
        String uMap = text(lu == null ? null : lu.kid("MappingInformationType"));
        String uRef = text(lu == null ? null : lu.kid("ReferenceInformationType"));

        Node lm = geom.kid("LayerElementMaterial");
        int[] matIdx = lm == null ? null : ints(lm.kid("Materials"));
        boolean matPerPoly = lm != null
                && text(lm.kid("MappingInformationType")).startsWith("ByPolygon")
                && matIdx != null && matIdx.length > 1;

        // Normals are direction vectors: they take the rotation and the scale,
        // not the translation, and are re-normalised after a non-uniform scale.
        float[] nrmM = new float[16];
        System.arraycopy(world, 0, nrmM, 0, 16);
        nrmM[12] = nrmM[13] = nrmM[14] = 0f;

        Map<Integer, Bucket> buckets = new LinkedHashMap<>();
        int[] face = new int[8];        // vertex indices of the polygon in hand
        int[] corner = new int[8];      // where each of those sits in pvi
        int count = 0, poly = 0;

        for (int i = 0; i < pvi.length; i++) {
            int raw = pvi[i];
            boolean last = raw < 0;
            int v = last ? ~raw : raw;          // the closing corner is stored bit-flipped
            if (count == face.length) {
                face = java.util.Arrays.copyOf(face, count * 2);
                corner = java.util.Arrays.copyOf(corner, count * 2);
            }
            face[count] = v;
            corner[count] = i;
            count++;
            if (!last) continue;

            int slot = 0;
            if (matIdx != null && matIdx.length > 0) {
                slot = matPerPoly
                        ? (poly < matIdx.length ? matIdx[poly] : matIdx[matIdx.length - 1])
                        : matIdx[0];
            }
            Bucket b = buckets.get(slot);
            if (b == null) { b = new Bucket(); buckets.put(slot, b); }

            for (int k = 2; k < count && budget[0] > 0; k++) {
                int mark = b.pos.n;
                boolean ok = true;
                ok &= vertex(b, verts, world, nrmM, face[0], corner[0], poly,
                        normals, nIdx, nMap, nRef, uvs, uvIdx, uMap, uRef);
                ok &= vertex(b, verts, world, nrmM, face[k - 1], corner[k - 1], poly,
                        normals, nIdx, nMap, nRef, uvs, uvIdx, uMap, uRef);
                ok &= vertex(b, verts, world, nrmM, face[k], corner[k], poly,
                        normals, nIdx, nMap, nRef, uvs, uvIdx, uMap, uRef);
                if (!ok) { b.pos.n = mark; b.nrm.n = mark; b.uv.n = (mark / 3) * 2; continue; }
                if (normals == null) faceNormal(b, mark);
                budget[0]--;
            }
            poly++;
            count = 0;
            if (budget[0] <= 0) break;
        }

        for (Map.Entry<Integer, Bucket> e : buckets.entrySet()) {
            Bucket b = e.getValue();
            if (b.pos.n < 9) continue;
            GlbModel.Part part = new GlbModel.Part();
            part.pos = GLUtil.floats(b.pos.trimmed());
            part.nrm = GLUtil.floats(b.nrm.trimmed());
            part.vertexCount = b.pos.n / 3;
            if (b.anyUv) part.uv = GLUtil.floats(b.uv.trimmed());
            int slot = e.getKey();
            applyMaterial(part, slot >= 0 && slot < mats.size() ? mats.get(slot) : null,
                    childrenOf, linkProp, byId);
            out.add(part);
        }
    }

    /**
     * One triangle corner: position, normal and UV, already in world space.
     *
     * @param v      index into Vertices
     * @param c      index into PolygonVertexIndex, which is what "ByPolygonVertex" counts
     * @return false when the file indexes a vertex it does not have
     */
    private static boolean vertex(Bucket b, double[] verts, float[] world, float[] nrmM,
                                  int v, int c, int poly,
                                  double[] normals, int[] nIdx, String nMap, String nRef,
                                  double[] uvs, int[] uvIdx, String uMap, String uRef) {
        if (v < 0 || v * 3 + 2 >= verts.length) return false;
        float[] p = {(float) verts[v * 3], (float) verts[v * 3 + 1], (float) verts[v * 3 + 2], 1f};
        float[] r = new float[4];
        Matrix.multiplyMV(r, 0, world, 0, p, 0);
        b.pos.add(r[0]); b.pos.add(r[1]); b.pos.add(r[2]);

        if (normals != null) {
            int at = layerIndex(nMap, nRef, nIdx, v, c, poly) * 3;
            if (at >= 0 && at + 2 < normals.length) {
                float[] n = {(float) normals[at], (float) normals[at + 1],
                        (float) normals[at + 2], 0f};
                float[] rn = new float[4];
                Matrix.multiplyMV(rn, 0, nrmM, 0, n, 0);
                float len = (float) Math.sqrt(rn[0] * rn[0] + rn[1] * rn[1] + rn[2] * rn[2]);
                if (len < 1e-8f) len = 1f;
                b.nrm.add(rn[0] / len); b.nrm.add(rn[1] / len); b.nrm.add(rn[2] / len);
            } else {
                b.nrm.add(0f); b.nrm.add(1f); b.nrm.add(0f);
            }
        } else {
            b.nrm.add(0f); b.nrm.add(0f); b.nrm.add(0f);   // filled in per face below
        }

        if (uvs != null) {
            int at = layerIndex(uMap, uRef, uvIdx, v, c, poly) * 2;
            if (at >= 0 && at + 1 < uvs.length) {
                // FBX puts the UV origin at the bottom-left; a decoded bitmap
                // starts at its top row, same as glTF, so V is flipped to match.
                b.uv.add((float) uvs[at]);
                b.uv.add(1f - (float) uvs[at + 1]);
                b.anyUv = true;
            } else {
                b.uv.add(0f); b.uv.add(0f);
            }
        } else {
            b.uv.add(0f); b.uv.add(0f);
        }
        return true;
    }

    /**
     * FBX stores a layer either straight (Direct) or behind its own index table
     * (IndexToDirect), and addresses it per corner, per vertex, per polygon or
     * once for the lot. This resolves all eight combinations to one offset.
     */
    private static int layerIndex(String mapping, String reference, int[] index,
                                  int vertex, int corner, int poly) {
        int i;
        if (mapping.startsWith("ByPolygonVertex")) i = corner;
        else if (mapping.startsWith("ByVert")) i = vertex;          // ByVertice / ByVertex
        else if (mapping.startsWith("ByPolygon")) i = poly;
        else if (mapping.startsWith("AllSame")) i = 0;
        else i = corner;                                            // what exporters mean
        if (reference.startsWith("IndexToDirect") || reference.startsWith("Index")) {
            if (index == null || i < 0 || i >= index.length) return -1;
            return index[i];
        }
        return i;
    }

    /** Flat normal for the triangle whose three positions start at {@code mark}. */
    private static void faceNormal(Bucket b, int mark) {
        float[] a = b.pos.a;
        float ux = a[mark + 3] - a[mark], uy = a[mark + 4] - a[mark + 1],
                uz = a[mark + 5] - a[mark + 2];
        float wx = a[mark + 6] - a[mark], wy = a[mark + 7] - a[mark + 1],
                wz = a[mark + 8] - a[mark + 2];
        float nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-9f) { nx = 0f; ny = 1f; nz = 0f; len = 1f; }
        for (int k = 0; k < 3; k++) {
            b.nrm.a[mark + k * 3] = nx / len;
            b.nrm.a[mark + k * 3 + 1] = ny / len;
            b.nrm.a[mark + k * 3 + 2] = nz / len;
        }
    }

    // ---- materials and embedded textures -----------------------------------

    private static void applyMaterial(GlbModel.Part part, Node mat,
                                      Map<Object, List<Object>> childrenOf,
                                      Map<String, String> linkProp, Map<Object, Node> byId) {
        if (mat == null) return;
        Node props = propsOf(mat);
        double[] c = pVals(props, "DiffuseColor");
        if (c == null) c = pVals(props, "Diffuse");
        if (c != null && c.length >= 3) {
            part.color[0] = (float) c[0];
            part.color[1] = (float) c[1];
            part.color[2] = (float) c[2];
        }

        Node tex = diffuseTexture(mat, childrenOf, linkProp, byId);
        byte[] img = tex == null ? null : embeddedImage(tex, childrenOf, byId);
        if (img == null) return;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inScaled = false;
        part.texture = BitmapFactory.decodeByteArray(img, 0, img.length, o);
    }

    /**
     * The texture wired into the material's colour. The connection carries the
     * property it feeds, so a normal or roughness map is not mistaken for the
     * base colour; a file that names no property falls back to the first one.
     */
    private static Node diffuseTexture(Node mat, Map<Object, List<Object>> childrenOf,
                                       Map<String, String> linkProp, Map<Object, Node> byId) {
        Object mid = idOf(mat);
        List<Object> kids = mid == null ? null : childrenOf.get(mid);
        if (kids == null) return null;
        Node first = null;
        for (Object k : kids) {
            Node n = byId.get(k);
            if (n == null || !"Texture".equals(n.name)) continue;
            if (first == null) first = n;
            String prop = linkProp.get(k + ">" + mid);
            if (prop == null) continue;
            String p = prop.toLowerCase(Locale.US);
            if (p.contains("diffuse") || p.contains("basecolor") || p.contains("base_color")) {
                return n;
            }
        }
        return first;
    }

    /** The image bytes, when the file carries them itself rather than pointing away. */
    private static byte[] embeddedImage(Node tex, Map<Object, List<Object>> childrenOf,
                                        Map<Object, Node> byId) {
        Object tid = idOf(tex);
        List<Object> kids = tid == null ? null : childrenOf.get(tid);
        if (kids != null) {
            for (Object k : kids) {
                Node n = byId.get(k);
                if (n == null || !"Video".equals(n.name)) continue;
                byte[] b = content(n);
                if (b != null) return b;
            }
        }
        byte[] own = content(tex);          // 6.x hangs Content off the texture itself
        if (own == null) {
            Log.w(TAG, "texture in a separate file, ignored: " + text(tex.kid("RelativeFilename")));
        }
        return own;
    }

    private static byte[] content(Node n) {
        Node c = n.kid("Content");
        if (c == null) return null;
        Object p0 = c.prop(0);
        if (p0 instanceof byte[]) {
            byte[] b = (byte[]) p0;
            return b.length > 0 ? b : null;
        }
        if (p0 instanceof String) {         // the text form writes it base64
            try {
                byte[] b = Base64.decode(((String) p0).trim(), Base64.DEFAULT);
                return b != null && b.length > 0 ? b : null;
            } catch (Exception ignored) { }
        }
        return null;
    }

    // ---- io ----------------------------------------------------------------

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
        byte[] buf = new byte[1 << 15];
        int n;
        while ((n = in.read(buf)) > 0 && bos.size() < MAX_BYTES) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
