"""
Writes output/sample-cube.glb: a textured cube in a single .glb file.

Two reasons this exists. One, it is something to drop into the overlay list and
see straight away whether models and textures work on the phone. Two, it is the
fixture the .glb reader was checked against - the script re-reads what it wrote
using the same accessor/bufferView/stride rules GlbModel.java uses, so a mistake
in the layout shows up here rather than as a blank screen in a headset.

Pure standard library: struct, json, zlib. No Pillow, no glTF tooling.
"""

import json
import os
import struct
import sys
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(os.path.dirname(HERE), 'output')


# ---------------------------------------------------------------- texture
def png(width, height, pixels):
    """Minimal RGBA PNG. pixels: list of rows, each row a list of (r,g,b,a)."""
    raw = bytearray()
    for row in pixels:
        raw.append(0)                                  # filter type 0
        for r, g, b, a in row:
            raw += bytes((r, g, b, a))

    def chunk(kind, data):
        out = struct.pack('>I', len(data)) + kind + data
        return out + struct.pack('>I', zlib.crc32(kind + data) & 0xFFFFFFFF)

    header = struct.pack('>2I5B', width, height, 8, 6, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n'
            + chunk(b'IHDR', header)
            + chunk(b'IDAT', zlib.compress(bytes(raw), 9))
            + chunk(b'IEND', b''))


def checker_texture(size=64):
    """A checker with a coloured quadrant, so orientation is obvious in VR."""
    rows = []
    for y in range(size):
        row = []
        for x in range(size):
            light = ((x // 8) + (y // 8)) % 2 == 0
            if x < size // 2 and y < size // 2:
                row.append((235, 90, 60, 255) if light else (150, 40, 30, 255))
            elif x >= size // 2 and y < size // 2:
                row.append((70, 150, 240, 255) if light else (25, 80, 150, 255))
            elif x < size // 2:
                row.append((240, 210, 70, 255) if light else (150, 130, 30, 255))
            else:
                row.append((240, 240, 240, 255) if light else (120, 125, 135, 255))
        rows.append(row)
    return png(size, size, rows)


# ---------------------------------------------------------------- geometry
def cube():
    """24 vertices so every face gets its own normal and its own uv square."""
    faces = [
        # (origin, edge u, edge v, normal)
        ((-.5, -.5, .5), (1, 0, 0), (0, 1, 0), (0, 0, 1)),      # front
        ((.5, -.5, -.5), (-1, 0, 0), (0, 1, 0), (0, 0, -1)),    # back
        ((-.5, -.5, -.5), (0, 0, 1), (0, 1, 0), (-1, 0, 0)),    # left
        ((.5, -.5, .5), (0, 0, -1), (0, 1, 0), (1, 0, 0)),      # right
        ((-.5, .5, .5), (1, 0, 0), (0, 0, -1), (0, 1, 0)),      # top
        ((-.5, -.5, -.5), (1, 0, 0), (0, 0, 1), (0, -1, 0)),    # bottom
    ]
    pos, nrm, uv, idx = [], [], [], []
    for fi, (o, eu, ev, n) in enumerate(faces):
        for (cu, cv) in ((0, 0), (1, 0), (1, 1), (0, 1)):
            pos += [o[k] + eu[k] * cu + ev[k] * cv for k in range(3)]
            nrm += list(n)
            uv += [cu, 1.0 - cv]
        b = fi * 4
        idx += [b, b + 1, b + 2, b, b + 2, b + 3]
    return pos, nrm, uv, idx


# ---------------------------------------------------------------- glb
def build():
    pos, nrm, uv, idx = cube()
    tex = checker_texture()

    def pad4(b):
        return b + b'\x00' * ((4 - len(b) % 4) % 4)

    pos_b = pad4(struct.pack('<%df' % len(pos), *pos))
    nrm_b = pad4(struct.pack('<%df' % len(nrm), *nrm))
    uv_b = pad4(struct.pack('<%df' % len(uv), *uv))
    idx_b = pad4(struct.pack('<%dH' % len(idx), *idx))
    tex_b = pad4(tex)

    bin_chunk = pos_b + nrm_b + uv_b + idx_b + tex_b
    off = 0
    views = []
    for data in (pos_b, nrm_b, uv_b, idx_b, tex_b):
        views.append({'buffer': 0, 'byteOffset': off, 'byteLength': len(data)})
        off += len(data)

    gltf = {
        'asset': {'version': '2.0', 'generator': 'VR Century make-sample-glb.py'},
        'scene': 0,
        'scenes': [{'nodes': [0]}],
        'nodes': [{'mesh': 0, 'name': 'cube'}],
        'meshes': [{'primitives': [{
            'attributes': {'POSITION': 0, 'NORMAL': 1, 'TEXCOORD_0': 2},
            'indices': 3,
            'material': 0,
            'mode': 4,
        }]}],
        'materials': [{
            'name': 'checker',
            'pbrMetallicRoughness': {
                'baseColorFactor': [1, 1, 1, 1],
                'baseColorTexture': {'index': 0},
                'metallicFactor': 0.0,
                'roughnessFactor': 0.8,
            },
        }],
        'textures': [{'source': 0, 'sampler': 0}],
        'samplers': [{'magFilter': 9729, 'minFilter': 9729,
                      'wrapS': 10497, 'wrapT': 10497}],
        'images': [{'bufferView': 4, 'mimeType': 'image/png', 'name': 'checker'}],
        'buffers': [{'byteLength': len(bin_chunk)}],
        'bufferViews': views,
        'accessors': [
            {'bufferView': 0, 'componentType': 5126, 'count': len(pos) // 3, 'type': 'VEC3',
             'min': [-0.5, -0.5, -0.5], 'max': [0.5, 0.5, 0.5]},
            {'bufferView': 1, 'componentType': 5126, 'count': len(nrm) // 3, 'type': 'VEC3'},
            {'bufferView': 2, 'componentType': 5126, 'count': len(uv) // 2, 'type': 'VEC2'},
            {'bufferView': 3, 'componentType': 5123, 'count': len(idx), 'type': 'SCALAR'},
        ],
    }

    # The JSON chunk is padded with SPACES, not zeros: the spec says so, and a
    # parser that hands the raw bytes to a JSON reader chokes on trailing NULs.
    json_chunk = json.dumps(gltf, separators=(',', ':')).encode('utf-8')
    json_chunk += b' ' * ((4 - len(json_chunk) % 4) % 4)

    total = 12 + 8 + len(json_chunk) + 8 + len(bin_chunk)
    glb = struct.pack('<III', 0x46546C67, 2, total)
    glb += struct.pack('<II', len(json_chunk), 0x4E4F534A) + json_chunk
    glb += struct.pack('<II', len(bin_chunk), 0x004E4942) + bin_chunk
    return glb, (pos, nrm, uv, idx)


# ---------------------------------------------------------------- verify
COMP_SIZE = {5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4}
COMPS = {'SCALAR': 1, 'VEC2': 2, 'VEC3': 3, 'VEC4': 4}


def read_back(glb):
    """Re-reads the file the way GlbModel.java does, and returns the arrays."""
    magic, version, length = struct.unpack_from('<III', glb, 0)
    assert magic == 0x46546C67, 'bad magic'
    assert version == 2, 'bad version'
    assert length == len(glb), 'length %d != file %d' % (length, len(glb))

    at = 12
    js, bin_data = None, None
    while at + 8 <= len(glb):
        clen, ctype = struct.unpack_from('<II', glb, at)
        at += 8
        data = glb[at:at + clen]
        at += clen + ((4 - clen % 4) % 4)
        if ctype == 0x4E4F534A:
            js = json.loads(data.decode('utf-8'))
        elif ctype == 0x004E4942:
            bin_data = data
    assert js is not None and bin_data is not None, 'missing chunk'

    def accessor(i):
        a = js['accessors'][i]
        v = js['bufferViews'][a['bufferView']]
        comps = COMPS[a['type']]
        size = COMP_SIZE[a['componentType']]
        stride = v.get('byteStride') or size * comps
        base = v.get('byteOffset', 0) + a.get('byteOffset', 0)
        fmt = {5126: 'f', 5123: 'H', 5125: 'I', 5121: 'B', 5122: 'h', 5120: 'b'}[
            a['componentType']]
        out = []
        for n in range(a['count']):
            p = base + n * stride
            for c in range(comps):
                out.append(struct.unpack_from('<' + fmt, bin_data, p + c * size)[0])
        return out

    img = js['images'][0]
    view = js['bufferViews'][img['bufferView']]
    png_bytes = bin_data[view['byteOffset']:view['byteOffset'] + view['byteLength']]
    return accessor(0), accessor(1), accessor(2), accessor(3), png_bytes


def main():
    glb, (pos, nrm, uv, idx) = build()
    if not os.path.isdir(OUT_DIR):
        os.makedirs(OUT_DIR)
    path = os.path.join(OUT_DIR, 'sample-cube.glb')
    with open(path, 'wb') as f:
        f.write(glb)

    rpos, rnrm, ruv, ridx, png_bytes = read_back(glb)
    ok = True
    for name, want, got in (('POSITION', pos, rpos), ('NORMAL', nrm, rnrm),
                            ('TEXCOORD_0', uv, ruv), ('indices', idx, ridx)):
        if len(want) != len(got) or any(abs(a - b) > 1e-6 for a, b in zip(want, got)):
            print('MISMATCH in %s' % name)
            ok = False
    if not png_bytes.startswith(b'\x89PNG'):
        print('MISMATCH: embedded image is not a PNG')
        ok = False

    print('wrote %s (%d bytes)' % (path, len(glb)))
    print('  %d triangles, %d vertices, texture %d bytes'
          % (len(idx) // 3, len(pos) // 3, len(png_bytes)))
    print('  read-back check: %s' % ('OK' if ok else 'FAILED'))
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
