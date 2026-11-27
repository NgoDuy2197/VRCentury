package com.dsoft.vrcentury.source;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.util.Log;
import android.view.Surface;

import com.dsoft.vrcentury.gl.GLUtil;

import java.io.InputStream;

/**
 * Plays a local image or video from the device gallery.
 *
 * Images become a plain GL_TEXTURE_2D; videos go through MediaPlayer into the
 * inherited SurfaceTexture. Projection (flat / 180 / 360) is decided by the renderer.
 */
public class MediaSource extends SurfaceSource {

    public static final int PROJ_FLAT = 0;
    public static final int PROJ_180 = 1;
    public static final int PROJ_360 = 2;

    private final Context ctx;
    private final Uri uri;
    private final boolean isVideo;
    public int projection = PROJ_FLAT;

    private MediaPlayer player;
    private Bitmap pendingBitmap;
    private int imageTex = 0;
    private float imageAspect = 16f / 9f;
    private volatile boolean prepared = false;
    private volatile String error = null;
    private volatile boolean finished = false;
    private boolean loop = true;
    private Runnable onFinished;

    public MediaSource(Context ctx, Uri uri, boolean isVideo, int projection) {
        super(isVideo ? 1920 : 16, isVideo ? 1080 : 16);
        this.ctx = ctx;
        this.uri = uri;
        this.isVideo = isVideo;
        this.projection = projection;
        if (isVideo) {
            probeVideoSize();
        } else {
            // Decoding a 12 MP photo takes long enough to drop frames, so it
            // happens on a worker and the texture is uploaded when it lands.
            Thread t = new Thread(this::loadBitmap, "vr-image-decode");
            t.setDaemon(true);
            t.start();
        }
    }

    /** In a slideshow the clip must end so the next item can start. */
    public void setLoop(boolean loop) {
        this.loop = loop;
        if (player != null) {
            try { player.setLooping(loop); } catch (IllegalStateException ignored) { }
        }
    }

    public void setOnFinished(Runnable r) { this.onFinished = r; }

    public boolean finished() { return finished; }

    public boolean isVideo() { return isVideo; }
    public String error()    { return error; }

    private void probeVideoSize() {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            String w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            int vw = w == null ? 1920 : Integer.parseInt(w);
            int vh = h == null ? 1080 : Integer.parseInt(h);
            int rot = r == null ? 0 : Integer.parseInt(r);
            if (rot == 90 || rot == 270) { int t = vw; vw = vh; vh = t; }
            width = Math.max(16, vw);
            height = Math.max(16, vh);
        } catch (Exception e) {
            Log.w("MediaSource", "probe failed: " + e);
        } finally {
            try { mmr.release(); } catch (Exception ignored) { }
        }
    }

    private void loadBitmap() {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            BitmapFactory.decodeStream(in, null, bounds);
            if (in != null) in.close();

            int max = 4096;
            int sample = 1;
            while (bounds.outWidth / sample > max || bounds.outHeight / sample > max) sample *= 2;

            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            in = ctx.getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in, null, o);
            if (in != null) in.close();

            if (bmp == null) { error = "decode failed"; return; }
            pendingBitmap = bmp;
            imageAspect = bmp.getWidth() / (float) bmp.getHeight();
            width = bmp.getWidth();
            height = bmp.getHeight();
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            Log.w("MediaSource", "image load failed", e);
        }
    }

    @Override
    protected void onSurfaceReady(Surface surface, int w, int h) {
        if (!isVideo) return;
        try {
            player = new MediaPlayer();
            player.setDataSource(ctx, uri);
            player.setSurface(surface);
            player.setLooping(loop);
            player.setOnPreparedListener(mp -> { prepared = true; mp.start(); });
            player.setOnCompletionListener(mp -> {
                finished = true;
                Runnable r = onFinished;
                if (r != null) r.run();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                error = "player " + what + "/" + extra;
                finished = true;
                Runnable r = onFinished;
                if (r != null) r.run();
                return true;
            });
            player.prepareAsync();
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            Log.w("MediaSource", "player failed", e);
        }
    }

    @Override
    public int textureId() { return isVideo ? super.textureId() : imageTex; }

    @Override
    public boolean isExternal() { return isVideo; }

    @Override
    public float[] texMatrix() { return isVideo ? texM : GLUtil.IDENTITY; }

    @Override
    public float aspect() { return isVideo ? super.aspect() : imageAspect; }

    @Override
    public boolean hasFrame() { return isVideo ? super.hasFrame() : imageTex != 0; }

    @Override
    public void onGlFrame() {
        if (isVideo) { super.onGlFrame(); return; }
        if (pendingBitmap != null) {
            if (imageTex == 0) imageTex = GLUtil.newTexture2D();
            GLUtil.upload(imageTex, pendingBitmap);
            pendingBitmap.recycle();
            pendingBitmap = null;
        }
    }

    // ---- playback controls ----------------------------------------------

    /**
     * Pause / resume. Starting again clears {@link #finished}: the flag is what
     * the slideshow watches to roll on to the next clip, so a clip the user
     * rewound and started again must stop looking like a clip that has ended -
     * otherwise auto-advance skips it the moment it is playing again.
     */
    public void togglePlay() {
        if (player == null || !prepared) return;
        try {
            if (player.isPlaying()) {
                player.pause();
            } else {
                finished = false;
                player.start();
            }
        } catch (IllegalStateException ignored) { }
    }

    /** Relative seek, clamped to the clip. Same reasoning about {@code finished}. */
    public void seekBy(int ms) {
        if (player == null || !prepared) return;
        try {
            int dur = player.getDuration();
            int p = Math.max(0, Math.min(dur, player.getCurrentPosition() + ms));
            player.seekTo(p);
            if (p < dur) finished = false;
        } catch (IllegalStateException ignored) { }
    }

    public int positionMs() {
        try { return player != null && prepared ? player.getCurrentPosition() : 0; }
        catch (IllegalStateException e) { return 0; }
    }

    public int durationMs() {
        try { return player != null && prepared ? player.getDuration() : 0; }
        catch (IllegalStateException e) { return 0; }
    }

    public boolean playing() {
        try { return player != null && prepared && player.isPlaying(); }
        catch (IllegalStateException e) { return false; }
    }

    public void setVolume(float v) {
        if (player != null) try { player.setVolume(v, v); } catch (IllegalStateException ignored) { }
    }

    @Override
    public void stopIo() {
        if (player != null) {
            try { player.stop(); } catch (IllegalStateException ignored) { }
            player.release();
            player = null;
        }
    }

    @Override
    public void release() {
        stopIo();
        if (pendingBitmap != null) { pendingBitmap.recycle(); pendingBitmap = null; }
        if (imageTex != 0) { GLUtil.deleteTexture(imageTex); imageTex = 0; }
        super.release();
    }
}
