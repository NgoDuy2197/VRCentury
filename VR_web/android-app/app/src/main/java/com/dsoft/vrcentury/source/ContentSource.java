package com.dsoft.vrcentury.source;

/** Anything that can be drawn onto a VR panel. */
public interface ContentSource {

    int GAZE_HOVER = 0;
    int GAZE_CLICK = 1;

    /** GL texture name, or 0 when nothing is ready yet. */
    int textureId();

    /**
     * False until real pixels have landed in the texture. A freshly created
     * SurfaceTexture holds an unwritten YUV buffer, which samples as bright
     * green, so the renderer must not draw the panel before this turns true.
     */
    boolean hasFrame();

    /**
     * Stops sockets, decoders, players and worker threads. Safe to call from any
     * thread, unlike {@link #release()} which also deletes GL objects and must
     * run on the GL thread.
     */
    void stopIo();

    /** true when the texture is GL_TEXTURE_EXTERNAL_OES. */
    boolean isExternal();

    /** 4x4 texture matrix (identity for plain 2D textures). */
    float[] texMatrix();

    /** Content aspect ratio (width / height). */
    float aspect();

    /** Called on the GL thread once per frame before drawing. */
    void onGlFrame();

    /** Gaze interaction. u,v are 0..1 across the panel. */
    void onGaze(float u, float v, int action);

    /** Continuous scrolling, in content pixels. */
    void onScroll(float dx, float dy);

    void release();
}
