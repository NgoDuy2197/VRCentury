"""
Writes output/sample-cube.fbx and output/sample-cube-ascii.fbx: the same
textured cube as make-sample-glb.py, in Autodesk's two containers.

Two reasons this exists, the same two as the .glb script. One, it is something
to drop into the overlay list and see straight away whether .fbx models and
their textures work on the phone. Two, it is the fixture the .fbx reader was
checked against - the script re-reads what it wrote using the same record,
deflate and layer-mapping rules FbxModel.java uses, so a mistake in the layout
shows up here rather than as a blank screen in a headset.

The cube is deliberately the same size, orientation and texture as the .glb
one, so the two can be put side by side and any difference is a reader bug
rather than a difference in the model.

What the fixture covers: both containers, deflated and raw arrays, an embedded
texture, ByPolygonVertex normals, IndexToDirect UVs, AllSame materials, and
quads that have to be triangulated. It does NOT cover node transforms, Z-up
scenes or per-polygon material splits - the cube sits at the origin with one
material, because that is what makes it useful to look at.

Pure standard library: struct, zlib, base64. No FBX SDK.
"""

import base64
import os
import struct
import sys
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(os.path.dirname(HERE), 'output')

# The checker texture is the .glb script's, so the two samples look identical.
# Importing it must not leave a __pycache__ behind in a source folder.
sys.dont_write_bytecode = True
sys.path.insert(0, HERE)
from importlib import import_module

_glb = import_module('make-sample-glb') if os.path.exists(
    os.path.join(HERE, 'make-sample-glb.py')) else None


def checker_texture(size=64):
    if _glb is not None:
        return _glb.checker_texture(size)
    raise SystemExit('make-sample-glb.py is missing; it owns the texture')


# ---------------------------------------------------------------- geometry
# 8 shared corners, indexed x + 2y + 4z with 0 -> -0.5 and 1 -> +0.5. FBX
# shares positions between faces and hangs the per-face normals and UVs off the
# polygon corners instead, which is the arrangement the reader has to resolve.
VERTICES = []
for _z in (-0.5, 0.5):
    for _y in (-0.5, 0.5):
        for _x in (-0.5, 0.5):
            VERTICES += [_x, _y, _z]

# Corner order per face is counter-clockwise seen from outside, so the face
# normal computed from the winding agrees with the one written down.
FACES = [
    ([4, 5, 7, 6], (0.0, 0.0, 1.0)),      # front  +Z
    ([1, 0, 2, 3], (0.0, 0.0, -1.0)),     # back   -Z
    ([0, 4, 6, 2], (-1.0, 0.0, 0.0)),     # left   -X
    ([5, 1, 3, 7], (1.0, 0.0, 0.0)),      # right  +X
    ([6, 7, 3, 2], (0.0, 1.0, 0.0)),      # top    +Y
    ([0, 1, 5, 4], (0.0, -1.0, 0.0)),     # bottom -Y
]

# The four UV corners every face maps onto, bottom-left origin - which is FBX's
# convention. The reader flips V on the way in, so this lands the same way up
# as the .glb sample's [u, 1-v].
UV_CORNERS = [0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0]


def mesh():
    """PolygonVertexIndex, per-corner normals and per-corner UV indices."""
    pvi, normals, uv_index = [], [], []
    for corners, n in FACES:
        for k, c in enumerate(corners):
            # FBX marks the last corner of a polygon by flipping its bits.
            pvi.append(c if k < len(corners) - 1 else ~c)
            normals += list(n)
            uv_index.append(k)
    return pvi, normals, uv_index


# ---------------------------------------------------------------- the tree
class Node:
    def __init__(self, name, props=(), kids=()):
        self.name = name
        self.props = list(props)
        self.kids = list(kids)


class Doubles:
    def __init__(self, v): self.v = [float(x) for x in v]


class Ints:
    def __init__(self, v): self.v = [int(x) for x in v]


class Blob:
    def __init__(self, v): self.v = v


def scene(texture_png):
    pvi, normals, uv_index = mesh()
    geometry = Node('Geometry', [1000, 'Geometry::cube', 'Mesh'], [
        Node('Vertices', [Doubles(VERTICES)]),
        Node('PolygonVertexIndex', [Ints(pvi)]),
        Node('GeometryVersion', [124]),
        Node('LayerElementNormal', [0], [
            Node('Version', [101]),
            Node('Name', ['']),
            Node('MappingInformationType', ['ByPolygonVertex']),
            Node('ReferenceInformationType', ['Direct']),
            Node('Normals', [Doubles(normals)]),
        ]),
        Node('LayerElementUV', [0], [
            Node('Version', [101]),
            Node('Name', ['map1']),
            Node('MappingInformationType', ['ByPolygonVertex']),
            Node('ReferenceInformationType', ['IndexToDirect']),
            Node('UV', [Doubles(UV_CORNERS)]),
            Node('UVIndex', [Ints(uv_index)]),
        ]),
        Node('LayerElementMaterial', [0], [
            Node('Version', [101]),
            Node('Name', ['']),
            Node('MappingInformationType', ['AllSame']),
            Node('ReferenceInformationType', ['IndexToDirect']),
            Node('Materials', [Ints([0])]),
        ]),
    ])

    model = Node('Model', [2000, 'Model::cube', 'Mesh'], [
        Node('Version', [232]),
        Node('Properties70', [], [
            Node('P', ['Lcl Translation', 'Lcl Translation', '', 'A', 0.0, 0.0, 0.0]),
            Node('P', ['Lcl Rotation', 'Lcl Rotation', '', 'A', 0.0, 0.0, 0.0]),
            Node('P', ['Lcl Scaling', 'Lcl Scaling', '', 'A', 1.0, 1.0, 1.0]),
        ]),
    ])

    material = Node('Material', [3000, 'Material::checker', ''], [
        Node('Version', [102]),
        Node('ShadingModel', ['phong']),
        Node('Properties70', [], [
            # White, so the texture shows its own colours rather than a tint.
            Node('P', ['DiffuseColor', 'Color', 'colorEx', 'A', 1.0, 1.0, 1.0]),
        ]),
    ])

    texture = Node('Texture', [4000, 'Texture::checker', ''], [
        Node('Type', ['TextureVideoClip']),
        Node('Version', [202]),
        Node('TextureName', ['Texture::checker']),
        Node('RelativeFilename', ['checker.png']),
    ])

    # The image lives INSIDE the file. Anything else is unreachable: the model
    # arrives through the phone's file picker as one file, with no folder
    # around it to look in.
    video = Node('Video', [5000, 'Video::checker', 'Clip'], [
        Node('Type', ['Clip']),
        Node('UseMipMap', [0]),
        Node('RelativeFilename', ['checker.png']),
        Node('Content', [Blob(texture_png)]),
    ])

    return [
        Node('FBXHeaderExtension', [], [
            Node('FBXHeaderVersion', [1003]),
            Node('FBXVersion', [7400]),
            Node('Creator', ['VR Century make-sample-fbx.py']),
        ]),
        Node('GlobalSettings', [], [
            Node('Version', [1000]),
            Node('Properties70', [], [
                Node('P', ['UpAxis', 'int', 'Integer', '', 1]),
                Node('P', ['UpAxisSign', 'int', 'Integer', '', 1]),
                Node('P', ['FrontAxis', 'int', 'Integer', '', 2]),
                Node('P', ['CoordAxis', 'int', 'Integer', '', 0]),
            ]),
        ]),
        Node('Objects', [], [geometry, model, material, texture, video]),
        Node('Connections', [], [
            Node('C', ['OO', 1000, 2000]),                    # geometry -> model
            Node('C', ['OO', 3000, 2000]),                    # material -> model
            Node('C', ['OP', 4000, 3000, 'DiffuseColor']),    # texture  -> material
            Node('C', ['OO', 5000, 4000]),                    # image    -> texture
        ]),
    ]


# ---------------------------------------------------------------- binary out
def enc_prop(p, deflate):
    if isinstance(p, Doubles):
        raw = struct.pack('<%dd' % len(p.v), *p.v)
        return b'd' + _array_body(raw, len(p.v), deflate)
    if isinstance(p, Ints):
        raw = struct.pack('<%di' % len(p.v), *p.v)
        return b'i' + _array_body(raw, len(p.v), deflate)
    if isinstance(p, Blob):
        return b'R' + struct.pack('<I', len(p.v)) + p.v
    if isinstance(p, str):
        b = p.encode('utf-8')
        return b'S' + struct.pack('<I', len(b)) + b
    if isinstance(p, bool):
        return b'C' + (b'\x01' if p else b'\x00')
    if isinstance(p, int):
        return b'L' + struct.pack('<q', p)
    if isinstance(p, float):
        return b'D' + struct.pack('<d', p)
    raise TypeError(repr(p))


def _array_body(raw, count, deflate):
    if deflate:
        packed = zlib.compress(raw, 9)
        return struct.pack('<III', count, 1, len(packed)) + packed
    return struct.pack('<III', count, 0, len(raw)) + raw


def enc_node(n, start, deflate):
    """Records carry an ABSOLUTE end offset, so each one needs its own start."""
    props = b''.join(enc_prop(p, deflate) for p in n.props)
    name = n.name.encode('utf-8')
    body_start = start + 13 + len(name) + len(props)
    kids = b''
    for k in n.kids:
        kids += enc_node(k, body_start + len(kids), deflate)
    if n.kids:
        kids += b'\x00' * 13                  # the record that ends a child list
    end = body_start + len(kids)
    return (struct.pack('<III', end, len(n.props), len(props))
            + bytes((len(name),)) + name + props + kids)


def write_binary(path, roots, deflate=True):
    out = b'Kaydara FBX Binary  \x00\x1a\x00' + struct.pack('<I', 7400)
    for r in roots:
        out += enc_node(r, len(out), deflate)
    out += b'\x00' * 13                       # end of the top-level list
    with open(path, 'wb') as f:
        f.write(out)
    return out


# ---------------------------------------------------------------- text out
def num(v):
    return repr(v) if isinstance(v, float) else str(v)


def ascii_node(n, depth):
    pad = '\t' * depth
    head, array = [], None
    for p in n.props:
        if isinstance(p, (Doubles, Ints)):
            array = p.v
        elif isinstance(p, Blob):
            head.append('"%s"' % base64.b64encode(p.v).decode('ascii'))
        elif isinstance(p, str):
            head.append('"%s"' % p)
        elif isinstance(p, bool):
            head.append('T' if p else 'F')
        else:
            head.append(num(p))

    lines = []
    braced = bool(n.kids) or array is not None
    size = ' *%d' % len(array) if array is not None else ''
    lines.append('%s%s: %s%s%s' % (pad, n.name, ', '.join(head), size,
                                   ' {' if braced else ''))
    if array is not None:
        # Long arrays wrap over many lines, each continuing line implied by the
        # trailing comma on the one before it.
        chunks = [', '.join(num(v) for v in array[i:i + 6])
                  for i in range(0, len(array), 6)] or ['']
        lines.append('%s\ta: %s' % (pad, (',\n%s\t   ' % pad).join(chunks)))
    for k in n.kids:
        lines.append(ascii_node(k, depth + 1))
    if braced:
        lines.append(pad + '}')
    return '\n'.join(lines)


def write_ascii(path, roots):
    text = '; FBX 7.4.0 project file\n; ' + '-' * 60 + '\n\n'
    text += '\n\n'.join(ascii_node(r, 0) for r in roots) + '\n'
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    return text


# ---------------------------------------------------------------- verify
def read_binary(data):
    """Walks the record tree the way FbxModel.java does."""
    assert data.startswith(b'Kaydara FBX Binary'), 'bad magic'
    version = struct.unpack_from('<I', data, 23)[0]
    assert version == 7400, 'unexpected version %d' % version
    at, roots = 27, []
    while at + 13 <= len(data):
        node, at = read_node(data, at)
        if node is None:
            break
        roots.append(node)
    return roots


def read_node(data, at):
    end, nprops, plen = struct.unpack_from('<III', data, at)
    name_len = data[at + 12]
    at += 13
    if end == 0:
        return None, at
    name = data[at:at + name_len].decode('utf-8')
    at += name_len
    props_end = at + plen
    props = []
    while len(props) < nprops and at < props_end:
        p, at = read_prop(data, at)
        props.append(p)
    at = props_end
    kids = []
    while at + 13 <= end:
        k, at = read_node(data, at)
        if k is None:
            break
        kids.append(k)
    return Node(name, props, kids), end


def read_prop(data, at):
    kind = chr(data[at])
    at += 1
    simple = {'Y': ('<h', 2), 'C': ('<b', 1), 'I': ('<i', 4),
              'F': ('<f', 4), 'D': ('<d', 8), 'L': ('<q', 8)}
    if kind in simple:
        fmt, size = simple[kind]
        return struct.unpack_from(fmt, data, at)[0], at + size
    if kind in 'SR':
        n = struct.unpack_from('<I', data, at)[0]
        at += 4
        raw = data[at:at + n]
        return (raw.decode('utf-8') if kind == 'S' else raw), at + n
    if kind in 'fdlib':
        count, enc, comp = struct.unpack_from('<III', data, at)
        at += 12
        raw = data[at:at + comp]
        at += comp
        if enc == 1:
            raw = zlib.decompress(raw)
        code = {'f': 'f', 'd': 'd', 'l': 'q', 'i': 'i', 'b': 'b'}[kind]
        return list(struct.unpack('<%d%s' % (count, code), raw)), at
    raise AssertionError('unknown property type %r' % kind)


def read_ascii(text):
    """The same tree out of the text form, arrays hoisted off their 'a' child."""
    pos = [0]
    roots = []
    _parse_ascii(text, pos, roots, 0)
    return roots


def _parse_ascii(s, pos, out, depth):
    while True:
        _skip_blank(s, pos)
        if pos[0] >= len(s):
            return
        if s[pos[0]] == '}':
            pos[0] += 1
            return
        start = pos[0]
        while pos[0] < len(s) and s[pos[0]] not in ':\n{}':
            pos[0] += 1
        if pos[0] >= len(s):
            return
        if s[pos[0]] != ':':
            pos[0] += 1
            continue
        node = Node(s[start:pos[0]].strip())
        pos[0] += 1
        _parse_ascii_props(s, pos, node, depth)
        if len(node.kids) == 1 and node.kids[0].name == 'a':
            node.props = node.kids[0].props
            node.kids = []
        out.append(node)


def _parse_ascii_props(s, pos, node, depth):
    wrapped = False
    while True:
        while pos[0] < len(s):
            c = s[pos[0]]
            if c in ' \t':
                pos[0] += 1
            elif c == ';':
                while pos[0] < len(s) and s[pos[0]] != '\n':
                    pos[0] += 1
            elif c in '\r\n':
                if not wrapped:
                    return
                pos[0] += 1
            else:
                break
        if pos[0] >= len(s):
            return
        c = s[pos[0]]
        if c == '}':
            return
        if c == '{':
            pos[0] += 1
            _parse_ascii(s, pos, node.kids, depth + 1)
            return
        if c == ',':
            pos[0] += 1
            wrapped = True
            continue
        if c == '*':
            pos[0] += 1
            while pos[0] < len(s) and s[pos[0]].isdigit():
                pos[0] += 1
            wrapped = False
            continue
        if c == '"':
            pos[0] += 1
            start = pos[0]
            while pos[0] < len(s) and s[pos[0]] != '"':
                pos[0] += 1
            node.props.append(s[start:pos[0]])
            pos[0] += 1
            wrapped = False
            continue
        start = pos[0]
        while pos[0] < len(s) and s[pos[0]] not in ',{}\r\n \t;':
            pos[0] += 1
        tok = s[start:pos[0]]
        if tok:
            node.props.append(_value(tok))
        wrapped = False


def _value(tok):
    if tok in ('T', 'Y'):
        return True
    if tok in ('F', 'N'):
        return False
    try:
        if '.' in tok or 'e' in tok or 'E' in tok:
            return float(tok)
        return int(tok)
    except ValueError:
        return tok


def _skip_blank(s, pos):
    while pos[0] < len(s):
        c = s[pos[0]]
        if c in ' \t\r\n':
            pos[0] += 1
        elif c == ';':
            while pos[0] < len(s) and s[pos[0]] != '\n':
                pos[0] += 1
        else:
            break


def kid(node, name):
    for k in node.kids:
        if k.name == name:
            return k
    return None


def numbers(node):
    """Whichever way the container stored it, the node's numeric payload."""
    if node is None:
        return None
    if len(node.props) == 1 and isinstance(node.props[0], list):
        return node.props[0]
    return [p for p in node.props if isinstance(p, (int, float))
            and not isinstance(p, bool)]


def triangles(roots):
    """Fan-triangulates the mesh, resolving each layer the way the reader does."""
    objects = next(r for r in roots if r.name == 'Objects')
    geom = next(o for o in objects.kids if kid(o, 'Vertices') is not None)
    verts = numbers(kid(geom, 'Vertices'))
    pvi = numbers(kid(geom, 'PolygonVertexIndex'))
    ln = kid(geom, 'LayerElementNormal')
    normals = numbers(kid(ln, 'Normals'))
    lu = kid(geom, 'LayerElementUV')
    uvs = numbers(kid(lu, 'UV'))
    uv_index = numbers(kid(lu, 'UVIndex'))

    out = []
    face, corners = [], []
    for i, raw in enumerate(pvi):
        last = raw < 0
        face.append(~raw if last else raw)
        corners.append(i)
        if not last:
            continue
        for k in range(2, len(face)):
            for v, c in ((face[0], corners[0]), (face[k - 1], corners[k - 1]),
                         (face[k], corners[k])):
                out.append((
                    tuple(verts[v * 3:v * 3 + 3]),
                    tuple(normals[c * 3:c * 3 + 3]),
                    # V is flipped on the way in, as the reader does.
                    (uvs[uv_index[c] * 2], 1.0 - uvs[uv_index[c] * 2 + 1]),
                ))
        face, corners = [], []
    return out


def embedded_png(roots):
    objects = next(r for r in roots if r.name == 'Objects')
    for o in objects.kids:
        if o.name != 'Video':
            continue
        content = kid(o, 'Content')
        if content is None:
            continue
        blob = content.props[0]
        return blob if isinstance(blob, bytes) else base64.b64decode(blob)
    return None


def expected():
    """The triangles the file is supposed to describe, worked out directly."""
    out = []
    for corners, n in FACES:
        quad = []
        for k, c in enumerate(corners):
            quad.append((
                tuple(VERTICES[c * 3:c * 3 + 3]),
                n,
                (UV_CORNERS[k * 2], 1.0 - UV_CORNERS[k * 2 + 1]),
            ))
        for k in range(2, len(quad)):
            out += [quad[0], quad[k - 1], quad[k]]
    return out


def compare(label, got, want, png_bytes):
    ok = True
    if len(got) != len(want):
        print('  %-6s MISMATCH: %d corners, expected %d' % (label, len(got), len(want)))
        return False
    for i, (a, b) in enumerate(zip(got, want)):
        for field, x, y in (('position', a[0], b[0]), ('normal', a[1], b[1]),
                            ('uv', a[2], b[2])):
            if len(x) != len(y) or any(abs(p - q) > 1e-6 for p, q in zip(x, y)):
                print('  %-6s MISMATCH in %s at corner %d: %s vs %s'
                      % (label, field, i, x, y))
                ok = False
                break
        if not ok:
            break
    if png_bytes is None or not png_bytes.startswith(b'\x89PNG'):
        print('  %-6s MISMATCH: the embedded image is not a PNG' % label)
        ok = False
    return ok


def main():
    if not os.path.isdir(OUT_DIR):
        os.makedirs(OUT_DIR)

    texture = checker_texture()
    want = expected()
    ok = True

    binary_path = os.path.join(OUT_DIR, 'sample-cube.fbx')
    data = write_binary(binary_path, scene(texture), deflate=True)
    roots = read_binary(data)
    ok &= compare('binary', triangles(roots), want, embedded_png(roots))
    print('wrote %s (%d bytes, arrays deflated)' % (binary_path, len(data)))

    ascii_path = os.path.join(OUT_DIR, 'sample-cube-ascii.fbx')
    text = write_ascii(ascii_path, scene(texture))
    roots = read_ascii(text)
    ok &= compare('text', triangles(roots), want, embedded_png(roots))
    print('wrote %s (%d bytes)' % (ascii_path, len(text.encode('utf-8'))))

    print('  %d triangles, %d vertices, texture %d bytes'
          % (len(want) // 3, len(VERTICES) // 3, len(texture)))
    print('  read-back check: %s' % ('OK' if ok else 'FAILED'))
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
