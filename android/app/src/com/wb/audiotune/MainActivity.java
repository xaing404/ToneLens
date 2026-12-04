package com.wb.audiotune;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 无 UI 的探针 Activity：由 adb 以 intent extra 驱动。
 *
 * adb shell am start -n com.wb.audiotune/.MainActivity \
 *   --es mode measure --es signal sweep_full --es tag base1 \
 *   --es eq '{"preamp_db":-3.0,"filters":[...]}'
 *
 * 输出目录：/sdcard/Android/data/com.wb.audiotune/files/
 *   rec_<tag>.pcm    float32 LE 原始录音
 *   meta_<tag>.json  采集元数据
 *   done_<tag>.json  完成标记（供控制端轮询）
 */
public class MainActivity extends Activity {

    private static final String TAG = "AudioTune";
    private static final int REQ_MIC = 1001;
    private TextView statusView;
    private boolean started = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        statusView = new TextView(this);
        statusView.setTextSize(14f);
        statusView.setPadding(40, 80, 40, 40);
        setContentView(statusView);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusView.setText("requesting RECORD_AUDIO ...");
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startWork();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startWork();
            } else {
                try {
                    File dir = getExternalFilesDir(null);
                    String tag = safe(getIntent().getStringExtra("tag"), "perm");
                    write(new File(dir, "done_" + tag + ".json"),
                            "{\"status\":\"permission_denied\"}");
                } catch (Exception ignored) {
                }
                statusView.setText("RECORD_AUDIO denied");
                finish();
            }
        }
    }

    private void startWork() {
        if (started) {
            return;
        }
        started = true;
        final Intent intent = getIntent();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    msg = handle(intent);
                } catch (Throwable t) {
                    msg = "ERROR " + Log.getStackTraceString(t);
                    Log.e(TAG, msg);
                }
                final String out = msg;
                Log.i(TAG, out);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        statusView.setText(out);
                    }
                });
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
                finish();
            }
        }, "work").start();
    }

    private String handle(Intent it) throws Exception {
        String mode = safe(it.getStringExtra("mode"), "measure");
        String signal = safe(it.getStringExtra("signal"), "sweep_full");
        String tag = safe(it.getStringExtra("tag"), "run" + System.currentTimeMillis() / 1000);
        String eqJson = it.getStringExtra("eq");
        int loops = 1;
        try {
            loops = Integer.parseInt(safe(it.getStringExtra("loops"), "1"));
        } catch (Exception ignored) {
        }

        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }

        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int wantVol = it.getIntExtra("volume", -1);
        if (wantVol >= 0) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(wantVol, maxVol), 0);
        }
        int curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);

        if ("info".equals(mode)) {
            JSONObject o = deviceInfo(am);
            write(new File(dir, "info.json"), o.toString(2));
            write(new File(dir, "done_info.json"), "{\"status\":\"ok\"}");
            return "info ok";
        }

        WavLoader.Wav wav;
        InputStream in = getAssets().open("tones/" + signal + ".wav");
        try {
            wav = WavLoader.load(in);
        } finally {
            in.close();
        }

        // 测量链路必须保持线性：只加 preamp，不加 makeup，也不触发限幅。
        // 否则测试音会被压缩，测出来的频响是"限幅后"的，闭环验证失效。
        EqChain chain = buildEq(eqJson, !"measure".equals(mode));

        if ("dsptest".equals(mode)) {
            // 纯 DSP 验证：把测试音过一遍 EQ 链，结果写盘，由控制端与模型比对
            chain.reset();
            float[] out = new float[wav.samples.length];
            float peak = 0f;
            for (int i = 0; i < wav.samples.length; i++) {
                out[i] = chain.process(wav.samples[i]);
                peak = Math.max(peak, Math.abs(out[i]));
            }
            java.io.DataOutputStream dos = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(new FileOutputStream(
                            new File(dir, "dsp_" + tag + ".pcm")), 1 << 16));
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
            return "dsptest ok peak=" + peak;
        }

        if ("play".equals(mode)) {
            for (int i = 0; i < loops; i++) {
                AudioEngine.playBlocking(wav.samples, chain);
            }
            write(new File(dir, "done_" + tag + ".json"), "{\"status\":\"ok\",\"mode\":\"play\"}");
            return "play ok " + loops + "x " + wav.durationSec() + "s";
        }

        File pcm = new File(dir, "rec_" + tag + ".pcm");
        AudioEngine.Stats st = AudioEngine.measure(this, wav.samples, chain, pcm);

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

        JSONObject done = new JSONObject();
        done.put("status", "ok");
        done.put("tag", tag);
        done.put("frames", st.frames);
        done.put("source", st.source);
        write(new File(dir, "done_" + tag + ".json"), done.toString());

        return "measure ok " + tag + " frames=" + st.frames + " src=" + st.source;
    }

    private JSONObject deviceInfo(AudioManager am) throws Exception {
        JSONObject o = new JSONObject();
        o.put("model", Build.MODEL);
        o.put("device", Build.DEVICE);
        o.put("brand", Build.BRAND);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("release", Build.VERSION.RELEASE);
        o.put("abi", Build.SUPPORTED_ABIS[0]);
        o.put("native_sample_rate", AudioTrackSampleRate());
        o.put("unprocessed_supported",
                am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        o.put("max_music_volume", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return o;
    }

    private int AudioTrackSampleRate() {
        try {
            return android.media.AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            return -1;
        }
    }

    private EqChain buildEq(String eqJson, boolean withMakeup) {
        if (eqJson == null || eqJson.trim().isEmpty() || "{}".equals(eqJson.trim())) {
            return EqChain.identity();
        }
        try {
            JSONObject o = new JSONObject(eqJson);
            double preamp = o.optDouble("preamp_db", 0.0);
            double makeup = withMakeup ? o.optDouble("makeup_db", 0.0) : 0.0;
            JSONArray arr = o.optJSONArray("filters");
            List<Biquad> list = new ArrayList<>();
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

    private static String safe(String v, String def) {
        return v == null || v.isEmpty() ? def : v;
    }

    private static double round(double v, int digits) {
        double p = Math.pow(10, digits);
        return Math.round(v * p) / p;
    }

    private static void write(File f, String content) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(content.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
    }
}
