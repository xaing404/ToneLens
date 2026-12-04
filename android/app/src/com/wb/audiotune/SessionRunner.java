package com.wb.audiotune;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataOutputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次"播放 + 采集"的编排。
 *
 * <p>这是从 {@code MainActivity} 里原样搬出来的探针逻辑：<b>adb 探针模式</b>与
 * <b>界面模式</b>共用同一份实现，保证两条路径写出的
 * {@code rec_<tag>.pcm} / {@code meta_<tag>.json} / {@code done_<tag>.json}
 * 完全一致——否则控制端 {@code deployment/run_take.py} 与界面量出来的就不是同一套数据。
 *
 * <p>不可动摇的三条：
 * <ul>
 *   <li>测量链路只加 preamp，makeup 与软限幅强制关闭（否则测到的是限幅后的响应）；</li>
 *   <li>采样率固定 48 kHz 单声道 FLOAT，不让系统重采样；</li>
 *   <li>dsptest 写盘沿用 {@code DataOutputStream.writeInt(floatToIntBits)}，
 *       字节序与控制端比对脚本保持一致，不做"顺手优化"。</li>
 * </ul>
 */
public final class SessionRunner {

    private static final String TAG = "AudioTune";

    public static final String MODE_MEASURE = "measure";
    public static final String MODE_PLAY = "play";
    public static final String MODE_INFO = "info";
    public static final String MODE_DSPTEST = "dsptest";

    /** 一次运行的结论，供探针打印或界面展示。 */
    public static final class Result {
        public String message = "";
        public JSONObject meta;
        public JSONObject done;
        public File pcmFile;
        public AudioEngine.Stats stats;
        public int volume = -1;
        public int volumeMax = -1;
        public File dir;
    }

    private SessionRunner() {
    }

    public static File outputDir(Context ctx) throws Exception {
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) {
            dir = ctx.getFilesDir();
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        return dir;
    }

    public static Result run(Context ctx, String mode, String signal, String tag,
                             String eqJson, int volume, int loops) throws Exception {
        Result res = new Result();
        File dir = outputDir(ctx);
        res.dir = dir;

        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (volume >= 0) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(volume, maxVol), 0);
        }
        int curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        res.volume = curVol;
        res.volumeMax = maxVol;

        if (MODE_INFO.equals(mode)) {
            JSONObject o = deviceInfo(am);
            write(new File(dir, "info.json"), o.toString(2));
            write(new File(dir, "done_info.json"), "{\"status\":\"ok\"}");
            res.message = "info ok";
            return res;
        }

        WavLoader.Wav wav;
        InputStream in = ctx.getAssets().open("tones/" + signal + ".wav");
        try {
            wav = WavLoader.load(in);
        } finally {
            in.close();
        }

        // 测量链路必须保持线性：只加 preamp，不加 makeup，也不触发限幅。
        // 否则测试音会被压缩，测出来的频响是"限幅后"的，闭环验证失效。
        EqChain chain = buildEq(eqJson, !MODE_MEASURE.equals(mode));

        if (MODE_DSPTEST.equals(mode)) {
            // 纯 DSP 验证：把测试音过一遍 EQ 链，结果写盘，由控制端与模型比对
            chain.reset();
            float[] out = new float[wav.samples.length];
            float peak = 0f;
            for (int i = 0; i < wav.samples.length; i++) {
                out[i] = chain.process(wav.samples[i]);
                peak = Math.max(peak, Math.abs(out[i]));
            }
            File dspFile = new File(dir, "dsp_" + tag + ".pcm");
            DataOutputStream dos = new DataOutputStream(
                    new BufferedOutputStream(new FileOutputStream(dspFile), 1 << 16));
            try {
                for (float v : out) {
                    dos.writeInt(Float.floatToIntBits(v));
                }
            } finally {
                dos.close();
            }
            JSONObject d = new JSONObject();
            d.put("status", "ok");
            d.put("tag", tag);
            d.put("frames", out.length);
            d.put("peak", peak);
            write(new File(dir, "done_" + tag + ".json"), d.toString());
            res.done = d;
            res.pcmFile = dspFile;
            res.message = "dsptest ok peak=" + peak;
            return res;
        }

        if (MODE_PLAY.equals(mode)) {
            for (int i = 0; i < loops; i++) {
                AudioEngine.playBlocking(wav.samples, chain);
            }
            JSONObject d = new JSONObject();
            d.put("status", "ok");
            d.put("mode", "play");
            write(new File(dir, "done_" + tag + ".json"), d.toString());
            res.done = d;
            res.message = "play ok " + loops + "x " + wav.durationSec() + "s";
            return res;
        }

        File pcm = new File(dir, "rec_" + tag + ".pcm");
        AudioEngine.Stats st = AudioEngine.measure(ctx, wav.samples, chain, pcm);
        res.stats = st;
        res.pcmFile = pcm;

        JSONObject meta = new JSONObject();
        meta.put("tag", tag);
        meta.put("signal", signal);
        meta.put("signal_duration_s", round(wav.durationSec(), 3));
        meta.put("source", st.source);
        meta.put("sample_rate", st.sampleRate);
        meta.put("frames", st.frames);
        meta.put("duration_s", round(st.frames / (double) st.sampleRate, 3));
        meta.put("peak", round(st.peak, 5));
        meta.put("peak_dbfs", round(20 * Math.log10(Math.max(st.peak, 1e-9)), 2));
        meta.put("rms_dbfs", round(20 * Math.log10(Math.max(st.rms, 1e-9)), 2));
        meta.put("clipped", st.clipped);
        meta.put("elapsed_ms", st.elapsedMs);
        meta.put("eq", eqJson == null ? "{}" : eqJson);
        meta.put("model", Build.MODEL);
        meta.put("sdk", Build.VERSION.SDK_INT);
        meta.put("volume", curVol);
        meta.put("volume_max", maxVol);
        meta.put("ts", System.currentTimeMillis());
        write(new File(dir, "meta_" + tag + ".json"), meta.toString(2));
        res.meta = meta;

        JSONObject done = new JSONObject();
        done.put("status", "ok");
        done.put("tag", tag);
        done.put("frames", st.frames);
        done.put("source", st.source);
        write(new File(dir, "done_" + tag + ".json"), done.toString());
        res.done = done;

        res.message = "measure ok " + tag + " frames=" + st.frames + " src=" + st.source;
        return res;
    }

    /**
     * 解析 EQ JSON 并构造滤波链。
     *
     * @param withMakeup 播放验证时为 true；测量时必须为 false
     */
    public static EqChain buildEq(String eqJson, boolean withMakeup) {
        if (eqJson == null || eqJson.trim().isEmpty() || "{}".equals(eqJson.trim())) {
            return EqChain.identity();
        }
        try {
            JSONObject o = new JSONObject(eqJson);
            double preamp = o.optDouble("preamp_db", 0.0);
            double makeup = withMakeup ? o.optDouble("makeup_db", 0.0) : 0.0;
            JSONArray arr = o.optJSONArray("filters");
            List<Biquad> list = new ArrayList<Biquad>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject f = arr.getJSONObject(i);
                    String kind = f.optString("kind", "peak");
                    double f0 = f.optDouble("freq", 1000);
                    double g = f.optDouble("gain_db", 0);
                    double q = f.optDouble("q", 1.0);
                    if (f0 < 20 || f0 > AudioEngine.FS / 2.0 - 100) {
                        continue;
                    }
                    list.add(Biquad.of(kind, f0, g, Math.max(q, 0.1), AudioEngine.FS));
                }
            }
            return new EqChain(list, preamp, makeup);
        } catch (Exception e) {
            Log.w(TAG, "bad eq json, fallback identity", e);
            return EqChain.identity();
        }
    }

    public static JSONObject deviceInfo(AudioManager am) throws Exception {
        JSONObject o = new JSONObject();
        o.put("model", Build.MODEL);
        o.put("device", Build.DEVICE);
        o.put("brand", Build.BRAND);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("release", Build.VERSION.RELEASE);
        o.put("abi", Build.SUPPORTED_ABIS[0]);
        o.put("native_sample_rate", nativeOutputSampleRate());
        o.put("unprocessed_supported",
                am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        o.put("max_music_volume", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return o;
    }

    public static int nativeOutputSampleRate() {
        try {
            return android.media.AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            return -1;
        }
    }

    static String safe(String v, String def) {
        return v == null || v.isEmpty() ? def : v;
    }

    static double round(double v, int digits) {
        double p = Math.pow(10, digits);
        return Math.round(v * p) / p;
    }

    static void write(File f, String content) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(content.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
    }
}
