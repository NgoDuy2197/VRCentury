package com.dsoft.vrcentury.source;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.util.Log;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Plays the raw PCM the desktop server sends alongside the video.
 *
 * A bounded queue keeps latency in check: if the network hiccups and packets
 * pile up, the oldest ones are dropped rather than played late, which is the
 * right trade-off when the audio has to stay in sync with a live screen.
 */
public class AudioPlayer {

    private static final String TAG = "AudioPlayer";

    /** ~20 ms per packet, so 12 packets is a quarter second of slack. */
    private static final int QUEUE_CAPACITY = 12;

    private final int sampleRate;
    private final int channels;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running = false;
    private volatile int dropped = 0;
    private volatile String error = "";
    private volatile long lastDataAt = 0;
    private volatile long windowStart = 0;
    private volatile long windowBytes = 0;
    private volatile int kbPerSec = 0;

    public AudioPlayer(int sampleRate, int channels) {
        this.sampleRate = sampleRate > 0 ? sampleRate : 48000;
        this.channels = channels == 1 ? 1 : 2;
    }

    public int dropped() { return dropped; }

    /** Empty when the track is playing; otherwise why there is no sound. */
    public String error() { return error; }

    /** True while packets keep arriving - the PC really is sending audio. */
    public boolean live() { return System.currentTimeMillis() - lastDataAt < 800; }

    public int kbPerSec() { return kbPerSec; }

    public void start() {
        int channelMask = channels == 1
                ? AudioFormat.CHANNEL_OUT_MONO
                : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = sampleRate * channels * 2 / 10;
        int bufSize = Math.max(minBuf * 2, sampleRate * channels * 2 / 10);   // ~100 ms

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build();
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build();

        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }

        try {
            track = b.build();
            track.play();
        } catch (Exception e) {
            // Some devices refuse the low-latency path with this buffer size.
            // Silence with only a log line is the worst outcome here, so try the
            // plain configuration and remember the reason if that fails too.
            Log.w(TAG, "AudioTrack (low latency) failed, retrying plain", e);
            try {
                track = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(minBuf > 0 ? minBuf * 2 : bufSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                track.play();
            } catch (Exception e2) {
                error = String.valueOf(e2.getMessage());
                Log.w(TAG, "AudioTrack failed", e2);
                track = null;
                return;
            }
        }

        running = true;
        thread = new Thread(this::loop, "vr-audio");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    /** Copies len bytes out of buf (the caller reuses its buffer). */
    public void enqueue(byte[] buf, int len) {
        if (!running || len <= 0) return;
        long now = System.currentTimeMillis();
        lastDataAt = now;
        windowBytes += len;
        if (now - windowStart >= 1000) {
            kbPerSec = (int) (windowBytes * 1000 / Math.max(1, now - windowStart) / 1024);
            windowStart = now;
            windowBytes = 0;
        }
        byte[] copy = new byte[len];
        System.arraycopy(buf, 0, copy, 0, len);
        if (!queue.offer(copy)) {
            queue.poll();               // drop the oldest chunk, stay close to live
            queue.offer(copy);
            dropped++;
        }
    }

    private void loop() {
        while (running) {
            byte[] chunk;
            try {
                chunk = queue.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (chunk == null || track == null) continue;
            try {
                int off = 0;
                while (off < chunk.length && running) {
                    int n = track.write(chunk, off, chunk.length - off);
                    if (n <= 0) break;
                    off += n;
                }
            } catch (IllegalStateException e) {
                break;
            }
        }
    }

    public void release() {
        running = false;
        if (thread != null) { thread.interrupt(); thread = null; }
        queue.clear();
        if (track != null) {
            try { track.pause(); track.flush(); track.stop(); } catch (Exception ignored) { }
            try { track.release(); } catch (Exception ignored) { }
            track = null;
        }
    }
}
