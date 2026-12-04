package com.wb.audiotune.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import com.wb.audiotune.R;
import com.wb.audiotune.SessionRunner;
import com.wb.audiotune.audio.MicProbe;
import com.wb.audiotune.data.SessionStore;
import com.wb.audiotune.model.SessionMeta;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 测量页：权限 → 路由 → 环境噪声 → 参数 → 一次 take → 门控结论。
 *
 * <p>对应报告 §5.11 的用户步骤 2–6 与 §5.6 的采集流程。这里不实现任何信号处理：
 * 播放/采集全部交给 {@code AudioEngine}，编排交给 {@code SessionRunner}，
 * 与 adb 探针共用同一份实现（AGENTS.md §4：MainActivity 不做信号处理）。
 *
 * <p>阶段文案按时间推算（预滚 0.3 s → 扫频 → 尾部静音 → 写盘），
 * 因为 {@code AudioEngine.measure()} 是阻塞调用，没有进度回调；标签只是"现在大概在哪一步"，
 * 不参与任何判定。
 */
public final class MeasurePage extends Page {

    private static final String PREF = "tonelens";
    private static final String K_LAST_NOISE = "last_noise_dbfs";
    /** 修复文档 FIX-06：跨 take 噪声底差 > 3 dB 就提示重测。 */
    private static final double NOISE_DRIFT_LIMIT_DB = 3.0;
    /** 验收 E2：录音长度 ≥ 播放长度 + 0.4 s。 */
    private static final double TAIL_MIN_S = 0.4;
    /** AGENTS.md §5.4：音量固定 9/16。 */
    private static final int RECOMMENDED_VOLUME = 9;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<SessionStore.Tone> tones = new ArrayList<SessionStore.Tone>();

    private TextView banner;
    private LinearLayout envContainer;
    private Button btnRequestPerm;
    private LevelMeterView noiseMeter;
    private TextView noiseResult;
    private Button btnNoise;
    private Spinner spinnerSignal;
    private EditText inputTag;
    private TextView volumeValue;
    private SeekBar seekVolume;
    private CheckBox checkWithEq;
    private Button btnStart;
    private Button btnPlayEq;
    private Button btnPlayBypass;
    private TextView progressStage;
    private ProgressBar progressBar;
    private TextView progressElapsed;
    private LinearLayout metaContainer;
    private LinearLayout metaBadges;
    private Button btnViewResult;

    private String selectedSignal = "sweep_full";
    private double signalDurationS = 10.0;
    private boolean busy;
    private boolean pendingStart;
    private long startedAt;
    private String lastTag = "";

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!busy) {
                return;
            }
            double el = (System.currentTimeMillis() - startedAt) / 1000.0;
            String stage;
            double pct;
            if (el < 0.3) {
                stage = host.act().getString(R.string.measure_stage_preroll);
                pct = 0.0;
            } else if (el < 0.3 + signalDurationS) {
                stage = host.act().getString(R.string.measure_stage_play);
                pct = (el - 0.3) / Math.max(signalDurationS, 0.1);
            } else if (el < 0.3 + signalDurationS + 1.0) {
                stage = host.act().getString(R.string.measure_stage_tail);
                pct = 1.0;
            } else {
                stage = host.act().getString(R.string.measure_stage_write);
                pct = 1.0;
            }
            progressStage.setText(stage);
            progressBar.setIndeterminate(false);
            progressBar.setProgress((int) (pct * 100));
            progressElapsed.setText(String.format(Locale.US, "已用时 %.1f s", el));
            handler.postDelayed(this, 200L);
        }
    };

    public MeasurePage(MainUi host) {
        super(host);
    }

    @Override
    public String id() {
        return MainUi.PAGE_MEASURE;
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent) {
        View v = inflater.inflate(R.layout.page_measure, parent, false);
        banner = (TextView) v.findViewById(R.id.measure_banner);
        envContainer = (LinearLayout) v.findViewById(R.id.env_container);
        btnRequestPerm = (Button) v.findViewById(R.id.btn_request_perm);
        noiseMeter = (LevelMeterView) v.findViewById(R.id.noise_meter);
        noiseResult = (TextView) v.findViewById(R.id.noise_result);
        btnNoise = (Button) v.findViewById(R.id.btn_noise);
        spinnerSignal = (Spinner) v.findViewById(R.id.spinner_signal);
        inputTag = (EditText) v.findViewById(R.id.input_tag);
        volumeValue = (TextView) v.findViewById(R.id.volume_value);
        seekVolume = (SeekBar) v.findViewById(R.id.seek_volume);
        checkWithEq = (CheckBox) v.findViewById(R.id.check_with_eq);
        btnStart = (Button) v.findViewById(R.id.btn_start);
        btnPlayEq = (Button) v.findViewById(R.id.btn_play_eq);
        btnPlayBypass = (Button) v.findViewById(R.id.btn_play_bypass);
        progressStage = (TextView) v.findViewById(R.id.progress_stage);
        progressBar = (ProgressBar) v.findViewById(R.id.progress_bar);
        progressElapsed = (TextView) v.findViewById(R.id.progress_elapsed);
        metaContainer = (LinearLayout) v.findViewById(R.id.meta_container);
        metaBadges = (LinearLayout) v.findViewById(R.id.meta_badges);
        btnViewResult = (Button) v.findViewById(R.id.btn_view_result);

        setupSignalSpinner();
        setupVolume();
        inputTag.setText(defaultTag());

        btnRequestPerm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.requestMicPermission();
            }
        });
        btnNoise.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                runNoise();
            }
        });
        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startMeasure();
            }
        });
        btnPlayEq.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                play(true);
            }
        });
        btnPlayBypass.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                play(false);
            }
        });
        btnViewResult.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (lastTag.isEmpty()) {
                    return;
                }
                host.loadSession(lastTag);
                host.show(MainUi.PAGE_RESULT);
            }
        });
        renderEnv();
        return v;
    }

    private String defaultTag() {
        return "take_" + new SimpleDateFormat("HHmmss", Locale.US).format(new Date());
    }

    private void setupSignalSpinner() {
        tones.clear();
        tones.addAll(host.store().tones());
        List<String> labels = new ArrayList<String>();
        for (SessionStore.Tone t : tones) {
            labels.add(String.format(Locale.US, "%s · %.2f s · %+.0f dBFS",
                    t.name, t.durationS, t.peakDbfs));
        }
        if (labels.isEmpty()) {
            labels.add("sweep_full");
        }
        ArrayAdapter<String> ad = new ArrayAdapter<String>(host.act(),
                android.R.layout.simple_spinner_item, labels);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerSignal.setAdapter(ad);
        int sel = 0;
        for (int i = 0; i < tones.size(); i++) {
            if ("sweep_full".equals(tones.get(i).name)) {
                sel = i;
                break;
            }
        }
        spinnerSignal.setSelection(sel);
        spinnerSignal.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < tones.size()) {
                    selectedSignal = tones.get(position).name;
                    signalDurationS = tones.get(position).durationS;
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                // 保持上一次选择
            }
        });
        if (!tones.isEmpty()) {
            selectedSignal = tones.get(sel).name;
            signalDurationS = tones.get(sel).durationS;
        }
    }

    private void setupVolume() {
        AudioManager am = (AudioManager) host.act().getSystemService(Context.AUDIO_SERVICE);
        int max = am == null ? 15 : am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = am == null ? RECOMMENDED_VOLUME : am.getStreamVolume(AudioManager.STREAM_MUSIC);
        seekVolume.setMax(Math.max(max, 1));
        seekVolume.setProgress(Math.min(cur, max));
        updateVolumeLabel();
        seekVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                updateVolumeLabel();
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
    }

    private void updateVolumeLabel() {
        volumeValue.setText(seekVolume.getProgress() + " / " + (seekVolume.getMax()));
    }

    // ------------------------------------------------------------------ 环境

    @Override
    public void onShow() {
        renderEnv();
    }

    @Override
    public void onRefresh() {
        renderEnv();
        if (pendingStart && host.hasMicPermission()) {
            pendingStart = false;
            startMeasure();
        }
    }

    private void renderEnv() {
        envContainer.removeAllViews();
        boolean granted = host.hasMicPermission();
        LayoutInflater inf = host.inflater();
        Ui.addKv(inf, envContainer, host.act().getString(R.string.measure_label_permission),
                host.act().getString(granted ? R.string.measure_perm_granted
                        : R.string.measure_perm_denied));

        List<MicProbe.Route> outs = MicProbe.outputs(host.act());
        List<MicProbe.Route> ins = MicProbe.inputs(host.act());
        boolean bluetooth = false;
        for (MicProbe.Route r : outs) {
            if (r.relevant && r.bluetooth) {
                bluetooth = true;
            }
        }
        Ui.addKv(inf, envContainer, host.act().getString(R.string.measure_label_route),
                summarize(outs));
        Ui.addKv(inf, envContainer, host.act().getString(R.string.measure_label_input),
                summarize(ins));
        Ui.addKv(inf, envContainer, "固定采集格式", "48000 Hz · 单声道 · FLOAT");
        Ui.addKv(inf, envContainer, "建议音量", RECOMMENDED_VOLUME + " / 16");

        btnRequestPerm.setVisibility(granted ? View.GONE : View.VISIBLE);
        if (bluetooth) {
            banner.setText(host.act().getString(R.string.measure_hint_bluetooth));
            banner.setBackgroundResource(R.drawable.bg_banner_warn);
        } else {
            banner.setText(host.act().getString(R.string.measure_hint_linear));
            banner.setBackgroundResource(R.drawable.bg_banner_info);
        }
    }

    /**
     * 路由摘要：只列与测量相关的类型，去重后最多 3 个。
     *
     * <p>系统会把 remote submix、虚拟声卡等一并枚举出来，全量展示既噪音又误导；
     * 白名单过滤放在 {@code MicProbe.relevant()}，这里只负责压缩成一行文字。
     */
    private String summarize(List<MicProbe.Route> routes) {
        List<String> names = new ArrayList<String>();
        for (MicProbe.Route r : routes) {
            if (r.relevant && !names.contains(r.typeName)) {
                names.add(r.typeName);
            }
        }
        if (names.isEmpty()) {
            return host.act().getString(R.string.common_unknown);
        }
        StringBuilder sb = new StringBuilder();
        int cap = 3;
        for (int i = 0; i < names.size() && i < cap; i++) {
            if (i > 0) {
                sb.append(" / ");
            }
            sb.append(names.get(i));
        }
        if (names.size() > cap) {
            sb.append(" 等 ").append(names.size()).append(" 个");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 噪声

    private void runNoise() {
        if (busy) {
            return;
        }
        if (!host.hasMicPermission()) {
            host.requestMicPermission();
            return;
        }
        busy = true;
        noiseResult.setText(host.act().getString(R.string.measure_stage_noise));
        final Context ctx = host.act().getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final MicProbe.Ambient a = MicProbe.ambient(ctx, 3000);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        showAmbient(a);
                    }
                });
            }
        }, "ambient").start();
    }

    private void showAmbient(MicProbe.Ambient a) {
        busy = false;
        if (!a.ok) {
            noiseMeter.reset();
            noiseResult.setText(a.error);
            return;
        }
        noiseMeter.setLevel(a.rmsDbfs, a.peakDbfs, a.clipped);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "噪声底 %.1f dBFS · 峰值 %.1f dBFS · 源 %s · %s",
                a.rmsDbfs, a.peakDbfs, a.source, a.clipped ? "有削波" : "无削波"));
        if (a.rmsDbfs > -55.0) {
            sb.append("\n噪声偏大：建议关闭空调 / 关窗后重测");
        } else if (a.rmsDbfs <= -60.0) {
            sb.append("\n环境安静：满足闭环复测的噪声条件");
        }

        SharedPreferences sp = host.act().getSharedPreferences(PREF, Context.MODE_PRIVATE);
        float prev = sp.getFloat(K_LAST_NOISE, Float.NaN);
        if (!Float.isNaN(prev) && Math.abs(prev - a.rmsDbfs) > NOISE_DRIFT_LIMIT_DB) {
            sb.append(String.format(Locale.US,
                    "\n与上次相差 %.1f dB：环境已变化，建议重测（FIX-06）",
                    a.rmsDbfs - prev));
        }
        sp.edit().putFloat(K_LAST_NOISE, (float) a.rmsDbfs).apply();
        noiseResult.setText(sb.toString());
    }

    // ------------------------------------------------------------------ 测量

    private void startMeasure() {
        if (busy) {
            return;
        }
        if (!host.hasMicPermission()) {
            pendingStart = true;
            host.requestMicPermission();
            return;
        }
        String tag = inputTag.getText().toString().trim();
        if (tag.isEmpty()) {
            Ui.toast(host.act(), "take 标签不能为空");
            return;
        }
        tag = tag.replaceAll("[^A-Za-z0-9_\\-]", "_");
        final String ftag = tag;
        final String signal = selectedSignal;
        final int vol = seekVolume.getProgress();
        if (checkWithEq.isChecked()) {
            // 测量链路必须线性：既不能限幅，也不能让 preamp 越界。
            // 数字峰值超过 −0.5 dBFS 时采集会削波，测出来的曲线不可用，因此直接拒绝下发。
            com.wb.audiotune.dsp.EqPreview.Result p = host.preview();
            if (!p.headroomOk || !p.preampOk) {
                Ui.toast(host.act(), "当前 EQ 的数字峰值超过 −0.5 dBFS 或 preamp 越界："
                        + "测量链路必须线性，请先减少提升量");
                return;
            }
        }
        final String eqJson = checkWithEq.isChecked() ? host.planJson() : null;

        busy = true;
        lastTag = ftag;
        setControlsEnabled(false);
        // 测量期间锁定竖屏：旋转会触发 Activity 重建，正在写盘的采集线程会被打断
        host.act().setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        progressBar.setIndeterminate(true);
        progressStage.setText(host.act().getString(R.string.measure_stage_preroll));
        startedAt = System.currentTimeMillis();
        handler.post(ticker);

        final Context ctx = host.act().getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                SessionRunner.Result r = null;
                String err = null;
                try {
                    r = SessionRunner.run(ctx, SessionRunner.MODE_MEASURE, signal, ftag,
                            eqJson, vol, 1);
                } catch (Throwable t) {
                    err = String.valueOf(t);
                }
                final SessionRunner.Result fr = r;
                final String ferr = err;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        finishMeasure(fr, ferr, eqJson != null);
                    }
                });
            }
        }, "measure").start();
    }

    private void finishMeasure(SessionRunner.Result r, String err, boolean withEq) {
        busy = false;
        handler.removeCallbacks(ticker);
        host.act().setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        setControlsEnabled(true);
        progressBar.setIndeterminate(false);

        if (r == null || err != null) {
            progressStage.setText(host.act().getString(R.string.measure_stage_failed));
            progressElapsed.setText(err == null ? "" : err);
            Ui.toast(host.act(), "测量失败");
            return;
        }
        progressBar.setProgress(100);
        progressStage.setText(host.act().getString(R.string.measure_stage_done));
        progressElapsed.setText(String.format(Locale.US, "端到端 %.1f s", r.stats.elapsedMs / 1000.0));

        SessionMeta m = r.meta == null ? null : SessionMeta.fromJson(r.meta, lastTag);
        renderMeta(m, withEq);
    }

    private void renderMeta(SessionMeta m, boolean withEq) {
        metaContainer.removeAllViews();
        metaBadges.removeAllViews();
        if (m == null) {
            return;
        }
        LayoutInflater inf = host.inflater();
        Ui.addKv(inf, metaContainer, "信号", m.signal + "（" + Ui.seconds(signalDurationS) + "）");
        Ui.addKv(inf, metaContainer, "采集源", m.source);
        Ui.addKv(inf, metaContainer, "采样率", m.sampleRate + " Hz");
        Ui.addKv(inf, metaContainer, "帧数 / 时长",
                m.frames + " / " + Ui.seconds(m.durationS));
        Ui.addKv(inf, metaContainer, "峰值", String.format(Locale.US, "%.2f dBFS", m.peakDbfs));
        Ui.addKv(inf, metaContainer, "RMS", String.format(Locale.US, "%.2f dBFS", m.rmsDbfs));
        Ui.addKv(inf, metaContainer, "削波", host.act().getString(
                m.clipped ? R.string.common_yes : R.string.common_no));
        Ui.addKv(inf, metaContainer, "音量档", m.volume + " / " + m.volumeMax);
        Ui.addKv(inf, metaContainer, "耗时", m.elapsedMs + " ms");
        Ui.addKv(inf, metaContainer, "机型", m.model + " / API " + m.sdk);
        Ui.addKv(inf, metaContainer, "EQ 下发",
                withEq ? "已下发（" + host.preview().nFilters + " 段，makeup 强制 0）" : "未下发（基线）");

        String[] bt = new String[5];
        int[] bl = new int[5];
        int n = 0;
        if (m.clipped) {
            bt[n] = "有削波：降低音量后重测";
            bl[n++] = Ui.LEVEL_BAD;
        } else {
            bt[n] = "无削波";
            bl[n++] = Ui.LEVEL_GOOD;
        }
        if (m.volumeMax > 0 && m.volume != RECOMMENDED_VOLUME) {
            bt[n] = "建议固定 " + RECOMMENDED_VOLUME + "/" + m.volumeMax;
            bl[n++] = Ui.LEVEL_WARN;
        }
        if (!"UNPROCESSED".equals(m.source)) {
            bt[n] = "未取得 UNPROCESSED，可能含 AGC";
            bl[n++] = Ui.LEVEL_WARN;
        }
        if (m.durationS >= signalDurationS + TAIL_MIN_S) {
            bt[n] = "录音长度达标（E2）";
            bl[n++] = Ui.LEVEL_GOOD;
        } else {
            bt[n] = "录音偏短，尾部静音不足";
            bl[n++] = Ui.LEVEL_WARN;
        }
        Ui.setBadges(metaBadges, java.util.Arrays.copyOf(bt, n), java.util.Arrays.copyOf(bl, n));

        btnViewResult.setVisibility(host.store().hasResult(lastTag) ? View.VISIBLE : View.GONE);
    }

    private void play(boolean withEq) {
        if (busy) {
            return;
        }
        if (!host.hasMicPermission()) {
            host.requestMicPermission();
            return;
        }
        final String eqJson = withEq ? host.planJson() : null;
        final String signal = selectedSignal;
        final int vol = seekVolume.getProgress();
        final String tag = "play_" + new SimpleDateFormat("HHmmss", Locale.US).format(new Date());
        busy = true;
        setControlsEnabled(false);
        progressStage.setText(withEq ? "播放（带 EQ）" : "播放（旁路）");
        progressBar.setIndeterminate(true);
        final Context ctx = host.act().getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    SessionRunner.run(ctx, SessionRunner.MODE_PLAY, signal, tag, eqJson, vol, 1);
                } catch (Throwable t) {
                    err = String.valueOf(t);
                }
                final String ferr = err;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        setControlsEnabled(true);
                        progressBar.setIndeterminate(false);
                        progressStage.setText(host.act().getString(R.string.measure_stage_done));
                        progressElapsed.setText(ferr == null ? "播放完成" : ferr);
                        Ui.toast(host.act(), ferr == null ? "播放完成" : "播放失败");
                    }
                });
            }
        }, "play").start();
    }

    private void setControlsEnabled(boolean enabled) {
        btnStart.setEnabled(enabled);
        btnNoise.setEnabled(enabled);
        btnPlayEq.setEnabled(enabled);
        btnPlayBypass.setEnabled(enabled);
        spinnerSignal.setEnabled(enabled);
        inputTag.setEnabled(enabled);
        seekVolume.setEnabled(enabled);
        checkWithEq.setEnabled(enabled);
    }
}
