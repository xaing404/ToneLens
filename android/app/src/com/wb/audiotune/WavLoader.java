package com.wb.audiotune;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 极简 WAV 读取器：仅支持 PCM16 / 单双声道 / 48 kHz（测试音资产足够）。 */
public final class WavLoader {

    public static final class Wav {
        public final int sampleRate;
        public final float[] samples;
        public final int channels;

        Wav(int sampleRate, int channels, float[] samples) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.samples = samples;
        }

        public float durationSec() {
            return samples.length / (float) sampleRate;
        }
    }

    private WavLoader() {
    }

    public static Wav load(InputStream in) throws IOException {
        byte[] all = readAll(in);
        if (all.length < 44) {
            throw new IOException("wav too short: " + all.length);
        }
        ByteBuffer bb = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        String riff = new String(all, 0, 4, "US-ASCII");
        String wave = new String(all, 8, 4, "US-ASCII");
        if (!"RIFF".equals(riff) || !"WAVE".equals(wave)) {
            throw new IOException("not a RIFF/WAVE file");
        }

        int pos = 12;
        int sampleRate = 48000;
        int channels = 1;
        int bits = 16;
        int dataOff = -1;
        int dataLen = 0;

        while (pos + 8 <= all.length) {
            String id = new String(all, pos, 4, "US-ASCII");
            int size = bb.getInt(pos + 4);
            if (size < 0) {
                size = all.length - pos - 8;
            }
            if ("fmt ".equals(id)) {
                channels = bb.getShort(pos + 10) & 0xFFFF;
                sampleRate = bb.getInt(pos + 12);
                bits = bb.getShort(pos + 22) & 0xFFFF;
            } else if ("data".equals(id)) {
                dataOff = pos + 8;
                dataLen = Math.min(size, all.length - dataOff);
                break;
            }
            pos += 8 + size + (size & 1);
        }

        if (dataOff < 0 || dataLen <= 0) {
            throw new IOException("no data chunk");
        }
        if (bits != 16) {
            throw new IOException("only PCM16 supported, got " + bits);
        }

        int frames = dataLen / (2 * channels);
        float[] out = new float[frames];
        int p = dataOff;
        for (int i = 0; i < frames; i++) {
            float acc = 0f;
            for (int c = 0; c < channels; c++) {
                short s = bb.getShort(p);
                p += 2;
                acc += s / 32768f;
            }
            out[i] = acc / channels;
        }
        return new Wav(sampleRate, channels, out);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
