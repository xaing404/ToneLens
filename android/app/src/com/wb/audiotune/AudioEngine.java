package com.wb.audiotune;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 播放 + 同步采集引擎。
 * 关键点：
 *  - 先开录音再播放（预滚 300 ms），保证扫频起点一定落在录音内；
 *  - 录音源按 UNPROCESSED → VOICE_RECOGNITION → MIC 回退，并记录实际使用项；
 *  - 全程 48 kHz 单声道 FLOAT，避免系统重采样与量化差异。
 */
public final class AudioEngine {

    public static final int FS = 48000;
    private static final String TAG = "AudioTune";

    public static final class Stats {
        public String source = "?";
        public int sampleRate = FS;
        public int frames = 0;
        public long elapsedMs = 0;
        public float peak = 0f;
        public double rms = 0d;
        public boolean clipped = false;
    }

    private AudioEngine() {
    }

    public static Stats measure(Context ctx, float[] signal, EqChain eq, File pcmOut) throws Exception {
        Stats st = new Stats();
        long t0 = System.currentTimeMillis();

        int minBuf = AudioRecord.getMinBufferSize(FS,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        int bufBytes = Math.max(minBuf * 4, FS / 2 * 4);

        AudioRecord rec = null;
        int[] sources = {
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        String[] names = {"UNPROCESSED", "VOICE_RECOGNITION", "MIC"};
        for (int i = 0; i < sources.length; i++) {
            AudioRecord r = null;
            try {
                r = new AudioRecord.Builder()
                        .setAudioSource(sources[i])
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                .setSampleRate(FS)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .build())
                        .setBufferSizeInBytes(bufBytes)
                        .build();
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    r.release();
                    continue;
                }
                r.startRecording();
                if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    r.release();
                    continue;
                }
                rec = r;
                st.source = names[i];
                break;
            } catch (Throwable t) {
                Log.w(TAG, "source " + names[i] + " failed: " + t);
                if (r != null) {
                    try {
                        r.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (rec == null) {
            throw new IllegalStateException("no usable AudioRecord");
        }

        final int totalFrames = signal.length + (int) (1.3 * FS);
        final AudioRecord frec = rec;
        final File outFile = pcmOut;
        final Stats fst = st;

        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                float[] buf = new float[4096];
                ByteBuffer bb = ByteBuffer.allocate(buf.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                BufferedOutputStream fos = null;
                int written = 0;
                double sumSq = 0;
                float peak = 0f;
                boolean clipped = false;
                try {
                    fos = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 16);
                    while (written < totalFrames) {
                        int want = Math.min(buf.length, totalFrames - written);
                        int n = frec.read(buf, 0, want, AudioRecord.READ_BLOCKING);
                        if (n <= 0) {
                            break;
                        }
                        bb.clear();
                        for (int i = 0; i < n; i++) {
                            float v = buf[i];
                            bb.putFloat(v);
                            sumSq += v * (double) v;
                            float a = Math.abs(v);
                            if (a > peak) {
                                peak = a;
                            }
                            if (a >= 0.999f) {
                                clipped = true;
                            }
                        }
                        fos.write(bb.array(), 0, n * 4);
                        written += n;
                    }
                } catch (IOException e) {
                    Log.e(TAG, "write pcm failed", e);
                } finally {
                    if (fos != null) {
                        try {
                            fos.close();
                        } catch (IOException ignored) {
                        }
                    }
                    fst.frames = written;
                    fst.peak = peak;
                    fst.rms = written > 0 ? Math.sqrt(sumSq / written) : 0;
                    fst.clipped = clipped;
                }
            }
        }, "rec");

        reader.start();
        Thread.sleep(300);

        playBlocking(signal, eq);

        reader.join(15000);
        try {
            rec.stop();
        } catch (Throwable ignored) {
        }
        rec.release();

        st.elapsedMs = System.currentTimeMillis() - t0;
        st.sampleRate = FS;
        return st;
    }

    public static void playBlocking(float[] signal, EqChain eq) {
        int minBuf = AudioTrack.getMinBufferSize(FS,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        int bufBytes = Math.max(minBuf * 2, 8192);

        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(FS)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

        eq.reset();
        track.play();
        float[] chunk = new float[1024];
        int pos = 0;
        while (pos < signal.length) {
            int n = Math.min(chunk.length, signal.length - pos);
            for (int i = 0; i < n; i++) {
                chunk[i] = eq.process(signal[pos + i]);
            }
            int off = 0;
            while (off < n) {
                int w = track.write(chunk, off, n - off, AudioTrack.WRITE_BLOCKING);
                if (w <= 0) {
                    break;
                }
                off += w;
            }
            pos += n;
        }
        // 等待缓冲区播完
        try {
            Thread.sleep(150);
        } catch (InterruptedException ignored) {
        }
        try {
            track.stop();
        } catch (Throwable ignored) {
        }
        track.release();
    }
}
