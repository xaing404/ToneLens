package com.wb.audiotune.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.wb.audiotune.R;
import com.wb.audiotune.data.SessionStore;
import com.wb.audiotune.dsp.EqPreview;
import com.wb.audiotune.model.SessionMeta;
import com.wb.audiotune.model.SessionResult;

import java.util.List;
import java.util.Locale;

/**
 * 历史与闭环页：会话列表 + 基线/复测对比。
 *
 * <p>闭环口径照抄 {@code deployment/closed_loop.py}：先扣掉中位偏移再比形状，
 * 偏移单独报告；对比频段默认 1–7 kHz（AGENTS.md §6 的命令口径）。
 *
 * <p>页面顶部常驻一条警告：基线与复测必须同一噪声条件下连续完成，
 * 跨时段对比会把噪声差算成模型误差（修复文档 FIX-04 的方法学修正）。
 */
public final class HistoryPage extends Page {

    /** 闭环判定的合格线：acceptance.md B5 ≤ 2.0 dB。 */
    private static final double B5_LIMIT_DB = 2.0;
    /** 噪声底差 > 3 dB 视为跨噪声条件，结论不可靠。 */
    private static final double NOISE_DRIFT_DB = 3.0;

    private TextView comparePair;
    private LinearLayout compareContainer;
    private LinearLayout compareBadges;
    private TextView comparePoints;
    private LinearLayout sessionContainer;

    public HistoryPage(MainUi host) {
        super(host);
    }

    @Override
    public String id() {
        return MainUi.PAGE_HISTORY;
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent) {
        View v = inflater.inflate(R.layout.page_history, parent, false);
        comparePair = (TextView) v.findViewById(R.id.compare_pair);
        compareContainer = (LinearLayout) v.findViewById(R.id.compare_container);
        compareBadges = (LinearLayout) v.findViewById(R.id.compare_badges);
        comparePoints = (TextView) v.findViewById(R.id.compare_points);
        sessionContainer = (LinearLayout) v.findViewById(R.id.session_container);
        v.findViewById(R.id.btn_clear_compare).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.clearCompare();
            }
        });
        render();
        return v;
    }

    @Override
    public void onShow() {
        render();
    }

    @Override
    public void onRefresh() {
        render();
    }

    @Override
    public void onSessionChanged() {
        render();
    }

    private void render() {
        renderCompare();
        renderSessions();
    }

    private void renderCompare() {
        compareContainer.removeAllViews();
        comparePoints.setText("");
        String base = host.baseTag();
        String after = host.afterTag();
        if (base == null || after == null) {
            comparePair.setText("未选择：在下方列表里分别点「设为基线」和「设为复测」");
            compareContainer.setVisibility(View.GONE);
            compareBadges.setVisibility(View.GONE);
            comparePoints.setVisibility(View.GONE);
            return;
        }
        compareContainer.setVisibility(View.VISIBLE);
        compareBadges.setVisibility(View.VISIBLE);
        comparePoints.setVisibility(View.VISIBLE);
        comparePair.setText("基线 " + base + "  →  复测 " + after + "（1–7 kHz）");

        EqPreview.ClosedLoop c = host.closedLoop();
        if (c == null) {
            comparePair.setText("基线 " + base + " / 复测 " + after + "：缺少分析结果文件");
            compareContainer.setVisibility(View.GONE);
            compareBadges.setVisibility(View.GONE);
            comparePoints.setVisibility(View.GONE);
            return;
        }
        LayoutInflater inf = host.inflater();
        Ui.addKv(inf, compareContainer, "下发的 EQ", host.appliedPlanLabel());
        Ui.addKv(inf, compareContainer, "预测 vs 实测 RMS", Ui.dbPlain(c.rmsDb));
        Ui.addKv(inf, compareContainer, "最大偏差", Ui.dbPlain(c.maxDb));
        Ui.addKv(inf, compareContainer, "相关系数",
                String.format(Locale.US, "%.3f", c.correlation));
        Ui.addKv(inf, compareContainer, "电平偏移（单独报告）", Ui.db1(c.levelOffsetDb));
        Ui.addKv(inf, compareContainer, "相对目标 RMS",
                Ui.dbPlain(c.targetRmsBeforeDb) + " → " + Ui.dbPlain(c.targetRmsAfterDb));
        Ui.addKv(inf, compareContainer, "改善", Ui.pct(c.improvementPct));

        String[] bt = new String[2];
        int[] bl = new int[2];
        int n = 0;
        bt[n] = c.rmsDb <= B5_LIMIT_DB ? "B5 通过（≤2.0 dB）" : "B5 未达（>2.0 dB）";
        bl[n++] = c.rmsDb <= B5_LIMIT_DB ? Ui.LEVEL_GOOD : Ui.LEVEL_BAD;

        SessionResult b = host.store().loadResult(base);
        SessionResult a = host.store().loadResult(after);
        if (b != null && a != null) {
            double drift = Math.abs(b.noiseFloorDbfs - a.noiseFloorDbfs);
            if (drift > NOISE_DRIFT_DB) {
                bt[n] = String.format(Locale.US, "跨噪声条件（噪声底差 %.1f dB），结论不可靠", drift);
                bl[n++] = Ui.LEVEL_WARN;
            } else {
                bt[n] = "同噪声条件";
                bl[n++] = Ui.LEVEL_GOOD;
            }
        }
        Ui.setBadges(compareBadges, java.util.Arrays.copyOf(bt, n), java.util.Arrays.copyOf(bl, n));

        StringBuilder sb = new StringBuilder();
        sb.append("f(Hz)      基线     预测     实测      Δ\n");
        for (double[] p : c.points) {
            sb.append(String.format(Locale.US, "%-9.0f %+7.2f %+7.2f %+7.2f %+7.2f%n",
                    p[0], p[1], p[2], p[3], p[4]));
        }
        comparePoints.setText(sb.toString());
    }

    private void renderSessions() {
        sessionContainer.removeAllViews();
        List<SessionStore.Entry> entries = host.store().list();
        if (entries.isEmpty()) {
            TextView empty = new TextView(host.act());
            empty.setText("目录里还没有 take：" + host.store().dir().getAbsolutePath());
            empty.setTextColor(Ui.color(host.act(), R.color.text_secondary));
            empty.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    host.act().getResources().getDimension(R.dimen.text_caption));
            sessionContainer.addView(empty);
            return;
        }
        for (SessionStore.Entry e : entries) {
            sessionContainer.addView(buildRow(e));
        }
    }

    private View buildRow(final SessionStore.Entry e) {
        View v = host.inflater().inflate(R.layout.item_session, sessionContainer, false);
        ((TextView) v.findViewById(R.id.session_tag)).setText(e.tag);

        SessionResult r = e.hasResult ? host.store().loadResult(e.tag) : null;
        SessionMeta m = e.hasMeta ? host.store().loadMeta(e.tag) : null;

        StringBuilder meta = new StringBuilder();
        meta.append(Ui.time(e.mtime));
        if (r != null) {
            meta.append(" · ").append(r.styleName)
                    .append(" · RMS ").append(Ui.dbPlain(r.rmsBeforeDb))
                    .append(" → ").append(Ui.dbPlain(r.rmsAfterDb))
                    .append(" · score ").append(r.scoreBefore).append(" → ").append(r.scoreAfter);
        } else {
            meta.append(" · 无分析结果（需控制端 analyze 后推回）");
        }
        if (m != null) {
            meta.append(" · ").append(m.source).append(" · 音量 ").append(m.volume);
        }
        ((TextView) v.findViewById(R.id.session_meta)).setText(meta.toString());

        TextView badge = (TextView) v.findViewById(R.id.session_badge);
        String mark = null;
        int level = Ui.LEVEL_INFO;
        if (e.tag.equals(host.baseTag())) {
            mark = "基线";
            level = Ui.LEVEL_GOOD;
        } else if (e.tag.equals(host.afterTag())) {
            mark = "复测";
            level = Ui.LEVEL_WARN;
        } else if (host.session() != null && e.tag.equals(host.session().tag)) {
            mark = "当前";
        }
        if (mark == null) {
            badge.setVisibility(View.GONE);
        } else {
            badge.setVisibility(View.VISIBLE);
            badge.setText(mark);
            badge.setBackgroundResource(level == Ui.LEVEL_GOOD ? R.drawable.bg_badge_good
                    : (level == Ui.LEVEL_WARN ? R.drawable.bg_badge_warn : R.drawable.bg_badge_info));
        }

        Button load = (Button) v.findViewById(R.id.btn_load);
        Button base = (Button) v.findViewById(R.id.btn_base);
        Button after = (Button) v.findViewById(R.id.btn_after);
        load.setEnabled(r != null);
        base.setEnabled(r != null);
        after.setEnabled(r != null);
        load.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.loadSession(e.tag);
                host.show(MainUi.PAGE_RESULT);
            }
        });
        base.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.setBaseTag(e.tag);
            }
        });
        after.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                host.setAfterTag(e.tag);
            }
        });
        return v;
    }
}
