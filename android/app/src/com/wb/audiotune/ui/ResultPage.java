package com.wb.audiotune.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.wb.audiotune.R;
import com.wb.audiotune.data.PresetRepo;
import com.wb.audiotune.dsp.EqPreview;
import com.wb.audiotune.export.Exporter;
import com.wb.audiotune.model.Preset;
import com.wb.audiotune.model.SessionResult;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 结果页：曲线 + 指标 + 风格预设 + 导出（报告 §5.10）。
 *
 * <p>三条曲线与所有数字都来自 {@link MainUi#preview()}，也就是"当前 EQ + 当前风格"
 * 重算出来的结果；风格切换只改目标曲线（§5.8），不需要重测。
 *
 * <p>不可校正区与参考带必须画在图上：EQ 的能力边界是削峰，凹陷 / SBIR / 混响 / 群延时
 * 都修不了，界面上不能让人误以为"点一下就平了"。
 */
public final class ResultPage extends Page {

    private CurveChartView chart;
    private LinearLayout legendContainer;
    private LinearLayout chartControls;
    private TextView chartReadout;
    private ScoreGaugeView gauge;
    private LinearLayout metricsContainer;
    private LinearLayout presetsContainer;
    private TextView presetDetail;
    private TextView presetSource;
    private TextView exportPath;
    private TextView bannerMic;
    private View emptyCard;

    private final List<Button> smoothChips = new ArrayList<Button>();
    private final double[] smoothFracs = {0.0, 6.0, 12.0};
    private final String[] smoothLabels = {"原始 1/3 oct", "1/6 oct", "1/12 oct"};
    private Button chipTarget;
    private Button chipPredicted;
    private Button chipEq;
    private Button chipRegions;

    private final List<View> presetViews = new ArrayList<View>();
    private final List<String> presetIds = new ArrayList<String>();

    public ResultPage(MainUi host) {
        super(host);
    }

    @Override
    public String id() {
        return MainUi.PAGE_RESULT;
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent) {
        View v = inflater.inflate(R.layout.page_result, parent, false);
        chart = (CurveChartView) v.findViewById(R.id.chart);
        legendContainer = (LinearLayout) v.findViewById(R.id.legend_container);
        chartControls = (LinearLayout) v.findViewById(R.id.chart_controls);
        chartReadout = (TextView) v.findViewById(R.id.chart_readout);
        gauge = (ScoreGaugeView) v.findViewById(R.id.gauge);
        metricsContainer = (LinearLayout) v.findViewById(R.id.metrics_container);
        presetsContainer = (LinearLayout) v.findViewById(R.id.presets_container);
        presetDetail = (TextView) v.findViewById(R.id.preset_detail);
        presetSource = (TextView) v.findViewById(R.id.preset_source);
        exportPath = (TextView) v.findViewById(R.id.export_path);
        bannerMic = (TextView) v.findViewById(R.id.result_banner_mic);
        emptyCard = v.findViewById(R.id.result_empty);

        chart.setOnCursorListener(new CurveChartView.OnCursorListener() {
            @Override
            public void onCursor(String readout) {
                chartReadout.setText(readout);
            }
        });

        buildLegend();
        buildControls();
        buildPresets();

        v.findViewById(R.id.btn_export_json).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                exportJson();
            }
        });
        v.findViewById(R.id.btn_export_csv).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                exportCsv();
            }
        });
        v.findViewById(R.id.btn_export_rew).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                exportRew();
            }
        });
        v.findViewById(R.id.btn_export_png).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                exportPng();
            }
        });
        return v;
    }

    private void buildLegend() {
        legendContainer.removeAllViews();
        addLegend(R.color.curve_measured, R.string.result_legend_measured);
        addLegend(R.color.curve_target, R.string.result_legend_target);
        addLegend(R.color.curve_predicted, R.string.result_legend_predicted);
        addLegend(R.color.curve_eq, R.string.result_legend_eq);
    }

    private void addLegend(int colorRes, int labelRes) {
        View v = host.inflater().inflate(R.layout.item_legend, legendContainer, false);
        v.findViewById(R.id.legend_dot).setBackgroundColor(Ui.color(host.act(), colorRes));
        ((TextView) v.findViewById(R.id.legend_label)).setText(labelRes);
        legendContainer.addView(v);
    }

    private void buildControls() {
        chartControls.removeAllViews();
        smoothChips.clear();
        for (int i = 0; i < smoothFracs.length; i++) {
            final int idx = i;
            Button b = chip(smoothLabels[i], i == 0, new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    chart.setSmoothFrac(smoothFracs[idx]);
                    for (int k = 0; k < smoothChips.size(); k++) {
                        styleChip(smoothChips.get(k), k == idx);
                    }
                }
            });
            smoothChips.add(b);
        }
        chipTarget = chip(host.act().getString(R.string.result_toggle_target), true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        chart.setShowTarget(!chartShowsTarget);
                        chartShowsTarget = !chartShowsTarget;
                        styleChip(chipTarget, chartShowsTarget);
                    }
                });
        chipPredicted = chip(host.act().getString(R.string.result_toggle_predicted), true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        chartShowsPredicted = !chartShowsPredicted;
                        chart.setShowPredicted(chartShowsPredicted);
                        styleChip(chipPredicted, chartShowsPredicted);
                    }
                });
        chipEq = chip(host.act().getString(R.string.result_toggle_eq), false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        chartShowsEq = !chartShowsEq;
                        chart.setShowEq(chartShowsEq);
                        styleChip(chipEq, chartShowsEq);
                    }
                });
        chipRegions = chip(host.act().getString(R.string.result_toggle_regions), true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        chartShowsRegions = !chartShowsRegions;
                        chart.setShowRegions(chartShowsRegions);
                        styleChip(chipRegions, chartShowsRegions);
                    }
                });
    }

    private boolean chartShowsTarget = true;
    private boolean chartShowsPredicted = true;
    private boolean chartShowsEq = false;
    private boolean chartShowsRegions = true;

    private Button chip(String text, boolean selected, View.OnClickListener l) {
        Button b = (Button) host.inflater().inflate(R.layout.item_chip, chartControls, false);
        b.setText(text);
        styleChip(b, selected);
        b.setOnClickListener(l);
        chartControls.addView(b);
        return b;
    }

    private void styleChip(Button b, boolean selected) {
        b.setBackgroundResource(selected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
        b.setTextColor(Ui.color(host.act(),
                selected ? R.color.text_primary : R.color.text_secondary));
    }

    private void buildPresets() {
        presetsContainer.removeAllViews();
        presetViews.clear();
        presetIds.clear();
        for (final Preset p : PresetRepo.all()) {
            View v = host.inflater().inflate(R.layout.item_preset, presetsContainer, false);
            ((TextView) v.findViewById(R.id.preset_name)).setText(p.name);
            ((TextView) v.findViewById(R.id.preset_scene)).setText("适用：" + p.scene);
            ((TextView) v.findViewById(R.id.preset_risk)).setText("风险：" + p.risk);
            v.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    host.setStyle(p.id);
                }
            });
            presetsContainer.addView(v);
            presetViews.add(v);
            presetIds.add(p.id);
        }
    }

    // ------------------------------------------------------------------ 刷新

    @Override
    public void onShow() {
        render();
    }

    @Override
    public void onSessionChanged() {
        render();
    }

    @Override
    public void onPlanChanged(boolean structural) {
        render();
    }

    @Override
    public void onStyleChanged() {
        render();
    }

    private void render() {
        SessionResult s = host.session();
        boolean has = s != null && s.hasCurves();
        renderVisibility(has);
        if (!has) {
            chartReadout.setText("");
            return;
        }

        EqPreview.Result p = host.preview();
        chart.setData(p.freq, p.measured, p.target, p.predicted, p.eqDb);

        List<double[]> limited = new ArrayList<double[]>();
        for (SessionResult.LimitedBand b : s.limited) {
            limited.add(new double[]{b.fLo, b.fHi});
        }
        List<double[]> nulls = new ArrayList<double[]>();
        for (SessionResult.NullBand b : s.nulls) {
            nulls.add(new double[]{b.fLo, b.fHi});
        }
        chart.setRegions(s.usableLo, s.usableHi, s.micConfidenceMaxHz,
                EqPreview.LOW_REF_HZ, limited, nulls);

        bannerMic.setText(host.act().getString(R.string.result_note_mic,
                Ui.hz(s.micConfidenceMaxHz)) + "；"
                + host.act().getString(R.string.result_note_low, Ui.hz(EqPreview.LOW_REF_HZ)));

        gauge.setScores(p.scoreBefore, p.scoreAfter);
        metricsContainer.removeAllViews();
        LayoutInflater inf = host.inflater();
        Ui.addKv(inf, metricsContainer, "RMS 偏差",
                Ui.dbPlain(p.rmsBeforeDb) + " → " + Ui.dbPlain(p.rmsAfterDb));
        Ui.addKv(inf, metricsContainer, "最大单点偏差", Ui.dbPlain(p.maxAfterDb));
        double improve = p.rmsBeforeDb > 0
                ? (p.rmsBeforeDb - p.rmsAfterDb) / p.rmsBeforeDb * 100.0 : 0.0;
        Ui.addKv(inf, metricsContainer, "相对改善", Ui.pct(improve));
        Ui.addKv(inf, metricsContainer, "可用频段", Ui.hzRange(s.usableLo, s.usableHi));
        Ui.addKv(inf, metricsContainer, "评分", p.scoreBefore + " → " + p.scoreAfter);
        Ui.addKv(inf, metricsContainer, "置信度",
                Ui.confidenceLabel(s.confidence)
                        + String.format(Locale.US, "（SNR %.1f dB）", s.snrDb));

        for (int i = 0; i < presetViews.size(); i++) {
            boolean on = presetIds.get(i).equals(host.style());
            presetViews.get(i).setBackgroundResource(
                    on ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
        }
        Preset cur = PresetRepo.byId(host.style());
        presetDetail.setText(cur.name + "\n" + cur.desc
                + "\n适用：" + cur.scene + "\n风险：" + cur.risk);
        presetSource.setText(host.planSource());
    }

    /**
     * 空状态：有结果时显示全部卡片，没有结果时只留两条提示横幅与空状态卡。
     *
     * <p>不依赖"卡片有 id"这种布局细节：先定位页面根容器（ScrollView 的直接子节点），
     * 再递归隐藏所有不含"必须保留"的子树，因此手机单栏与平板两栏用同一套逻辑。
     */
    private void renderVisibility(boolean has) {
        applyVisibility(pageRoot(), has);
        emptyCard.setVisibility(has ? View.GONE : View.VISIBLE);
        bannerMic.setVisibility(has ? View.VISIBLE : View.GONE);
    }

    private View pageRoot() {
        View v = chart;
        while (v.getParent() != null && !(v.getParent() instanceof android.widget.ScrollView)) {
            v = (View) v.getParent();
        }
        return v;
    }

    private void applyVisibility(View v, boolean visible) {
        if (!(v instanceof ViewGroup)) {
            return;
        }
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (isKept(c.getId())) {
                continue;
            }
            if (c instanceof ViewGroup && containsKept(c)) {
                applyVisibility(c, visible);
            } else {
                c.setVisibility(visible ? View.VISIBLE : View.GONE);
            }
        }
    }

    private boolean isKept(int id) {
        return id == R.id.result_empty
                || id == R.id.result_banner_mic
                || id == R.id.result_banner_boundary;
    }

    private boolean containsKept(View v) {
        if (isKept(v.getId())) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsKept(g.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 导出

    private void exportJson() {
        SessionResult s = host.session();
        if (s == null) {
            return;
        }
        try {
            File f = Exporter.sessionJson(host.store(), s, host.plan(), host.preview(),
                    host.style(), PresetRepo.byId(host.style()).name);
            showExport(f);
        } catch (Exception e) {
            Ui.toast(host.act(), "导出失败：" + e);
        }
    }

    private void exportCsv() {
        SessionResult s = host.session();
        if (s == null) {
            return;
        }
        try {
            showExport(Exporter.curvesCsv(host.store(), s.tag, host.preview()));
        } catch (Exception e) {
            Ui.toast(host.act(), "导出失败：" + e);
        }
    }

    private void exportRew() {
        SessionResult s = host.session();
        if (s == null) {
            return;
        }
        try {
            showExport(Exporter.rewTxt(host.store(), s.tag, host.plan()));
        } catch (Exception e) {
            Ui.toast(host.act(), "导出失败：" + e);
        }
    }

    private void exportPng() {
        SessionResult s = host.session();
        if (s == null) {
            return;
        }
        EqPreview.Result p = host.preview();
        List<String> footer = new ArrayList<String>();
        footer.add("ToneLens · " + s.tag + " · " + PresetRepo.byId(host.style()).name);
        footer.add(String.format(Locale.US, "RMS %.2f → %.2f dB · score %d → %d",
                p.rmsBeforeDb, p.rmsAfterDb, p.scoreBefore, p.scoreAfter));
        footer.add(String.format(Locale.US, "preamp %+.1f dB · makeup %+.1f dB · %d 段",
                p.preampDb, p.makeupDb, p.nFilters));
        footer.add("未校准手机麦：>" + Ui.hz(s.micConfidenceMaxHz) + " 仅参考；评分仅用于前后对比");
        try {
            showExport(Exporter.chartPng(host.store(), s.tag, chart, footer));
        } catch (Exception e) {
            Ui.toast(host.act(), "导出失败：" + e);
        }
    }

    private void showExport(File f) {
        exportPath.setText("已导出：" + f.getAbsolutePath());
        Ui.toast(host.act(), "已导出 " + f.getName());
    }
}
