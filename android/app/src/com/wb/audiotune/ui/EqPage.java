package com.wb.audiotune.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.wb.audiotune.R;
import com.wb.audiotune.dsp.EqPreview;
import com.wb.audiotune.export.Exporter;
import com.wb.audiotune.model.EqFilter;
import com.wb.audiotune.model.EqPlan;
import com.wb.audiotune.model.SessionResult;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * EQ 页：概览与约束、响应预览、逐段微调。
 *
 * <p>微调只允许在硬约束内进行（AGENTS.md §10 / acceptance.md C1–C5）：
 * 增益 ∈ [−12, +3] dB、Q ∈ [0.5, 6]、频率 ∈ [30, 16000] Hz、≤10 段、preamp ∈ [−6, 0] dB。
 * 滑杆的取值范围就是约束本身，不存在"能拖出界再靠校验拦下来"的情况。
 *
 * <p>拖动时只更新本行文字，60 ms 防抖后一次性提交整组滤波器，
 * 避免每 1% 进度都触发一次全量重算与全页面重绘。
 */
public final class EqPage extends Page {

    private static final int FREQ_STEPS = 1000;
    private static final int GAIN_STEPS = 150;
    private static final int Q_STEPS = 110;
    private static final long COMMIT_DELAY_MS = 60L;

    private LinearLayout summaryContainer;
    private LinearLayout badges;
    private CurveChartView eqChart;
    private LinearLayout filtersContainer;
    private TextView exportPath;
    private Button btnAdd;
    private Button btnBypass;
    private Button btnAb;

    private final List<FilterRow> rows = new ArrayList<FilterRow>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean rebuilding;

    private final Runnable commitTask = new Runnable() {
        @Override
        public void run() {
            commitAll();
        }
    };

    public EqPage(MainUi host) {
        super(host);
    }

    @Override
    public String id() {
        return MainUi.PAGE_EQ;
    }

    /** 一行滤波器：持有自己的副本，拖动时不直接改全局状态。 */
    private static final class FilterRow {
        View root;
        TextView title;
        Button toggle;
        SeekBar freq;
        SeekBar gain;
        SeekBar q;
        TextView freqValue;
        TextView gainValue;
        TextView qValue;
        EqFilter filter;
        int index;
        /** 拖动前的取值：松手时若触碰硬约束就回退到这里。 */
        double startFreq;
        double startGain;
        double startQ;
        /** 为 true 时忽略滑杆回调（用于"按精确值回写滑杆"）。 */
        boolean suppress;
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent) {
        View v = inflater.inflate(R.layout.page_eq, parent, false);
        summaryContainer = (LinearLayout) v.findViewById(R.id.eq_summary_container);
        badges = (LinearLayout) v.findViewById(R.id.eq_badges);
        eqChart = (CurveChartView) v.findViewById(R.id.eq_chart);
        filtersContainer = (LinearLayout) v.findViewById(R.id.filters_container);
        exportPath = (TextView) v.findViewById(R.id.eq_export_path);
        btnAdd = (Button) v.findViewById(R.id.btn_add_filter);
        btnBypass = (Button) v.findViewById(R.id.btn_bypass);
        btnAb = (Button) v.findViewById(R.id.btn_ab);

        btnAdd.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.addFilter();
            }
        });
        v.findViewById(R.id.btn_reset).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.resetPlan();
                Ui.toast(host.act(), "已重置为载入时的参数");
            }
        });
        btnBypass.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.setBypass(!host.bypass());
                renderSummary();
            }
        });
        btnAb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showAb();
            }
        });
        v.findViewById(R.id.btn_copy_json).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                copyJson();
            }
        });
        v.findViewById(R.id.btn_export_eq).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                exportPlan();
            }
        });

        eqChart.setShowEq(true);
        rebuildRows();
        renderSummary();
        renderChart();
        return v;
    }

    // ------------------------------------------------------------------ 渲染

    @Override
    public void onShow() {
        renderSummary();
        renderChart();
    }

    @Override
    public void onSessionChanged() {
        rebuildRows();
        renderSummary();
        renderChart();
    }

    @Override
    public void onPlanChanged(boolean structural) {
        if (structural && !rebuilding) {
            rebuildRows();
        }
        renderSummary();
        renderChart();
    }

    @Override
    public void onStyleChanged() {
        renderSummary();
        renderChart();
    }

    private void renderSummary() {
        EqPreview.Result p = host.preview();
        summaryContainer.removeAllViews();
        LayoutInflater inf = host.inflater();
        Ui.addKv(inf, summaryContainer, host.act().getString(R.string.eq_label_preamp),
                p.preampOk ? Ui.db1(p.preampDb)
                        : Ui.db1(p.preampDb) + "（公式值 " + Ui.db1(p.preampRawDb) + "，已按 C2 夹取）");
        Ui.addKv(inf, summaryContainer, host.act().getString(R.string.eq_label_makeup),
                Ui.db1(p.makeupDb) + "（测量时强制 0）");
        Ui.addKv(inf, summaryContainer, host.act().getString(R.string.eq_label_loudness),
                Ui.db1(p.loudnessDeltaDb));
        Ui.addKv(inf, summaryContainer, host.act().getString(R.string.eq_label_peak),
                Ui.dbPlain(p.predictedPeakDb) + (p.limiter ? "（限幅器介入）" : ""));
        Ui.addKv(inf, summaryContainer, "数字峰值（D5）",
                Ui.dbPlain(p.digitalPeakDb) + " ≤ −0.5 dBFS");
        Ui.addKv(inf, summaryContainer, host.act().getString(R.string.eq_label_count),
                p.nFilters + " / " + EqPreview.MAX_FILTERS);
        Ui.addKv(inf, summaryContainer, "可用带平均增益", Ui.db1(p.avgEqDb));

        String[] bt = new String[10];
        int[] bl = new int[10];
        int n = 0;
        bt[n] = "增益 " + (p.gainOk ? "OK" : "越界");
        bl[n++] = p.gainOk ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;
        bt[n] = "Q " + (p.qOk ? "OK" : "越界");
        bl[n++] = p.qOk ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;
        bt[n] = "频率 " + (p.freqOk ? "OK" : "越界");
        bl[n++] = p.freqOk ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;
        bt[n] = "preamp " + (p.preampOk ? "OK" : "越界");
        bl[n++] = p.preampOk ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;
        bt[n] = "段数 " + (p.nOk ? "OK" : "超限");
        bl[n++] = p.nOk ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;
        bt[n] = "headroom " + (p.headroomOk ? "OK" : "不足");
        bl[n++] = p.headroomOk ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;
        if (host.bypass()) {
            bt[n] = "已旁路";
            bl[n++] = Ui.LEVEL_WARN;
        }
        if (!p.preampOk) {
            bt[n] = "preamp 触底 −6 dB（C2）";
            bl[n++] = Ui.LEVEL_BAD;
        }
        if (!p.headroomOk) {
            bt[n] = "数字峰值 > −0.5 dBFS";
            bl[n++] = Ui.LEVEL_BAD;
        }
        if (host.planDirty()) {
            bt[n] = "有未导出的微调";
            bl[n++] = Ui.LEVEL_INFO;
        }
        Ui.setBadges(badges, java.util.Arrays.copyOf(bt, n), java.util.Arrays.copyOf(bl, n));
        btnBypass.setText(host.bypass() ? "取消旁路" : host.act().getString(R.string.eq_btn_bypass));
    }

    private void renderChart() {
        EqPreview.Result p = host.preview();
        SessionResult s = host.session();
        if (s == null || !s.hasCurves()) {
            eqChart.setData(new double[0], new double[0], new double[0], new double[0], new double[0]);
            return;
        }
        eqChart.setData(p.freq, p.measured, p.target, p.predicted, p.eqDb);
        List<double[]> limited = new ArrayList<double[]>();
        for (SessionResult.LimitedBand b : s.limited) {
            limited.add(new double[]{b.fLo, b.fHi});
        }
        List<double[]> nulls = new ArrayList<double[]>();
        for (SessionResult.NullBand b : s.nulls) {
            nulls.add(new double[]{b.fLo, b.fHi});
        }
        eqChart.setRegions(s.usableLo, s.usableHi, s.micConfidenceMaxHz,
                EqPreview.LOW_REF_HZ, limited, nulls);
    }

    // ------------------------------------------------------------------ 行

    private void rebuildRows() {
        rebuilding = true;
        try {
            filtersContainer.removeAllViews();
            rows.clear();
            List<EqFilter> filters = host.plan().filters;
            for (int i = 0; i < filters.size(); i++) {
                FilterRow r = buildRow(i, filters.get(i));
                rows.add(r);
                filtersContainer.addView(r.root);
            }
            if (filters.isEmpty()) {
                TextView empty = new TextView(host.act());
                empty.setText("当前没有滤波器。可在结果页载入控制端生成的 eq_<style>.json，或点「添加滤波器」手动微调。");
                empty.setTextColor(Ui.color(host.act(), R.color.text_secondary));
                empty.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                        host.act().getResources().getDimension(R.dimen.text_caption));
                filtersContainer.addView(empty);
            }
        } finally {
            rebuilding = false;
        }
    }

    private FilterRow buildRow(int index, EqFilter src) {
        final FilterRow r = new FilterRow();
        r.index = index;
        r.filter = src.copy();
        r.root = host.inflater().inflate(R.layout.item_eq_filter, filtersContainer, false);
        r.title = (TextView) r.root.findViewById(R.id.filter_title);
        r.toggle = (Button) r.root.findViewById(R.id.btn_filter_toggle);
        r.freq = (SeekBar) r.root.findViewById(R.id.seek_freq);
        r.gain = (SeekBar) r.root.findViewById(R.id.seek_gain);
        r.q = (SeekBar) r.root.findViewById(R.id.seek_q);
        r.freqValue = (TextView) r.root.findViewById(R.id.value_freq);
        r.gainValue = (TextView) r.root.findViewById(R.id.value_gain);
        r.qValue = (TextView) r.root.findViewById(R.id.value_q);

        r.freq.setMax(FREQ_STEPS);
        r.gain.setMax(GAIN_STEPS);
        r.q.setMax(Q_STEPS);
        r.freq.setProgress(freqToProgress(r.filter.freq));
        r.gain.setProgress(gainToProgress(r.filter.gainDb));
        r.q.setProgress(qToProgress(r.filter.q));
        renderRow(r);

        r.freq.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (r.suppress) {
                    return;
                }
                r.filter.freq = progressToFreq(progress);
                renderRow(r);
                scheduleCommit();
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                rememberStart(r);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                validateAfterDrag(r);
            }
        });
        r.gain.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (r.suppress) {
                    return;
                }
                r.filter.gainDb = progressToGain(progress);
                renderRow(r);
                scheduleCommit();
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                rememberStart(r);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                validateAfterDrag(r);
            }
        });
        r.q.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (r.suppress) {
                    return;
                }
                r.filter.q = progressToQ(progress);
                renderRow(r);
                scheduleCommit();
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                rememberStart(r);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                validateAfterDrag(r);
            }
        });
        r.toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                r.filter.enabled = !r.filter.enabled;
                renderRow(r);
                commitAll();
            }
        });
        r.root.findViewById(R.id.btn_filter_remove).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.removeFilter(r.index);
            }
        });
        return r;
    }

    private void renderRow(FilterRow r) {
        r.title.setText(String.format(Locale.US, "#%d %s · %s · %s · Q %.2f",
                r.index + 1,
                Ui.kindLabel(host.act(), r.filter.kind),
                Ui.hz(r.filter.freq),
                Ui.db(r.filter.gainDb),
                r.filter.q));
        r.freqValue.setText(Ui.hz(r.filter.freq));
        r.gainValue.setText(Ui.db(r.filter.gainDb));
        r.qValue.setText(String.format(Locale.US, "%.2f", r.filter.q));
        r.toggle.setText(r.filter.enabled ? "停用" : "启用");
        r.root.setAlpha(r.filter.enabled ? 1f : 0.45f);
    }

    private void scheduleCommit() {
        handler.removeCallbacks(commitTask);
        handler.postDelayed(commitTask, COMMIT_DELAY_MS);
    }

    private void rememberStart(FilterRow r) {
        r.startFreq = r.filter.freq;
        r.startGain = r.filter.gainDb;
        r.startQ = r.filter.q;
    }

    /**
     * 松手后做一次硬约束复核：多段提升叠加会把 preamp 推到 C2 下限（−6 dB）之外，
     * 这时不能把越界方案留在界面上——回退本次拖动并说明原因。
     *
     * <p>回退写回的是<b>精确值</b>而不是"滑杆刻度反算值"，避免多次往返把参数量化漂移。
     */
    private void validateAfterDrag(FilterRow r) {
        List<EqFilter> cand = new ArrayList<EqFilter>();
        for (FilterRow x : rows) {
            cand.add(x.filter.copy());
        }
        EqPlan probe = new EqPlan();
        probe.filters.addAll(cand);
        EqPreview.Result p = EqPreview.compute(host.session(), probe, host.style(), false);
        if (p.preampOk) {
            return;
        }
        r.filter.freq = r.startFreq;
        r.filter.gainDb = r.startGain;
        r.filter.q = r.startQ;
        r.suppress = true;
        r.freq.setProgress(freqToProgress(r.filter.freq));
        r.gain.setProgress(gainToProgress(r.filter.gainDb));
        r.q.setProgress(qToProgress(r.filter.q));
        r.suppress = false;
        renderRow(r);
        commitAll();
        Ui.toast(host.act(), "已回退：preamp 会跌破 −6 dB 下限（硬约束 C2），请减少提升量");
    }

    private void commitAll() {
        handler.removeCallbacks(commitTask);
        List<EqFilter> list = new ArrayList<EqFilter>();
        for (FilterRow r : rows) {
            list.add(r.filter.copy());
        }
        host.updateFilters(list);
    }

    // ------------------------------------------------------------------ 映射

    private static double progressToFreq(int p) {
        double t = p / (double) FREQ_STEPS;
        return EqPreview.FREQ_MIN_HZ
                * Math.pow(EqPreview.FREQ_MAX_HZ / EqPreview.FREQ_MIN_HZ, t);
    }

    private static int freqToProgress(double f) {
        double clamped = Math.max(EqPreview.FREQ_MIN_HZ, Math.min(EqPreview.FREQ_MAX_HZ, f));
        double t = Math.log(clamped / EqPreview.FREQ_MIN_HZ)
                / Math.log(EqPreview.FREQ_MAX_HZ / EqPreview.FREQ_MIN_HZ);
        return (int) Math.round(t * FREQ_STEPS);
    }

    private static double progressToGain(int p) {
        return EqPreview.GAIN_MIN_DB
                + (EqPreview.GAIN_MAX_DB - EqPreview.GAIN_MIN_DB) * p / (double) GAIN_STEPS;
    }

    private static int gainToProgress(double g) {
        double clamped = Math.max(EqPreview.GAIN_MIN_DB, Math.min(EqPreview.GAIN_MAX_DB, g));
        return (int) Math.round((clamped - EqPreview.GAIN_MIN_DB)
                / (EqPreview.GAIN_MAX_DB - EqPreview.GAIN_MIN_DB) * GAIN_STEPS);
    }

    private static double progressToQ(int p) {
        return EqPreview.Q_MIN + (EqPreview.Q_MAX - EqPreview.Q_MIN) * p / (double) Q_STEPS;
    }

    private static int qToProgress(double q) {
        double clamped = Math.max(EqPreview.Q_MIN, Math.min(EqPreview.Q_MAX, q));
        return (int) Math.round((clamped - EqPreview.Q_MIN)
                / (EqPreview.Q_MAX - EqPreview.Q_MIN) * Q_STEPS);
    }

    // ------------------------------------------------------------------ 动作

    private void showAb() {
        EqPreview.Result p = host.preview();
        String msg = String.format(Locale.US,
                "基线 RMS %.2f dB（score %d） → 当前 RMS %.2f dB（score %d）%n听感 A/B 请到「测量」页用「播放（带 EQ）/（旁路）」",
                p.rmsBeforeDb, p.scoreBefore, p.rmsAfterDb, p.scoreAfter);
        Ui.toast(host.act(), msg);
    }

    private void copyJson() {
        ClipboardManager cm = (ClipboardManager) host.act()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("tonelens-eq", host.planJson()));
        Ui.toast(host.act(), "已复制压缩 JSON（可直接用于 --es eq，需加单引号）");
    }

    private void exportPlan() {
        SessionResult s = host.session();
        String tag = s == null ? "manual" : s.tag;
        try {
            File f = Exporter.planJson(host.store(), tag, host.plan());
            exportPath.setText("已导出：" + f.getAbsolutePath());
            Ui.toast(host.act(), "已导出 " + f.getName());
        } catch (Exception e) {
            Ui.toast(host.act(), "导出失败：" + e);
        }
    }
}
