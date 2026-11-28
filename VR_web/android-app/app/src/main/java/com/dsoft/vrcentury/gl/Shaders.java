package com.dsoft.vrcentury.gl;

/** All GLSL used by the renderer. */
public final class Shaders {

    private Shaders() { }

    public static final String VS_TEXTURED =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uTexM;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  gl_Position = uMVP * aPos;\n" +
            "  vUV = (uTexM * vec4(aUV, 0.0, 1.0)).xy;\n" +
            "}\n";

    public static final String FS_TEX2D =
            "precision mediump float;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform float uAlpha;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  if (vUV.x < 0.0 || vUV.x > 1.0 || vUV.y < 0.0 || vUV.y > 1.0) discard;\n" +
            "  vec4 c = texture2D(uTex, vUV);\n" +
            "  gl_FragColor = vec4(c.rgb, c.a * uAlpha);\n" +
            "}\n";

    public static final String FS_TEX_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uAlpha;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  vec4 c = texture2D(uTex, vUV);\n" +
            "  gl_FragColor = vec4(c.rgb, c.a * uAlpha);\n" +
            "}\n";

    /**
     * A screen panel, with a choice of what its border looks like.
     *
     * vEdge is the position on the panel itself, 0..1 across the picture, and
     * unlike vUV it is NOT run through the texture matrix - the border belongs
     * to the screen, not to whatever crop or flip the picture inside it has.
     * The mesh may reach past 0..1 (the halo style adds a ring outside the
     * picture); the texture coordinate is clamped so that ring repeats the
     * picture's outermost pixels instead of sampling outside it.
     *
     * uEdgeW is the width of the soft band in vEdge units, per axis, so the
     * band is the same physical width along all four sides. uEdgeMode
     * (Prefs.EDGE_*):
     *
     *   0 sharp      the hard rectangle of a real monitor
     *   1 fade       the picture dissolves into the room over the band
     *   2 round      rounded corners (radius = the band) with a slightly soft rim
     *   3 vignette   stays solid, darkens towards the rim
     *   4 halo       picture untouched; its edge colours glow outwards and fade
     */
    public static final String VS_PANEL =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uTexM;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "varying vec2 vUV;\n" +
            "varying vec2 vEdge;\n" +
            "void main(){\n" +
            "  gl_Position = uMVP * aPos;\n" +
            "  vEdge = aUV;\n" +
            "  vUV = (uTexM * vec4(clamp(aUV, 0.0, 1.0), 0.0, 1.0)).xy;\n" +
            "}\n";

    public static final String FS_PANEL_2D =
            "precision mediump float;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform float uAlpha;\n" +
            "uniform float uEdgeMode;\n" +
            "uniform vec2 uEdgeW;\n" +
            "varying vec2 vUV;\n" +
            "varying vec2 vEdge;\n" +
            "void main(){\n" +
            "  if (vUV.x < 0.0 || vUV.x > 1.0 || vUV.y < 0.0 || vUV.y > 1.0) discard;\n" +
            "  vec4 c = texture2D(uTex, vUV);\n" +
            "  float a = 1.0;\n" +
            "  if (uEdgeMode > 0.5) {\n" +
            "    vec2 d = min(vEdge, 1.0 - vEdge) / uEdgeW;\n" +
            "    if (uEdgeMode < 1.5) {\n" +
            "      a = smoothstep(0.0, 1.0, d.x) * smoothstep(0.0, 1.0, d.y);\n" +
            "    } else if (uEdgeMode < 2.5) {\n" +
            "      vec2 q = max(vec2(1.0) - d, 0.0);\n" +
            "      float dist = (q.x > 0.0 && q.y > 0.0) ? 1.0 - length(q) : min(d.x, d.y);\n" +
            "      a = smoothstep(0.0, 0.25, dist);\n" +
            "    } else if (uEdgeMode < 3.5) {\n" +
            "      float v = smoothstep(0.0, 1.0, d.x) * smoothstep(0.0, 1.0, d.y);\n" +
            "      c.rgb *= mix(0.10, 1.0, v);\n" +
            "    } else {\n" +
            "      float f = clamp(1.0 - length(max(-d, 0.0)), 0.0, 1.0);\n" +
            "      a = f * f;\n" +
            "    }\n" +
            "  }\n" +
            "  a *= c.a * uAlpha;\n" +
            "  if (a < 0.004) discard;\n" +
            "  gl_FragColor = vec4(c.rgb, a);\n" +
            "}\n";

    public static final String FS_PANEL_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uAlpha;\n" +
            "uniform float uEdgeMode;\n" +
            "uniform vec2 uEdgeW;\n" +
            "varying vec2 vUV;\n" +
            "varying vec2 vEdge;\n" +
            "void main(){\n" +
            "  vec4 c = texture2D(uTex, vUV);\n" +
            "  float a = 1.0;\n" +
            "  if (uEdgeMode > 0.5) {\n" +
            "    vec2 d = min(vEdge, 1.0 - vEdge) / uEdgeW;\n" +
            "    if (uEdgeMode < 1.5) {\n" +
            "      a = smoothstep(0.0, 1.0, d.x) * smoothstep(0.0, 1.0, d.y);\n" +
            "    } else if (uEdgeMode < 2.5) {\n" +
            "      vec2 q = max(vec2(1.0) - d, 0.0);\n" +
            "      float dist = (q.x > 0.0 && q.y > 0.0) ? 1.0 - length(q) : min(d.x, d.y);\n" +
            "      a = smoothstep(0.0, 0.25, dist);\n" +
            "    } else if (uEdgeMode < 3.5) {\n" +
            "      float v = smoothstep(0.0, 1.0, d.x) * smoothstep(0.0, 1.0, d.y);\n" +
            "      c.rgb *= mix(0.10, 1.0, v);\n" +
            "    } else {\n" +
            "      float f = clamp(1.0 - length(max(-d, 0.0)), 0.0, 1.0);\n" +
            "      a = f * f;\n" +
            "    }\n" +
            "  }\n" +
            "  a *= c.a * uAlpha;\n" +
            "  if (a < 0.004) discard;\n" +
            "  gl_FragColor = vec4(c.rgb, a);\n" +
            "}\n";

    /**
     * The world around you: ten procedural environments, no textures at all.
     * Colours come from the active theme so the space always matches the
     * buttons; uStyle picks the pattern (see Prefs.spaceStyle):
     *
     *   0 luoi      1 tron       2 sao dem   3 rap phim   4 dai ngang
     *   5 tinh van  6 hoang hon  7 ban co    8 chan troi  9 neon doc
     *
     * uGridAmount is the master pattern intensity: 0 leaves the bare gradient.
     */
    public static final String FS_GRID =
            "precision mediump float;\n" +
            "uniform vec3 uSkyTop;\n" +
            "uniform vec3 uSkyBottom;\n" +
            "uniform vec3 uGridLine;\n" +
            "uniform vec3 uHorizon;\n" +
            "uniform float uGridAmount;\n" +
            "uniform float uStyle;\n" +
            "varying vec2 vUV;\n" +
            "float hash(vec2 p){ return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }\n" +
            "void main(){\n" +
            "  float lat = vUV.y;\n" +
            "  float lon = vUV.x;\n" +
            "  float d = abs(lat - 0.5);\n" +
            "  float amt = uGridAmount;\n" +
            "  vec3 sky = mix(uSkyTop, uSkyBottom, d * 2.0);\n" +
            "  float horizon = 1.0 - smoothstep(0.0, 0.06, d);\n" +
            "  vec3 col = sky;\n" +
            "  float s = uStyle;\n" +
            "  if (s < 0.5) {\n" +
            "    float gu = abs(fract(lon * 48.0) - 0.5);\n" +
            "    float gv = abs(fract(lat * 24.0) - 0.5);\n" +
            "    float line = smoothstep(0.48, 0.5, max(gu, gv)) * amt;\n" +
            "    col += uGridLine * line + uHorizon * horizon * amt;\n" +
            "  } else if (s < 1.5) {\n" +
            "    col = sky;\n" +
            "  } else if (s < 2.5) {\n" +
            "    vec2 cell = floor(vUV * vec2(260.0, 130.0));\n" +
            "    float star = step(0.994, hash(cell)) * (0.4 + 0.6 * hash(cell + 7.7));\n" +
            "    col = sky * 0.55 + vec3(star) * amt + uHorizon * horizon * 0.35 * amt;\n" +
            "  } else if (s < 3.5) {\n" +
            "    col = sky * 0.14 + uHorizon * pow(horizon, 2.0) * 0.55 * amt;\n" +
            "    col += uGridLine * smoothstep(0.5, 1.0, lat) * 0.06 * amt;\n" +
            "  } else if (s < 4.5) {\n" +
            "    float b = smoothstep(0.44, 0.5, abs(fract(lat * 14.0) - 0.5));\n" +
            "    col = sky + uGridLine * b * 0.35 * amt;\n" +
            "  } else if (s < 5.5) {\n" +
            "    float n = sin(lon * 12.0) * sin(lat * 9.0 + 1.7)\n" +
            "            + 0.5 * sin(lon * 23.0 + 2.1) * sin(lat * 17.0);\n" +
            "    float cloud = clamp(n * 0.35 + 0.4, 0.0, 1.0);\n" +
            "    vec2 cell = floor(vUV * vec2(300.0, 150.0));\n" +
            "    float star = step(0.997, hash(cell));\n" +
            "    col = mix(sky * 0.5, uGridLine * 0.9, cloud * 0.55 * amt) + vec3(star) * amt;\n" +
            "  } else if (s < 6.5) {\n" +
            "    float glow = pow(max(0.0, 1.0 - d * 2.2), 2.0);\n" +
            "    col = mix(uSkyTop, uHorizon, glow);\n" +
            "    float dl = abs(lon - 0.5);\n" +
            "    dl = min(dl, 1.0 - dl);\n" +
            "    float sun = 1.0 - smoothstep(0.030, 0.038, length(vec2(dl * 1.6, lat - 0.47)));\n" +
            "    col += vec3(1.0, 0.92, 0.72) * sun * amt;\n" +
            "    col = mix(col, uSkyBottom, smoothstep(0.5, 1.0, lat) * 0.7);\n" +
            "  } else if (s < 7.5) {\n" +
            "    if (lat > 0.5) {\n" +
            "      float c = mod(floor(lon * 32.0) + floor((lat - 0.5) * 26.0), 2.0);\n" +
            "      col = sky + uGridLine * c * 0.22 * amt;\n" +
            "    }\n" +
            "    col += uHorizon * horizon * 0.5 * amt;\n" +
            "  } else if (s < 8.5) {\n" +
            "    col = sky + uHorizon * pow(horizon, 1.5) * 1.3 * amt;\n" +
            "  } else {\n" +
            "    float v = abs(fract(lon * 24.0) - 0.5);\n" +
            "    float line = smoothstep(0.47, 0.5, v) * max(0.0, 1.0 - d * 1.6);\n" +
            "    col = sky * 0.45 + uGridLine * line * amt + uHorizon * horizon * 0.6 * amt;\n" +
            "  }\n" +
            "  gl_FragColor = vec4(col, 1.0);\n" +
            "}\n";

    /** Fullscreen quad, positions already in NDC. */
    public static final String VS_FULLSCREEN =
            "attribute vec4 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "uniform mat4 uTexM;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  gl_Position = aPos;\n" +
            "  vUV = (uTexM * vec4(aUV, 0.0, 1.0)).xy;\n" +
            "}\n";

    public static final String FS_FULLSCREEN_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uAlpha;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  gl_FragColor = vec4(texture2D(uTex, vUV).rgb, uAlpha);\n" +
            "}\n";

    /**
     * Barrel pre-distortion with optional chromatic aberration correction.
     * Samples the eye framebuffer at r * (1 + k1 r^2 + k2 r^4).
     */
    public static final String FS_DISTORT =
            "precision highp float;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform vec2 uCenter;\n" +
            "uniform float uK1;\n" +
            "uniform float uK2;\n" +
            "uniform float uScale;\n" +
            "uniform float uAspect;\n" +
            "uniform float uChroma;\n" +
            "varying vec2 vUV;\n" +
            "vec2 warp(vec2 p, float k1, float k2){\n" +
            "  float r2 = dot(p, p);\n" +
            "  float f = 1.0 + k1 * r2 + k2 * r2 * r2;\n" +
            "  return p * f * uScale;\n" +
            "}\n" +
            "vec4 sampleAt(vec2 p, float k1, float k2){\n" +
            "  vec2 q = warp(p, k1, k2);\n" +
            "  q.y /= uAspect;\n" +
            "  vec2 uv = uCenter + q * 0.5;\n" +
            "  if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(0.0,0.0,0.0,1.0);\n" +
            "  return texture2D(uTex, uv);\n" +
            "}\n" +
            "void main(){\n" +
            "  vec2 p = (vUV - uCenter) * 2.0;\n" +
            "  p.y *= uAspect;\n" +
            "  if (uChroma <= 0.0001) {\n" +
            "    gl_FragColor = sampleAt(p, uK1, uK2);\n" +
            "  } else {\n" +
            "    float r = sampleAt(p, uK1 * (1.0 - uChroma), uK2).r;\n" +
            "    vec4 g = sampleAt(p, uK1, uK2);\n" +
            "    float b = sampleAt(p, uK1 * (1.0 + uChroma), uK2).b;\n" +
            "    gl_FragColor = vec4(r, g.g, b, 1.0);\n" +
            "  }\n" +
            "}\n";

    /** Gaze reticle with a dwell progress ring. */
    public static final String FS_RETICLE =
            "precision mediump float;\n" +
            "uniform float uProgress;\n" +
            "uniform float uActive;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  vec2 p = vUV * 2.0 - 1.0;\n" +
            "  float r = length(p);\n" +
            "  float a = 0.0;\n" +
            "  vec3 col = vec3(1.0);\n" +
            "  if (r < 0.16) { a = 0.85; }\n" +
            "  else if (r > 0.62 && r < 0.92) {\n" +
            "    float ang = atan(p.x, -p.y) / 6.2831853;\n" +
            "    if (ang < 0.0) ang += 1.0;\n" +
            "    if (ang <= uProgress) { a = 0.95; col = vec3(0.30, 0.72, 1.0); }\n" +
            "    else { a = 0.22; }\n" +
            "  }\n" +
            "  if (uActive < 0.5) a *= 0.45;\n" +
            "  if (a < 0.01) discard;\n" +
            "  gl_FragColor = vec4(col, a);\n" +
            "}\n";

    /**
     * Position only, no texture coordinates: for the solid shapes of the ball
     * game, where feeding a UV buffer would be dead weight.
     */
    public static final String VS_PLAIN =
            "uniform mat4 uMVP;\n" +
            "attribute vec4 aPos;\n" +
            "void main(){ gl_Position = uMVP * aPos; }\n";

    public static final String FS_SOLID =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "void main(){ gl_FragColor = uColor; }\n";

    /**
     * One directional light, one colour: enough to read the shape of a 3D model
     * without materials, textures or a lighting rig. The model matrix is passed
     * separately so normals can be rotated with the object.
     */
    public static final String VS_LIT =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec3 aNormal;\n" +
            "varying float vShade;\n" +
            "void main(){\n" +
            "  gl_Position = uMVP * aPos;\n" +
            "  vec3 n = normalize((uModel * vec4(aNormal, 0.0)).xyz);\n" +
            "  vec3 l = normalize(vec3(0.35, 0.65, 0.68));\n" +
            "  vShade = 0.38 + 0.62 * max(0.0, dot(n, l));\n" +
            "}\n";

    /**
     * A textured model: one directional light, a base colour, and a base colour
     * texture when the file carried one. Same light as FS_LIT so an .obj without
     * materials and a .glb with them sit in the same world.
     */
    public static final String VS_MODEL =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec3 aNormal;\n" +
            "attribute vec2 aUV;\n" +
            "varying float vShade;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  gl_Position = uMVP * aPos;\n" +
            "  vec3 n = normalize((uModel * vec4(aNormal, 0.0)).xyz);\n" +
            "  vec3 l = normalize(vec3(0.35, 0.65, 0.68));\n" +
            "  vShade = 0.45 + 0.55 * max(0.0, dot(n, l));\n" +
            "  vUV = aUV;\n" +
            "}\n";

    public static final String FS_MODEL =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uHasTex;\n" +
            "uniform sampler2D uTex;\n" +
            "varying float vShade;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  vec4 c = uColor;\n" +
            "  if (uHasTex > 0.5) c *= texture2D(uTex, vUV);\n" +
            "  gl_FragColor = vec4(c.rgb * vShade, c.a);\n" +
            "}\n";

    public static final String FS_LIT =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "varying float vShade;\n" +
            "void main(){ gl_FragColor = vec4(uColor.rgb * vShade, uColor.a); }\n";

    /**
     * A disc with a soft rim, one per cell of the hand mask. The cells overlap,
     * so the opaque middles cover each other's rims and what is left is one
     * shape with a soft outline - a hand, rather than the grid of hard squares
     * the mask really is.
     */
    public static final String VS_BLOB =
            "uniform mat4 uMVP;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "varying vec2 vUV;\n" +
            "void main(){ gl_Position = uMVP * aPos; vUV = aUV; }\n";

    public static final String FS_BLOB =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  float r = length(vUV);\n" +
            "  float a = 1.0 - smoothstep(0.62, 1.0, r);\n" +
            "  if (a <= 0.01) discard;\n" +
            "  gl_FragColor = vec4(uColor.rgb, uColor.a * a);\n" +
            "}\n";

    /** Flat colour, used for panel frames / focus highlight. */
    public static final String FS_COLOR =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "varying vec2 vUV;\n" +
            "void main(){ gl_FragColor = uColor; }\n";
}
