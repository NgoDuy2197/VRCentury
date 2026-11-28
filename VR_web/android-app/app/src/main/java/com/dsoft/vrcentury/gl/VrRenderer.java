package com.dsoft.vrcentury.gl;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;

import com.dsoft.vrcentury.Prefs;
import com.dsoft.vrcentury.VrShell;
import com.dsoft.vrcentury.source.ContentSource;
import com.dsoft.vrcentury.source.MediaSource;

import java.util.List;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Stereoscopic renderer: draws the scene twice into an off-screen buffer and
 * warps each eye through a barrel-distortion pass so it looks correct through
 * a cardboard-style lens.
 */
public class VrRenderer implements GLSurfaceView.Renderer {

    private final VrShell shell;
    private final Prefs prefs;
    private final HeadTracker head;

    // programs
    private int progTex2D, progTexOes, progGrid, progDistort, progReticle, progFsOes;
    private int aPos2D, aUv2D, uMvp2D, uTexM2D, uTex2D, uAlpha2D;
    private int aPosOes, aUvOes, uMvpOes, uTexMOes, uTexOes, uAlphaOes;
    /** Screen panels: [0] = 2D texture, [1] = external (video / stream / web). */
    private final int[] progPanel = new int[2];
    private final int[] aPosP = new int[2], aUvP = new int[2], uMvpP = new int[2];
    private final int[] uTexMP = new int[2], uTexP = new int[2], uAlphaP = new int[2];
    private final int[] uEdgeModeP = new int[2], uEdgeWP = new int[2];
    private int aPosGrid, aUvGrid, uMvpGrid, uTexMGrid;
    private int uSkyTopGrid, uSkyBottomGrid, uGridLineGrid, uHorizonGrid, uGridAmountGrid;
    private int uStyleGrid;
    private int aPosD, aUvD, uTexD, uCenterD, uK1D, uK2D, uScaleD, uAspectD, uChromaD;
    private int aPosR, aUvR, uMvpR, uProgR, uActiveR;
    private int aPosF, aUvF, uTexF, uTexMF, uAlphaF;
    private int progSolid, aPosS, uMvpS, uColorS;
    private int progLit, aPosL, aNormL, uMvpL, uModelL, uColorL;
    private int progModel, aPosM, aNormM, aUvM, uMvpM, uModelM, uColorM, uHasTexM, uTexM2;
    private int progBlob, aPosB, aUvB, uMvpB, uColorB;

    // geometry
    private SphereMesh gridSphere, envSphere, envSphere180, ballSphere;
    private java.nio.FloatBuffer handLines;
    /** The hand silhouette: one quad per skin cell, rebuilt every frame. */
    private java.nio.FloatBuffer handMesh;
    private float[] handMeshData;
    /** Per-corner -1..1, so the blob shader knows where each disc's rim is. */
    private java.nio.FloatBuffer handUv;
    private float[] handUvData;
    /** Scroll pads: two bands on the surface of the window being read. */
    private java.nio.FloatBuffer padMesh;
    private float[] padData;
    private java.nio.FloatBuffer quadPos, quadUv, ndcPos, ndcUv;

    // framebuffer
    private int fbo = 0, fboTex = 0, fboDepth = 0, fboW = 0, fboH = 0;

    private int screenW = 1, screenH = 1, eyeW = 1;

    private final float[] view = new float[16];
    private final float[] eyeView = new float[16];
    private final float[] proj = new float[16];
    private final float[] viewProj = new float[16];
    private final float[] trans = new float[16];
    private final float[] model = new float[16];
    private final float[] mvp = new float[16];
    private final float[] uvM = new float[16];
    private final float[] srcFlip = new float[16];
    private final float[] srcTexM = new float[16];
    private final float[] oesFlip = new float[16];
    private final float[] oesTexM = new float[16];

    private long lastFrameNs = 0;
    private float lastDtMs = 16f;
    /** The hand is drawn in skin, not in the theme colour: it is a hand. */
    private static final float[] SKIN = {0.87f, 0.68f, 0.55f};
    private float modelSpin = 0f;

    public VrRenderer(VrShell shell, Prefs prefs, HeadTracker head) {
        this.shell = shell;
        this.prefs = prefs;
        this.head = head;
    }

    // ---------------------------------------------------------------- setup

    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_CULL_FACE);

        progTex2D = GLUtil.program(Shaders.VS_TEXTURED, Shaders.FS_TEX2D);
        aPos2D = GLES20.glGetAttribLocation(progTex2D, "aPos");
        aUv2D = GLES20.glGetAttribLocation(progTex2D, "aUV");
        uMvp2D = GLES20.glGetUniformLocation(progTex2D, "uMVP");
        uTexM2D = GLES20.glGetUniformLocation(progTex2D, "uTexM");
        uTex2D = GLES20.glGetUniformLocation(progTex2D, "uTex");
        uAlpha2D = GLES20.glGetUniformLocation(progTex2D, "uAlpha");

        progTexOes = GLUtil.program(Shaders.VS_TEXTURED, Shaders.FS_TEX_OES);
        aPosOes = GLES20.glGetAttribLocation(progTexOes, "aPos");
        aUvOes = GLES20.glGetAttribLocation(progTexOes, "aUV");
        uMvpOes = GLES20.glGetUniformLocation(progTexOes, "uMVP");
        uTexMOes = GLES20.glGetUniformLocation(progTexOes, "uTexM");
        uTexOes = GLES20.glGetUniformLocation(progTexOes, "uTex");
        uAlphaOes = GLES20.glGetUniformLocation(progTexOes, "uAlpha");

        for (int k = 0; k < 2; k++) {
            int prog = GLUtil.program(Shaders.VS_PANEL,
                    k == 0 ? Shaders.FS_PANEL_2D : Shaders.FS_PANEL_OES);
            progPanel[k] = prog;
            aPosP[k] = GLES20.glGetAttribLocation(prog, "aPos");
            aUvP[k] = GLES20.glGetAttribLocation(prog, "aUV");
            uMvpP[k] = GLES20.glGetUniformLocation(prog, "uMVP");
            uTexMP[k] = GLES20.glGetUniformLocation(prog, "uTexM");
            uTexP[k] = GLES20.glGetUniformLocation(prog, "uTex");
            uAlphaP[k] = GLES20.glGetUniformLocation(prog, "uAlpha");
            uEdgeModeP[k] = GLES20.glGetUniformLocation(prog, "uEdgeMode");
            uEdgeWP[k] = GLES20.glGetUniformLocation(prog, "uEdgeW");
        }

        progGrid = GLUtil.program(Shaders.VS_TEXTURED, Shaders.FS_GRID);
        aPosGrid = GLES20.glGetAttribLocation(progGrid, "aPos");
        aUvGrid = GLES20.glGetAttribLocation(progGrid, "aUV");
        uMvpGrid = GLES20.glGetUniformLocation(progGrid, "uMVP");
        uTexMGrid = GLES20.glGetUniformLocation(progGrid, "uTexM");
        uSkyTopGrid = GLES20.glGetUniformLocation(progGrid, "uSkyTop");
        uSkyBottomGrid = GLES20.glGetUniformLocation(progGrid, "uSkyBottom");
        uGridLineGrid = GLES20.glGetUniformLocation(progGrid, "uGridLine");
        uHorizonGrid = GLES20.glGetUniformLocation(progGrid, "uHorizon");
        uGridAmountGrid = GLES20.glGetUniformLocation(progGrid, "uGridAmount");
        uStyleGrid = GLES20.glGetUniformLocation(progGrid, "uStyle");

        progDistort = GLUtil.program(Shaders.VS_FULLSCREEN, Shaders.FS_DISTORT);
        aPosD = GLES20.glGetAttribLocation(progDistort, "aPos");
        aUvD = GLES20.glGetAttribLocation(progDistort, "aUV");
        uTexD = GLES20.glGetUniformLocation(progDistort, "uTex");
        uCenterD = GLES20.glGetUniformLocation(progDistort, "uCenter");
        uK1D = GLES20.glGetUniformLocation(progDistort, "uK1");
        uK2D = GLES20.glGetUniformLocation(progDistort, "uK2");
        uScaleD = GLES20.glGetUniformLocation(progDistort, "uScale");
        uAspectD = GLES20.glGetUniformLocation(progDistort, "uAspect");
        uChromaD = GLES20.glGetUniformLocation(progDistort, "uChroma");

        progReticle = GLUtil.program(Shaders.VS_TEXTURED, Shaders.FS_RETICLE);
        aPosR = GLES20.glGetAttribLocation(progReticle, "aPos");
        aUvR = GLES20.glGetAttribLocation(progReticle, "aUV");
        uMvpR = GLES20.glGetUniformLocation(progReticle, "uMVP");
        uProgR = GLES20.glGetUniformLocation(progReticle, "uProgress");
        uActiveR = GLES20.glGetUniformLocation(progReticle, "uActive");

        progFsOes = GLUtil.program(Shaders.VS_FULLSCREEN, Shaders.FS_FULLSCREEN_OES);
        aPosF = GLES20.glGetAttribLocation(progFsOes, "aPos");
        aUvF = GLES20.glGetAttribLocation(progFsOes, "aUV");
        uTexF = GLES20.glGetUniformLocation(progFsOes, "uTex");
        uTexMF = GLES20.glGetUniformLocation(progFsOes, "uTexM");
        uAlphaF = GLES20.glGetUniformLocation(progFsOes, "uAlpha");

        progModel = GLUtil.program(Shaders.VS_MODEL, Shaders.FS_MODEL);
        aPosM = GLES20.glGetAttribLocation(progModel, "aPos");
        aNormM = GLES20.glGetAttribLocation(progModel, "aNormal");
        aUvM = GLES20.glGetAttribLocation(progModel, "aUV");
        uMvpM = GLES20.glGetUniformLocation(progModel, "uMVP");
        uModelM = GLES20.glGetUniformLocation(progModel, "uModel");
        uColorM = GLES20.glGetUniformLocation(progModel, "uColor");
        uHasTexM = GLES20.glGetUniformLocation(progModel, "uHasTex");
        uTexM2 = GLES20.glGetUniformLocation(progModel, "uTex");

        progLit = GLUtil.program(Shaders.VS_LIT, Shaders.FS_LIT);
        aPosL = GLES20.glGetAttribLocation(progLit, "aPos");
        aNormL = GLES20.glGetAttribLocation(progLit, "aNormal");
        uMvpL = GLES20.glGetUniformLocation(progLit, "uMVP");
        uModelL = GLES20.glGetUniformLocation(progLit, "uModel");
        uColorL = GLES20.glGetUniformLocation(progLit, "uColor");

        progBlob = GLUtil.program(Shaders.VS_BLOB, Shaders.FS_BLOB);
        aPosB = GLES20.glGetAttribLocation(progBlob, "aPos");
        aUvB = GLES20.glGetAttribLocation(progBlob, "aUV");
        uMvpB = GLES20.glGetUniformLocation(progBlob, "uMVP");
        uColorB = GLES20.glGetUniformLocation(progBlob, "uColor");

        progSolid = GLUtil.program(Shaders.VS_PLAIN, Shaders.FS_SOLID);
        aPosS = GLES20.glGetAttribLocation(progSolid, "aPos");
        uMvpS = GLES20.glGetUniformLocation(progSolid, "uMVP");
        uColorS = GLES20.glGetUniformLocation(progSolid, "uColor");

        // Unit radius: the model matrix scales it to whatever the game wants.
        ballSphere = new SphereMesh(1f, 14, 20, 360f);
        handLines = GLUtil.floats(new float[3 * 2 * 9]);
        handMeshData = new float[BallGame.MAX_CELLS * 18 + 18];
        handMesh = GLUtil.floats(new float[handMeshData.length]);
        handUvData = new float[BallGame.MAX_CELLS * 12 + 12];
        handUv = GLUtil.floats(new float[handUvData.length]);
        padData = new float[24 * 18];
        padMesh = GLUtil.floats(new float[padData.length]);

        gridSphere = new SphereMesh(50f, 32, 64, 360f);
        envSphere = new SphereMesh(50f, 48, 96, 360f);
        envSphere180 = new SphereMesh(50f, 48, 96, 180f);

        quadPos = GLUtil.floats(new float[]{
                -0.5f, 0.5f, 0f, -0.5f, -0.5f, 0f, 0.5f, 0.5f, 0f, 0.5f, -0.5f, 0f});
        quadUv = GLUtil.floats(new float[]{0, 0, 0, 1, 1, 0, 1, 1});
        ndcPos = GLUtil.floats(new float[]{
                -1f, 1f, 0f, -1f, -1f, 0f, 1f, 1f, 0f, 1f, -1f, 0f});
        ndcUv = GLUtil.floats(new float[]{0, 1, 0, 0, 1, 1, 1, 0});

        shell.onGlReady();
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int width, int height) {
        screenW = Math.max(2, width);
        screenH = Math.max(1, height);
        eyeW = screenW / 2;

        float ss = Math.max(0.6f, Math.min(2.0f, prefs.superSample()));
        int w = (int) (eyeW * ss), h = (int) (screenH * ss);
        createFbo(w, h);
    }

    private void createFbo(int w, int h) {
        releaseFbo();
        fboW = w; fboH = h;

        int[] ids = new int[1];
        GLES20.glGenFramebuffers(1, ids, 0);
        fbo = ids[0];
        fboTex = GLUtil.newTexture2D();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);

        GLES20.glGenRenderbuffers(1, ids, 0);
        fboDepth = ids[0];
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, fboDepth);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, w, h);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, fboTex, 0);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT,
                GLES20.GL_RENDERBUFFER, fboDepth);

        int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            android.util.Log.w(GLUtil.TAG, "incomplete FBO: 0x" + Integer.toHexString(st));
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void releaseFbo() {
        if (fbo != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0); fbo = 0; }
        if (fboDepth != 0) { GLES20.glDeleteRenderbuffers(1, new int[]{fboDepth}, 0); fboDepth = 0; }
        GLUtil.deleteTexture(fboTex);
        fboTex = 0;
    }

    /** Re-creates the eye buffer after a supersampling change. */
    public void requestFboRebuild() {
        float ss = Math.max(0.6f, Math.min(2.0f, prefs.superSample()));
        createFbo((int) (eyeW * ss), (int) (screenH * ss));
    }

    // --------------------------------------------------------------- drawing

    @Override
    public void onDrawFrame(GL10 unused) {
        long now = System.nanoTime();
        float dtMs = lastFrameNs == 0 ? 16f : (now - lastFrameNs) / 1e6f;
        lastFrameNs = now;
        lastDtMs = dtMs;

        shell.runGlTasks();

        // 1. pull the latest frame for every source (once per frame, not per eye)
        List<Panel> panels = shell.panels();
        for (int i = 0; i < panels.size(); i++) {
            ContentSource s = panels.get(i).source;
            if (s != null) s.onGlFrame();
        }
        ContentSource env = shell.environmentSource();
        if (env != null) env.onGlFrame();
        ContentSource cam = shell.cameraSource();
        if (cam != null) cam.onGlFrame();

        // 2. head pose + gaze. The eye sits at the origin and only rotates -
        // see the note at the top of HeadTracker. Getting closer to something is
        // a button now, not a guess from the accelerometer.
        head.setInvertMotion(prefs.invertHead());
        head.getViewMatrix(view);
        float headYaw = head.yawRelative();
        float fx = -view[2], fy = -view[6], fz = -view[10];
        shell.updateGaze(fx, fy, fz, headYaw, dtMs);

        Matrix.perspectiveM(proj, 0, prefs.fovY(), eyeW / (float) screenH, 0.05f, 120f);

        // How wide the picture being drawn actually is. The shell sizes its
        // panels from this: the same 62 degrees that sits comfortably inside a
        // 20:9 phone's 88 degree view runs off the glass on a 16:9 phone, which
        // renders barely 75.
        shell.setRenderedHFov((float) Math.toDegrees(2.0 * Math.atan(
                Math.tan(Math.toRadians(prefs.fovY() * 0.5f)) * eyeW / (double) screenH)));

        float ipd = prefs.ipd();
        boolean swapEyes = prefs.swapEyes();
        for (int eye = 0; eye < 2; eye++) {
            float sign = (eye == 0) ? 1f : -1f;             // shift the world, not the camera
            if (swapEyes) sign = -sign;
            Matrix.setIdentityM(trans, 0);
            Matrix.translateM(trans, 0, sign * ipd * 0.5f, 0f, 0f);
            Matrix.multiplyMM(eyeView, 0, trans, 0, view, 0);
            Matrix.multiplyMM(viewProj, 0, proj, 0, eyeView, 0);

            renderEye(panels, headYaw);
            presentEye(eye);
        }
    }

    private void renderEye(List<Panel> panels, float headYaw) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, fboW, fboH);
        float[] clear = shell.clearColor();
        GLES20.glClearColor(clear[0], clear[1], clear[2], 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

        drawBackground(headYaw);

        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);

        // Two passes. Everything that is content first, depth-tested against
        // itself; then the buttons, with the depth test off so they are always
        // the top layer. A window pulled closer than the dock used to cover it.
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1) GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            for (int i = 0; i < panels.size(); i++) {
                Panel p = panels.get(i);
                if (!p.visible || p.source == null) continue;
                if ((pass == 1) != p.onTop) continue;
                int tex = p.source.textureId();
                // Skip until real pixels exist: an unwritten YUV buffer samples
                // as bright green, which is worse than showing nothing.
                if (tex == 0 || !p.source.hasFrame()) continue;
                p.aspect = p.source.aspect();
                drawPanel(p, tex, p.source.isExternal(), p.source.texMatrix(), headYaw);
            }
        }
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);

        drawScrollPads(headYaw);
        drawOverlayModel(headYaw);
        drawBallGame();
        drawReticle(headYaw);

        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void drawBackground(float headYaw) {
        int bg = shell.backgroundMode();
        ContentSource env = shell.environmentSource();

        if (env != null && env.textureId() != 0 && env.hasFrame()) {
            int projMode = shell.environmentProjection();
            SphereMesh mesh = (projMode == MediaSource.PROJ_180) ? envSphere180 : envSphere;
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            int prog = env.isExternal() ? progTexOes : progTex2D;
            GLES20.glUseProgram(prog);
            int uM = env.isExternal() ? uMvpOes : uMvp2D;
            int uTM = env.isExternal() ? uTexMOes : uTexM2D;
            int uT = env.isExternal() ? uTexOes : uTex2D;
            int uA = env.isExternal() ? uAlphaOes : uAlpha2D;
            int aP = env.isExternal() ? aPosOes : aPos2D;
            int aU = env.isExternal() ? aUvOes : aUv2D;

            Matrix.setIdentityM(model, 0);
            Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
            GLES20.glUniformMatrix4fv(uM, 1, false, mvp, 0);
            GLES20.glUniformMatrix4fv(uTM, 1, false,
                    env.isExternal() ? oesTexMatrix(env.texMatrix()) : env.texMatrix(), 0);
            GLES20.glUniform1f(uA, 1f);
            bindTexture(env.isExternal(), env.textureId(), uT);
            mesh.draw(aP, aU);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            return;
        }

        if (bg == 1) {                                   // camera passthrough
            ContentSource cam = shell.cameraSource();
            if (cam != null && cam.textureId() != 0 && cam.hasFrame()) {
                GLES20.glDisable(GLES20.GL_DEPTH_TEST);
                GLES20.glUseProgram(progFsOes);
                GLES20.glUniformMatrix4fv(uTexMF, 1, false, shell.cameraTexMatrix(cam.texMatrix()), 0);
                GLES20.glUniform1f(uAlphaF, 1f);
                bindTexture(true, cam.textureId(), uTexF);
                drawBuffers(aPosF, aUvF, ndcPos, ndcUv);
                GLES20.glEnable(GLES20.GL_DEPTH_TEST);
                return;
            }
        }

        if (bg == 0) {                                   // procedural themed space
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glUseProgram(progGrid);
            Matrix.setIdentityM(model, 0);
            Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
            GLES20.glUniformMatrix4fv(uMvpGrid, 1, false, mvp, 0);
            GLES20.glUniformMatrix4fv(uTexMGrid, 1, false, GLUtil.IDENTITY, 0);

            float[] top = shell.skyTopColor();
            float[] bottom = shell.skyBottomColor();
            float[] line = shell.gridLineColor();
            float[] glow = shell.horizonColor();
            GLES20.glUniform3f(uSkyTopGrid, top[0], top[1], top[2]);
            GLES20.glUniform3f(uSkyBottomGrid, bottom[0], bottom[1], bottom[2]);
            GLES20.glUniform3f(uGridLineGrid, line[0], line[1], line[2]);
            GLES20.glUniform3f(uHorizonGrid, glow[0], glow[1], glow[2]);
            GLES20.glUniform1f(uGridAmountGrid, shell.gridAmount());
            GLES20.glUniform1f(uStyleGrid, prefs.spaceStyle());

            gridSphere.draw(aPosGrid, aUvGrid);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        }
    }

    private void drawPanel(Panel p, int tex, boolean external, float[] texM, float headYaw) {
        int k = external ? 1 : 0;
        int prog = progPanel[k];
        GLES20.glUseProgram(prog);

        // The edge style is for screens. The app's own boards keep the hard
        // rectangle: a button that fades out at the rim is a button you
        // cannot read.
        int style = (p.uiPanel || p.onTop || !p.softEdge) ? Prefs.EDGE_SHARP : prefs.edgeStyle();
        float band = Math.max(1, Math.min(30, prefs.edgeSoft())) / 100f;
        // Given as a share of the screen's HEIGHT; divided by the aspect for
        // the horizontal axis so the band is equally wide on all four sides.
        float bandY = band;
        float bandX = band / Math.max(0.1f, p.aspect);
        boolean halo = style == Prefs.EDGE_HALO;
        p.setMargin(halo ? bandX : 0f, halo ? bandY : 0f);
        GLES20.glUniform1f(uEdgeModeP[k], style);
        GLES20.glUniform2f(uEdgeWP[k], bandX, bandY);

        float[] tm = external ? oesTexMatrix(texM) : texM;
        if (p.flipContent) tm = contentTexMatrix(tm);
        GLES20.glUniformMatrix4fv(uTexMP[k], 1, false, tm, 0);
        GLES20.glUniform1f(uAlphaP[k], p.alpha);
        bindTexture(external, tex, uTexP[k]);
        p.draw(prog, aPosP[k], aUvP[k], uMvpP[k], viewProj, headYaw);
    }

    /**
     * A SurfaceTexture's transform matrix expects coordinates with v = 0 at the
     * BOTTOM of the image, while both the panel mesh and the sky sphere put
     * v = 0 at the TOP (which is what a plain bitmap texture wants). Feeding one
     * convention into the other turned every WebView, video and desktop stream
     * upside down - the bug that "Ca man: lat doc" was cancelling out, at the
     * price of flipping the reticle and the eye split as well. Folding the V
     * flip in here fixes the picture and leaves the rest of the frame alone.
     */
    private float[] oesTexMatrix(float[] base) {
        Matrix.setIdentityM(oesFlip, 0);
        Matrix.translateM(oesFlip, 0, 0.5f, 0.5f, 0f);
        Matrix.scaleM(oesFlip, 0, 1f, -1f, 1f);
        Matrix.translateM(oesFlip, 0, -0.5f, -0.5f, 0f);
        Matrix.multiplyMM(oesTexM, 0, base, 0, oesFlip, 0);
        return oesTexM;
    }

    /**
     * Mirrors just the sampled picture, by folding a flip into the source's own
     * texture matrix. Applied per panel instead of to the whole eye buffer, so
     * a reversed desktop stream can be turned round without also reversing the
     * app's buttons, labels and reticle.
     */
    private float[] contentTexMatrix(float[] base) {
        boolean fx = prefs.srcFlipX(), fy = prefs.srcFlipY();
        if (!fx && !fy) return base;
        Matrix.setIdentityM(srcFlip, 0);
        Matrix.translateM(srcFlip, 0, 0.5f, 0.5f, 0f);
        Matrix.scaleM(srcFlip, 0, fx ? -1f : 1f, fy ? -1f : 1f, 1f);
        Matrix.translateM(srcFlip, 0, -0.5f, -0.5f, 0f);
        Matrix.multiplyMM(srcTexM, 0, base, 0, srcFlip, 0);
        return srcTexM;
    }

    /**
     * The ball and the hand holding it. Both are solid geometry in world space -
     * no textures, no lighting: a filled sphere plus a handful of straight
     * lines is all the blob tracker can honestly justify.
     */
    /**
     * The 3D model the user picked on the launcher screen, floating in the
     * middle of the view - as an INSPECTION ORBIT.
     *
     * The object is put R metres straight along the gaze and keeps its own world
     * orientation. Those two facts together are the whole mechanism, and they
     * are worth spelling out because it looks like it should need a look-at
     * camera and it does not.
     *
     * Turning the head does not carry the object round with it: the object is
     * re-placed in front of the eye, but the face pointing BACK at the eye is
     * whichever face happens to point that way in the world. So looking left
     * puts the object off to the world's left, and the side of it now facing you
     * is its RIGHT side - the viewpoint has swung round to the other side of the
     * object, which is exactly what was asked for. Looking down puts it below
     * you and shows you its top, i.e. the vantage point rises. Looking up shows
     * you its underside.
     *
     * Formally: an orbit camera at P + R*u(A, L) aimed at P, with azimuth
     * A = +headYaw and elevation L = -headPitch, has u(A, L) identically equal
     * to minus the gaze direction. The required object rotation therefore works
     * out to the identity, and "orbit" collapses to "keep it R ahead and do not
     * turn it". No second view matrix, so nothing else in the scene is disturbed
     * - which matters, because the furniture and the passthrough have to stay
     * where they are.
     *
     * R is the arrow buttons; see VrShell.dolly.
     */
    private void drawOverlayModel(float headYaw) {
        ObjModel m = shell.overlayModel();
        GlbModel g = shell.overlayGlb();
        if (m == null && g == null) return;

        float spin = shell.overlaySpin();
        if (spin != 0f) {
            modelSpin += lastDtMs * spin;
            if (modelSpin > 360f) modelSpin -= 360f;
            if (modelSpin < 0f) modelSpin += 360f;
        }

        float dist = shell.overlayDistance();
        float size = shell.overlaySize();

        // Straight along the gaze. view's third row is the camera's BACK axis in
        // scene coordinates, so forward is its negation.
        float gx = -view[2], gy = -view[6], gz = -view[10];

        Matrix.setIdentityM(model, 0);
        Matrix.translateM(model, 0, gx * dist, gy * dist, gz * dist);
        // Orientation is NOT touched by where the viewer is looking: that is the
        // whole point. Only the optional idle spin turns it.
        Matrix.rotateM(model, 0, modelSpin, 0f, 1f, 0f);
        Matrix.scaleM(model, 0, size, size, size);

        Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);

        if (g != null) {
            // A .glb brings its own colours and textures with it.
            GLES20.glUseProgram(progModel);
            GLES20.glUniformMatrix4fv(uMvpM, 1, false, mvp, 0);
            GLES20.glUniformMatrix4fv(uModelM, 1, false, model, 0);
            g.draw(aPosM, aNormM, aUvM, uColorM, uHasTexM, uTexM2);
            return;
        }

        GLES20.glUseProgram(progLit);
        GLES20.glUniformMatrix4fv(uMvpL, 1, false, mvp, 0);
        GLES20.glUniformMatrix4fv(uModelL, 1, false, model, 0);
        float[] c = shell.accentColor();
        GLES20.glUniform4f(uColorL, c[0], c[1], c[2], 1f);
        m.draw(aPosL, aNormL);
    }

    /**
     * The two pads on the window being read, in stare-to-press mode: look at one
     * and the page is swiped. Drawn on the panel's own curved surface, at
     * exactly the band the gaze test treats as the edge, so what is lit and what
     * responds are the same strip.
     */
    private void drawScrollPads(float headYaw) {
        Panel p = shell.scrollPadPanel();
        if (p == null) return;

        GLES20.glUseProgram(progSolid);
        float[] m = p.modelMatrix(headYaw);
        Matrix.multiplyMM(mvp, 0, viewProj, 0, m, 0);
        GLES20.glUniformMatrix4fv(uMvpS, 1, false, mvp, 0);

        float[] c = shell.accentColor();
        int zone = shell.scrollPadZone();
        for (int side = 0; side < 2; side++) {
            boolean active = (side == 0 && zone < 0) || (side == 1 && zone > 0);
            float v0 = side == 0 ? 0f : 1f - VrShell.PAD_V;
            float v1 = side == 0 ? VrShell.PAD_V : 1f;
            int verts = p.bandVerts(v0, v1, 20, padData);
            if (verts <= 0) continue;
            padMesh.position(0);
            padMesh.put(padData, 0, verts * 3);
            padMesh.position(0);
            GLES20.glUniform4f(uColorS, c[0], c[1], c[2], active ? 0.75f : 0.32f);
            GLES20.glEnableVertexAttribArray(aPosS);
            GLES20.glVertexAttribPointer(aPosS, 3, GLES20.GL_FLOAT, false, 0, padMesh);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, verts);
            GLES20.glDisableVertexAttribArray(aPosS);
        }
    }

    private void drawBallGame() {
        BallGame game = shell.ballGame();
        if (game == null) return;

        GLES20.glUseProgram(progSolid);

        float[] c = shell.accentColor();
        float[] b = game.ballPos();
        float r = game.ballRadius();

        Matrix.setIdentityM(model, 0);
        Matrix.translateM(model, 0, b[0], b[1], b[2]);
        Matrix.scaleM(model, 0, r, r, r);
        Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
        GLES20.glUniformMatrix4fv(uMvpS, 1, false, mvp, 0);
        GLES20.glUniform4f(uColorS, c[0], c[1], c[2], 1f);
        ballSphere.drawPositions(aPosS);

        // A held ball gets a bright shell so it is obvious it is in your hand.
        if (game.holding()) {
            Matrix.setIdentityM(model, 0);
            Matrix.translateM(model, 0, b[0], b[1], b[2]);
            Matrix.scaleM(model, 0, r * 1.18f, r * 1.18f, r * 1.18f);
            Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
            GLES20.glUniformMatrix4fv(uMvpS, 1, false, mvp, 0);
            GLES20.glUniform4f(uColorS, 1f, 1f, 1f, 0.35f);
            ballSphere.drawPositions(aPosS);
        }

        float[] hc = shell.accent2Color();

        // The calibration ring: put a hand in it and the app works out which way
        // the camera image is turned.
        if (game.calibTargetOn()) {
            float[] t = game.calibTargetPos();
            Matrix.setIdentityM(model, 0);
            Matrix.translateM(model, 0, t[0], t[1], t[2]);
            Matrix.scaleM(model, 0, 0.11f, 0.11f, 0.11f);
            Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
            GLES20.glUniformMatrix4fv(uMvpS, 1, false, mvp, 0);
            float[] tc = shell.accent2Color();
            GLES20.glUniform4f(uColorS, tc[0], tc[1], tc[2], 0.75f);
            ballSphere.drawPositions(aPosS);
        }

        if (!game.handVisible()) {
            // Nothing tracked. An experimental feature that draws nothing at all
            // is indistinguishable from a broken one, so show where to hold a
            // hand instead: inside this frame, in the light, palm towards you.
            drawLines(game.guideLines(), hc[0], hc[1], hc[2], 0.45f);
            return;
        }

        // The hand itself: the camera's skin mask, drawn as overlapping discs
        // with soft rims so it comes out as one smooth shape rather than the
        // grid of squares the mask really is - and in skin colour, because it is
        // standing in for a hand, not for a cursor.
        int verts = game.buildHandMesh(handMeshData, handUvData);
        if (verts > 0) {
            handMesh.position(0);
            handMesh.put(handMeshData, 0, verts * 3);
            handMesh.position(0);
            handUv.position(0);
            handUv.put(handUvData, 0, verts * 2);
            handUv.position(0);

            Matrix.setIdentityM(model, 0);
            Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);

            GLES20.glUseProgram(progBlob);
            GLES20.glUniformMatrix4fv(uMvpB, 1, false, mvp, 0);
            if (game.holding()) {
                // Holding the ball: the same hand, lit up, so it is obvious.
                GLES20.glUniform4f(uColorB, SKIN[0] * 1.18f, SKIN[1] * 1.18f,
                        SKIN[2] * 1.18f, 1f);
            } else {
                GLES20.glUniform4f(uColorB, SKIN[0], SKIN[1], SKIN[2], 1f);
            }
            GLES20.glEnableVertexAttribArray(aPosB);
            GLES20.glVertexAttribPointer(aPosB, 3, GLES20.GL_FLOAT, false, 0, handMesh);
            GLES20.glEnableVertexAttribArray(aUvB);
            GLES20.glVertexAttribPointer(aUvB, 2, GLES20.GL_FLOAT, false, 0, handUv);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, verts);
            GLES20.glDisableVertexAttribArray(aPosB);
            GLES20.glDisableVertexAttribArray(aUvB);
            GLES20.glUseProgram(progSolid);
            return;
        }

        // Tracked, but no mask this frame: a marker is better than a blink.
        float[] h = game.handPos();
        Matrix.setIdentityM(model, 0);
        Matrix.translateM(model, 0, h[0], h[1], h[2]);
        Matrix.scaleM(model, 0, 0.035f, 0.035f, 0.035f);
        Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
        GLES20.glUniformMatrix4fv(uMvpS, 1, false, mvp, 0);
        GLES20.glUniform4f(uColorS, hc[0], hc[1], hc[2], 1f);
        ballSphere.drawPositions(aPosS);
    }

    /** Solid-colour GL_LINES from a flat xyz array, in world space. */
    private void drawLines(float[] pts, float r, float g, float b, float a) {
        if (pts == null || pts.length < 6) return;
        if (pts.length > handLines.capacity()) return;
        handLines.position(0);
        handLines.put(pts);
        handLines.position(0);
        Matrix.setIdentityM(model, 0);
        Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
        GLES20.glUniformMatrix4fv(uMvpS, 1, false, mvp, 0);
        GLES20.glUniform4f(uColorS, r, g, b, a);
        GLES20.glLineWidth(6f);
        GLES20.glEnableVertexAttribArray(aPosS);
        GLES20.glVertexAttribPointer(aPosS, 3, GLES20.GL_FLOAT, false, 0, handLines);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, pts.length / 3);
        GLES20.glDisableVertexAttribArray(aPosS);
    }

    private void drawReticle(float headYaw) {
        if (!shell.reticleVisible()) return;
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glUseProgram(progReticle);

        float dist = shell.gazeDistance();
        float size = dist * 0.035f;

        // billboard: use the camera basis so the quad always faces the viewer
        float rx = view[0], ry = view[4], rz = view[8];
        float ux = view[1], uy = view[5], uz = view[9];
        float bx = view[2], by = view[6], bz = view[10];
        float px = -bx * dist, py = -by * dist, pz = -bz * dist;

        model[0] = rx * size; model[1] = ry * size; model[2] = rz * size;  model[3] = 0;
        model[4] = ux * size; model[5] = uy * size; model[6] = uz * size;  model[7] = 0;
        model[8] = bx;        model[9] = by;        model[10] = bz;        model[11] = 0;
        model[12] = px;       model[13] = py;       model[14] = pz;        model[15] = 1;

        Matrix.multiplyMM(mvp, 0, viewProj, 0, model, 0);
        GLES20.glUniformMatrix4fv(uMvpR, 1, false, mvp, 0);
        int uTM = GLES20.glGetUniformLocation(progReticle, "uTexM");
        GLES20.glUniformMatrix4fv(uTM, 1, false, GLUtil.IDENTITY, 0);
        GLES20.glUniform1f(uProgR, shell.dwellProgress());
        GLES20.glUniform1f(uActiveR, shell.gazeOnTarget() ? 1f : 0f);

        drawBuffers(aPosR, aUvR, quadPos, quadUv);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
    }

    private void presentEye(int eye) {
        GLES20.glViewport(eye * eyeW, 0, eyeW, screenH);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glUseProgram(progDistort);

        boolean on = prefs.distortion();
        boolean flipX = prefs.flipX();
        boolean flipY = prefs.flipY();
        float cx = prefs.lensCenterX();
        // Mirrored horizontally: this half of the screen now sits behind the
        // other lens, so the lens centre offset mirrors with it.
        if (flipX) cx = 1f - cx;
        GLES20.glUniform2f(uCenterD, eye == 0 ? cx : 1f - cx, 0.5f);
        GLES20.glUniform1f(uK1D, on ? prefs.lensK1() : 0f);
        GLES20.glUniform1f(uK2D, on ? prefs.lensK2() : 0f);
        GLES20.glUniform1f(uScaleD, on ? prefs.lensScale() : 1f);
        GLES20.glUniform1f(uAspectD, screenH / (float) eyeW);
        GLES20.glUniform1f(uChromaD, on ? prefs.chroma() : 0f);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
        GLES20.glUniform1i(uTexD, 0);

        // Mirror / flip happens here, on the way from the eye buffer to the
        // glass: one place, applied to absolutely everything on screen, and
        // independent of head tracking. Which combination a given headset needs
        // depends on how the phone sits in it, so both are plain switches.
        int uTM = GLES20.glGetUniformLocation(progDistort, "uTexM");
        Matrix.setIdentityM(uvM, 0);
        if (flipX || flipY) {
            Matrix.translateM(uvM, 0, 0.5f, 0.5f, 0f);
            Matrix.scaleM(uvM, 0, flipX ? -1f : 1f, flipY ? -1f : 1f, 1f);
            Matrix.translateM(uvM, 0, -0.5f, -0.5f, 0f);
        }
        GLES20.glUniformMatrix4fv(uTM, 1, false, uvM, 0);

        drawBuffers(aPosD, aUvD, ndcPos, ndcUv);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
    }

    // --------------------------------------------------------------- helpers

    private void bindTexture(boolean external, int tex, int uniform) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(external ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(uniform, 0);
    }

    private void drawBuffers(int aP, int aU, java.nio.FloatBuffer pos, java.nio.FloatBuffer uv) {
        pos.position(0); uv.position(0);
        GLES20.glEnableVertexAttribArray(aP);
        GLES20.glVertexAttribPointer(aP, 3, GLES20.GL_FLOAT, false, 0, pos);
        GLES20.glEnableVertexAttribArray(aU);
        GLES20.glVertexAttribPointer(aU, 2, GLES20.GL_FLOAT, false, 0, uv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aP);
        GLES20.glDisableVertexAttribArray(aU);
    }
}
