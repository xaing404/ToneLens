package com.wb.audiotune.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.wb.audiotune.R;
import com.wb.audiotune.dsp.EqPreview;
import com.wb.audiotune.model.SessionMeta;
import com.wb.audiotune.model.SessionResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 诊断页：测量质量 / 置信度 / 房间 / 不可校正区 / 提升无效带 / 能力边界 / 建议。
 *
 * <p>这是本方案区别于普通 RTA 的关键（报告 §5.10）：EQ 只能削峰，
 * 凹陷、SBIR、混响、群延时都修不了，必须在界面上如实标出来，
 * 而不是让用户以为"点一下就平了"。
 */
public final class DiagPage extends Page {

    private LinearLayout container;
    private LinearLayout colLeft;
    private LinearLayout colRight;

    public DiagPage(MainUi host) {
        super(host);
    }

    @Override
    public String id() {
        return MainUi.PAGE_DIAG;
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent) {
        View v = inflater.inflate(R.layout.page_diag, parent, false);
        container = (LinearLayout) v.findViewById(R.id.diag_container);
        colLeft = (LinearLayout) v.findViewById(R.id.diag_col_left);
        colRight = (LinearLayout) v.findViewById(R.id.diag_col_right);
        render();
        return v;
    }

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
    public void onRefresh() {
        render();
    }

    private void render() {
        if (colLeft != null && colRight != null) {
            colLeft.removeAllViews();
            colRight.removeAllViews();
        } else if (container != null) {
            container.removeAllViews();
        } else {
            return;
        }
        SessionResult s = host.session();
        SessionMeta m = host.meta();
        int index = 0;

        if (s == null) {
            addCard(index++, host.act().getString(R.string.diag_card_quality),
                    "还没有分析结果。先在「测量」页完成一次 take，再用控制端分析并把 "
                            + "<tag>_result.json 推回本目录。", null, Ui.LEVEL_INFO);
            addCard(index++, host.act().getString(R.string.diag_card_boundary),
                    boundaryText(), null, Ui.LEVEL_WARN);
            return;
        }

        // ---- 测量质量 ----
        StringBuilder q = new StringBuilder();
        q.append("SNR ").append(Ui.dbPlain(s.snrDb)).append('\n');
        q.append("削波 ").append(s.clipped ? "有" : "无").append('\n');
        q.append("噪声底 ").append(String.format(Locale.US, "%.1f dBFS", s.noiseFloorDbfs)).append('\n');
        if (s.bandSnrMinDb != null) {
            q.append("可用带内最低 SNR ").append(Ui.dbPlain(s.bandSnrMinDb)).append('\n');
        }
        if (m != null) {
            q.append("采集源 ").append(m.source).append('\n');
            q.append("采样率 ").append(m.sampleRate).append(" Hz\n");
            q.append("音量档 ").append(m.volume).append(" / ").append(m.volumeMax).append('\n');
            q.append("采集时长 ").append(Ui.seconds(m.durationS)).append('\n');
            if (!"UNPROCESSED".equals(m.source)) {
                q.append("未取得 UNPROCESSED：链路可能含 AGC，同条件两次测量电平会漂移\n");
            }
        }
        addCard(index++, host.act().getString(R.string.diag_card_quality), q.toString().trim(),
                s.clipped ? "有削波" : "无削波", s.clipped ? Ui.LEVEL_BAD : Ui.LEVEL_GOOD);

        // ---- 置信度 ----
        StringBuilder c = new StringBuilder();
        c.append("置信度 ").append(Ui.confidenceLabel(s.confidence)).append('\n');
        c.append("未校准手机麦：").append(Ui.hz(s.micConfidenceMaxHz))
                .append(" 以上仅作参考，不参与拟合与评分\n");
        if (s.bandSnrMinDb != null && s.bandSnrMinDb < 8.0) {
            c.append("可用带内最低 SNR < 8 dB：结果照出，但明确标注不可信\n");
        }
        if (s.clipped) {
            c.append("存在削波：本次曲线不可用于判定\n");
        }
        if (s.snrDb < 20.0) {
            c.append("全局 SNR < 20 dB：噪声污染严重，建议在安静环境重测\n");
        }
        addCard(index++, host.act().getString(R.string.diag_card_confidence), c.toString().trim(),
                Ui.confidenceLabel(s.confidence),
                "high".equals(s.confidence) ? Ui.LEVEL_GOOD
                        : ("low".equals(s.confidence) ? Ui.LEVEL_BAD : Ui.LEVEL_WARN));

        // ---- 房间 ----
        StringBuilder room = new StringBuilder();
        if (s.rt60S > 0.0) {
            room.append("RT60 ").append(Ui.seconds(s.rt60S)).append('\n');
        } else {
            room.append("RT60 未能估计：近场单点测量，房间信息有限\n");
        }
        if (s.modes.isEmpty()) {
            room.append("未检出 20–300 Hz 的突出模态");
        } else {
            room.append("模态：");
            for (int i = 0; i < s.modes.size(); i++) {
                SessionResult.Mode mode = s.modes.get(i);
                if (i > 0) {
                    room.append("、");
                }
                room.append(String.format(Locale.US, "%.0f Hz(%+.1f dB, Q%.1f)",
                        mode.freqHz, mode.gainDb, mode.q));
            }
        }
        addCard(index++, host.act().getString(R.string.diag_card_room), room.toString(),
                s.modes.isEmpty() ? null : s.modes.size() + " 个模态", Ui.LEVEL_INFO);

        // ---- 不可校正区 ----
        StringBuilder un = new StringBuilder();
        if (s.limited.isEmpty() && s.nulls.isEmpty()) {
            un.append("未检出不可校正区");
        } else {
            for (SessionResult.LimitedBand b : s.limited) {
                un.append("提升受限 ").append(Ui.hzRange(b.fLo, b.fHi))
                        .append("：需 ").append(Ui.db1(b.neededBoostDb))
                        .append("，超出 +3 dB 安全上限，建议调整摆位\n");
            }
            for (SessionResult.NullBand b : s.nulls) {
                un.append("深窄凹陷 ").append(Ui.hzRange(b.fLo, b.fHi))
                        .append(String.format(Locale.US, "：深 %.1f dB、宽 %.2f oct，EQ 填不平\n",
                                b.depthDb, b.widthOct));
            }
            un.append("以上频段已从拟合与评分中排除");
        }
        addCard(index++, host.act().getString(R.string.diag_card_uncorrectable),
                un.toString().trim(),
                (s.limited.isEmpty() && s.nulls.isEmpty()) ? null : "不可校正",
                (s.limited.isEmpty() && s.nulls.isEmpty()) ? Ui.LEVEL_GOOD : Ui.LEVEL_WARN);

        // ---- 提升无效带 ----
        List<double[]> bad = host.ineffectiveBands();
        StringBuilder ineff = new StringBuilder();
        if (host.baseTag() == null || host.afterTag() == null) {
            ineff.append("需要先在「历史」页选定基线与复测，才能判定「提升是否兑现」。");
        } else if (bad.isEmpty()) {
            ineff.append("未检出提升无效带：模型要求的提升基本兑现。");
        } else {
            for (double[] b : bad) {
                ineff.append(Ui.hzRange(b[0], b[1]))
                        .append("：模型要求提升但实际兑现 < 50%，下一轮应排除后重拟合\n");
            }
            ineff.append("（阈值：模型 > 1.5 dB 且兑现 < 50%，连续 ≥ 1/12 oct）");
        }
        addCard(index++, host.act().getString(R.string.diag_card_ineffective),
                ineff.toString().trim(), bad.isEmpty() ? null : bad.size() + " 段",
                bad.isEmpty() ? Ui.LEVEL_GOOD : Ui.LEVEL_WARN);

        // ---- 能力边界 ----
        addCard(index++, host.act().getString(R.string.diag_card_boundary), boundaryText(),
                "硬边界", Ui.LEVEL_WARN);

        // ---- 建议 ----
        StringBuilder adv = new StringBuilder();
        adv.append("1. 基线与复测必须同一噪声条件下连续完成；跨时段对比会把噪声差算成模型误差\n");
        adv.append("2. 测量音量固定 9/16：16 会削波，6 以下低频 SNR 不足\n");
        adv.append("3. 噪声底抬升 > 3 dB 时重测，不要用被污染的曲线下结论\n");
        adv.append("4. 高于 ").append(Ui.hz(s.micConfidenceMaxHz))
                .append(" 的数据不参与拟合；需要高频校正请先补机型校准\n");
        adv.append("5. 建议一周后复测对比，验证 EQ 在真实使用中的稳定性");
        addCard(index, host.act().getString(R.string.diag_card_advice), adv.toString(),
                null, Ui.LEVEL_INFO);
    }

    private String boundaryText() {
        return "EQ 的能力边界是削峰：\n"
                + "· 凹陷 / SBIR 干涉零点：需要 +10 dB 以上增益，会烧掉 headroom 并加重失真\n"
                + "· 混响与群延时：属于时域问题，EQ 修不了\n"
                + "· 房间模态：只能削峰，削不干净的部分应通过摆位与吸声解决\n"
                + "· 提升量硬限 +3 dB、Q ≤ 6、preamp = −max(EQ)：防止「越调越差」的三条硬约束";
    }

    private void addCard(int index, String title, String body, String badge, int level) {
        View v = host.inflater().inflate(R.layout.item_diag_card, null, false);
        ((TextView) v.findViewById(R.id.diag_title)).setText(title);
        ((TextView) v.findViewById(R.id.diag_body)).setText(body);
        TextView b = (TextView) v.findViewById(R.id.diag_badge);
        if (badge == null) {
            b.setVisibility(View.GONE);
        } else {
            b.setVisibility(View.VISIBLE);
            b.setText(badge);
            b.setBackgroundResource(level == Ui.LEVEL_GOOD ? R.drawable.bg_badge_good
                    : (level == Ui.LEVEL_BAD ? R.drawable.bg_badge_bad
                    : (level == Ui.LEVEL_WARN ? R.drawable.bg_badge_warn
                    : R.drawable.bg_badge_info)));
        }
        ViewGroup target;
        if (colLeft != null && colRight != null) {
            target = (index % 2 == 0) ? colLeft : colRight;
        } else {
            target = container;
        }
        target.addView(v);
    }

    /** 供其他页面复用的诊断数据（当前未使用，保留以便扩展）。 */
    public List<String> summaryLines() {
        List<String> out = new ArrayList<String>();
        SessionResult s = host.session();
        if (s == null) {
            return out;
        }
        out.add("SNR " + Ui.dbPlain(s.snrDb));
        out.add("可用频段 " + Ui.hzRange(s.usableLo, s.usableHi));
        out.add("不可校正区 " + (s.limited.size() + s.nulls.size()) + " 段");
        return out;
    }

    /** 预览口径里的评分（页面之间共用同一份结论）。 */
    public EqPreview.Result preview() {
        return host.preview();
    }
}
