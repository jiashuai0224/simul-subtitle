package io.github.korenkrita.simulsub.hook;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.media.AudioTrack;
import android.media.AudioFormat;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Non-blocking TikTok-process PCM sender. AudioTrack hook callbacks only copy/normalize data and
 * enqueue complete 20 ms frames; a dedicated worker owns the local socket and reconnect loop.
 */
final class HookPcmSocketClient {
    private static final String SOCKET_NAME = "simulsub_hook_pcm_v1";
    private static final int MAGIC = 0x53535043; // SSPC
    private static final int VERSION = 1;
    private static final int TARGET_RATE = 16000;
    private static final int FRAME_BYTES = 640; // 20 ms, mono PCM16
    private static final int MAX_QUEUE = 64;
    private static final String TAG = "SimulSubHookPCM";
    private static volatile boolean firstFrameLogged = false;

    private static final ArrayBlockingQueue<byte[]> QUEUE = new ArrayBlockingQueue<>(MAX_QUEUE);
    private static final Object BUFFER_LOCK = new Object();
    private static byte[] pending = new byte[FRAME_BYTES * 4];
    private static int pendingSize = 0;
    private static volatile boolean started = false;

    private HookPcmSocketClient() {}

    static void start() {
        if (started) return;
        synchronized (HookPcmSocketClient.class) {
            if (started) return;
            started = true;
            Thread worker = new Thread(HookPcmSocketClient::sendLoop, "SimulSub-PcmSender");
            worker.setDaemon(true);
            worker.start();
        }
    }

    static void offerShorts(AudioTrack track, short[] source, int offset, int length) {
        if (!started || source == null || length <= 0) return;
        try {
            if (track.getAudioFormat() != AudioFormat.ENCODING_PCM_16BIT) return;
            int rate = track.getSampleRate();
            int channels = Math.max(1, Math.min(8, track.getChannelCount()));
            appendResampled(source, offset, length, rate, channels);
        } catch (Throwable ignored) {
            // Never let diagnostics or conversion failures interfere with TikTok playback.
        }
    }

    /** AudioTrack also accepts float PCM; normalize it instead of silently dropping the stream. */
    static void offerFloats(AudioTrack track, float[] source, int offset, int length) {
        if (!started || source == null || length <= 0) return;
        try {
            if (track.getAudioFormat() != AudioFormat.ENCODING_PCM_FLOAT) return;
            int rate = track.getSampleRate();
            int channels = Math.max(1, Math.min(8, track.getChannelCount()));
            if (rate < 8000 || rate > 192000 || length < channels) return;
            short[] normalized = new short[length];
            for (int i = 0; i < length; i++) {
                float sample = Math.max(-1.0f, Math.min(1.0f, source[offset + i]));
                normalized[i] = (short) Math.round(sample * 32767.0f);
            }
            appendResampled(normalized, 0, normalized.length, rate, channels);
        } catch (Throwable ignored) {
            // Best-effort capture only; never interfere with playback.
        }
    }

    private static void appendResampled(short[] source, int offset, int length, int rate, int channels) {
        if (rate < 8000 || rate > 192000 || length < channels) return;
        int samples = length / channels;
        int outputCount = Math.max(1, (int) (((long) samples * TARGET_RATE) / rate));
        byte[] converted = new byte[outputCount * 2];
        for (int i = 0; i < outputCount; i++) {
            double position = ((double) i * rate) / TARGET_RATE;
            int left = Math.min(samples - 1, (int) position);
            int right = Math.min(samples - 1, left + 1);
            double fraction = position - left;
            int a = downmix(source, offset, left, channels);
            int b = downmix(source, offset, right, channels);
            int value = (int) Math.round(a + (b - a) * fraction);
            value = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
            converted[i * 2] = (byte) (value & 0xff);
            converted[i * 2 + 1] = (byte) ((value >>> 8) & 0xff);
        }
        append(converted);
    }

    static void offerBytes(AudioTrack track, byte[] source, int offset, int length) {
        if (!started || source == null || length < 2) return;
        try {
            if (track.getAudioFormat() != AudioFormat.ENCODING_PCM_16BIT) return;
            int rate = track.getSampleRate();
            int channels = Math.max(1, Math.min(8, track.getChannelCount()));
            int sampleCount = length / (2 * channels);
            if (rate < 8000 || rate > 192000 || sampleCount <= 0) return;
            short[] samples = new short[sampleCount * channels];
            int usable = sampleCount * channels;
            for (int i = 0; i < usable; i++) {
                int p = offset + i * 2;
                samples[i] = (short) ((source[p] & 0xff) | (source[p + 1] << 8));
            }
            offerShorts(track, samples, 0, usable);
        } catch (Throwable ignored) {
            // Best-effort capture only.
        }
    }

    static void offerByteBuffer(AudioTrack track, ByteBuffer source, int writtenBytes) {
        if (!started || source == null || writtenBytes < 2) return;
        try {
            ByteBuffer copy = source.duplicate();
            int end = copy.position();
            int start = Math.max(0, end - writtenBytes);
            int usable = (end - start) & ~1;
            if (usable < 2) return;
            byte[] bytes = new byte[usable];
            copy.position(start);
            copy.get(bytes);
            offerBytes(track, bytes, 0, bytes.length);
        } catch (Throwable ignored) {
            // Never affect the playback callback.
        }
    }

    private static int downmix(short[] source, int offset, int frame, int channels) {
        int base = offset + frame * channels;
        if (channels == 1) return source[base];
        int sum = 0;
        for (int channel = 0; channel < channels; channel++) sum += source[base + channel];
        return sum / channels;
    }

    private static void append(byte[] bytes) {
        synchronized (BUFFER_LOCK) {
            if (pendingSize + bytes.length > pending.length) {
                int newSize = Math.max(pending.length * 2, pendingSize + bytes.length);
                pending = Arrays.copyOf(pending, Math.min(newSize, FRAME_BYTES * 64));
                if (pendingSize + bytes.length > pending.length) {
                    pendingSize = 0;
                    return;
                }
            }
            System.arraycopy(bytes, 0, pending, pendingSize, bytes.length);
            pendingSize += bytes.length;
            while (pendingSize >= FRAME_BYTES) {
                byte[] frame = Arrays.copyOfRange(pending, 0, FRAME_BYTES);
                System.arraycopy(pending, FRAME_BYTES, pending, 0, pendingSize - FRAME_BYTES);
                pendingSize -= FRAME_BYTES;
                if (!QUEUE.offer(frame)) {
                    QUEUE.poll();
                    QUEUE.offer(frame);
                }
                if (!firstFrameLogged) {
                    firstFrameLogged = true;
                    Log.i(TAG, "First normalized 16kHz mono PCM frame queued");
                }
            }
        }
    }

    private static void sendLoop() {
        while (started) {
            LocalSocket socket = null;
            DataOutputStream output = null;
            try {
                socket = new LocalSocket();
                socket.connect(new LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
                Log.i(TAG, "Connected to SimulSub PCM receiver");
                // A reconnect starts a fresh transport epoch; never replay frames queued before it.
                QUEUE.clear();
                synchronized (BUFFER_LOCK) { pendingSize = 0; }
                output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                while (started && socket.isConnected()) {
                    byte[] frame = QUEUE.poll(1, TimeUnit.SECONDS);
                    if (frame == null) continue;
                    output.writeInt(MAGIC);
                    output.writeShort(VERSION);
                    output.writeInt(frame.length);
                    output.writeLong(SystemClock.elapsedRealtime());
                    output.write(frame);
                    output.flush();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable disconnected) {
                Log.d(TAG, "PCM receiver unavailable; retrying: " + disconnected.getClass().getSimpleName());
                // The companion app may not be running yet. Keep a bounded queue and retry.
            } finally {
                if (output != null) try { output.close(); } catch (IOException ignored) {}
                if (socket != null) try { socket.close(); } catch (IOException ignored) {}
            }
            try { Thread.sleep(300); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
