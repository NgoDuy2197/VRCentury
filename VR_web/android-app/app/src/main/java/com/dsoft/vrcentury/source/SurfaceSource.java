package com.dsoft.vrcentury.source;

import android.graphics.SurfaceTexture;
import android.opengl.Matrix;
import android.view.Surface;

import com.dsoft.vrcentury.gl.GLUtil;

/**
 * Base for sources that render into a SurfaceTexture (WebView, video, stream, camera).
 * The GL texture is created lazily on the GL thread.
 */
public abstract class SurfaceSource implements ContentSource {

    protected int texId = 0;
    protected SurfaceTexture surfaceTexture;
    protected Surface surface;
    protected final float[] texM = new float[16];
    protected int width, height;
    private volatile boolean frameAvailable = false;
    private volatile boolean surfaceReady = false;
    private volatile boolean gotFirstFrame = false;

    protected SurfaceSource(int width, int height) {
        this.width = Math.max(16, width);
        this.height = Math.max(16, height);
        Matrix.setIdentityM(texM, 0);
    }

    /** Called on the GL thread the first time the surface exists. */
    protected abstract void onSurfaceReady(Surface surface, int w, int h);

    private void ensureSurface() {
        if (texId != 0) return;
        texId = GLUtil.newOesTexture();
        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setDefaultBufferSize(width, height);
        surfaceTexture.setOnFrameAvailableListener(st -> frameAvailable = true);
        surface = new Surface(surfaceTexture);
        surfaceReady = true;
        onSurfaceReady(surface, width, height);
    }

    public boolean surfaceReady() { return surfaceReady; }

    @Override public int textureId() { return texId; }
    @Override public boolean isExternal() { return true; }
    @Override public float[] texMatrix() { return texM; }
    @Override public float aspect() { return width / (float) height; }

    @Override public boolean hasFrame() { return gotFirstFrame; }

    @Override
    public void onGlFrame() {
        ensureSurface();
        if (frameAvailable && surfaceTexture != null) {
            frameAvailable = false;
            try {
                surfaceTexture.updateTexImage();
                surfaceTexture.getTransformMatrix(texM);
                gotFirstFrame = true;
            } catch (RuntimeException ignored) { }
        }
    }

    @Override public void onGaze(float u, float v, int action) { }
    @Override public void onScroll(float dx, float dy) { }

    /** Subclasses override to tear down their own I/O; nothing to do here. */
    @Override public void stopIo() { }

    @Override
    public void release() {
        stopIo();
        surfaceReady = false;
        gotFirstFrame = false;
        if (surface != null) { surface.release(); surface = null; }
        if (surfaceTexture != null) { surfaceTexture.release(); surfaceTexture = null; }
        GLUtil.deleteTexture(texId);
        texId = 0;
    }
}
