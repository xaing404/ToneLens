package com.wb.audiotune.ui;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.wb.audiotune.R;
import com.wb.audiotune.data.SessionStore;
import com.wb.audiotune.dsp.EqPreview;
import com.wb.audiotune.model.EqFilter;
import com.wb.audiotune.model.EqPlan;
import com.wb.audiotune.model.SessionMeta;
import com.wb.audiotune.model.SessionResult;

import java.util.ArrayList;
import java.util.List;

/**
 * 界面总控：导航、页面切换、当前会话与 EQ 方案的状态。
 *
 * <p>状态只有一份（session / plan / style / bypass），页面通过回调重绘；
 * 预览结论 {@link #preview()} 由 {@link EqPreview} 统一计算，页面不各自重算，
 * 这样"结果页的评分"和"EQ 页的约束徽标"永远是同一套数字。
 *
 * <p>风格切换只改目标曲线（报告 §5.8）：如果目录里有控制端生成的
 * {@code eq_<style>.json} 就一并载入该风格的参数，否则保留当前 EQ 并如实提示
 * "仅预览目标曲线"——端侧不做重新拟合。
 */
public final class MainUi {

    public static final String PAGE_MEASURE = "measure";
    public static final String PAGE_RESULT = "result";
    public static final String PAGE_EQ = "eq";
    public static final String PAGE_DIAG = "diag";
    public static final String PAGE_HISTORY = "history";

    public static final int REQ_MIC = 1001;

    private static final String K_PAGE = "page";
    private static final String K_TAG = "tag";
    private static final String K_STYLE = "style";
    private static final String K_BASE = "base";
    private static final String K_AFTER = "after";

    private final Activity act;
    private final SessionStore store;
    private final LayoutInflater inflater;

    private final List<Page> pages = new ArrayList<Page>();
    private final List<View> navViews = new ArrayList<View>();
    private final List<String> navIds = new ArrayList<String>();

    private FrameLayout content;
    private TextView title;
    private TextView subtitle;
    private String current = PAGE_MEASURE;

    private SessionResult session;
    private SessionMeta meta;
    private EqPlan plan = new EqPlan();
    private EqPlan planOriginal = new EqPlan();
    private String style = "harman_room";
    private String planSource = "";
    private boolean bypass;
    private boolean planDirty;
    private EqPreview.Result preview = new EqPreview.Result();
    private String baseTag;
    private String afterTag;

    public MainUi(Activity act) {
        this.act = act;
        this.store = new SessionStore(act);
        this.inflater = LayoutInflater.from(act);
    }

    public Activity act() {
        return act;
    }

    public SessionStore store() {
        return store;
    }

    public LayoutInflater inflater() {
        return inflater;
    }

    public SessionResult session() {
        return session;
    }

    public SessionMeta meta() {
        return meta;
    }

    public EqPlan plan() {
        return plan;
    }

    public EqPlan planOriginal() {
        return planOriginal;
    }

    public String style() {
        return style;
    }

    public String planSource() {
        return planSource;
    }

    public boolean bypass() {
        return bypass;
    }

    public boolean planDirty() {
        return planDirty;
    }

    public EqPreview.Result preview() {
        return preview;
    }

    public String baseTag() {
        return baseTag;
    }

    public String afterTag() {
        return afterTag;
    }

    public String currentPage() {
        return current;
    }

    // ------------------------------------------------------------------ 启动

    public void start(Bundle saved) {
        act.setContentView(R.layout.activity_main);
        content = (FrameLayout) act.findViewById(R.id.content);
        title = (TextView) act.findViewById(R.id.app_title);
        subtitle = (TextView) act.findViewById(R.id.app_subtitle);
        act.findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });
        buildNav();
        buildPages();
        if (saved != null) {
            restore(saved);
        }
        autoLoad();
        recompute();
        show(current);
    }

    private void buildNav() {
        LinearLayout nav = (LinearLayout) act.findViewById(R.id.nav_container);
        String[] ids = {PAGE_MEASURE, PAGE_RESULT, PAGE_EQ, PAGE_DIAG, PAGE_HISTORY};
        String[] labels = {
                act.getString(R.string.nav_measure),
                act.getString(R.string.nav_result),
                act.getString(R.string.nav_eq),
                act.getString(R.string.nav_diag),
                act.getString(R.string.nav_history)};
        boolean horizontal = nav.getOrientation() == LinearLayout.HORIZONTAL;
        for (int i = 0; i < ids.length; i++) {
            View v = inflater.inflate(R.layout.item_nav, nav, false);
            ((TextView) v.findViewById(R.id.nav_label)).setText(labels[i]);
            final String id = ids[i];
            v.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    show(id);
                }
            });
            LinearLayout.LayoutParams lp;
            if (horizontal) {
                lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            } else {
                lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        act.getResources().getDimensionPixelSize(R.dimen.nav_item_height));
            }
            nav.addView(v, lp);
            navViews.add(v);
            navIds.add(id);
        }
    }

    private void buildPages() {
        pages.add(new MeasurePage(this));
        pages.add(new ResultPage(this));
        pages.add(new EqPage(this));
        pages.add(new DiagPage(this));
        pages.add(new HistoryPage(this));
        for (Page p : pages) {
            p.root = p.onCreateView(inflater, content);
            p.root.setVisibility(View.GONE);
            content.addView(p.root, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    public void show(String id) {
        for (Page p : pages) {
            boolean on = p.id().equals(id);
            if (on) {
                p.root.setVisibility(View.VISIBLE);
                p.onShow();
            } else if (p.root.getVisibility() == View.VISIBLE) {
                p.root.setVisibility(View.GONE);
                p.onHide();
            }
        }
        current = id;
        for (int i = 0; i < navViews.size(); i++) {
            boolean on = navIds.get(i).equals(id);
            View v = navViews.get(i);
            v.setBackgroundResource(on ? R.drawable.bg_chip_selected : R.drawable.bg_nav_item);
            v.findViewById(R.id.nav_indicator).setVisibility(on ? View.VISIBLE : View.INVISIBLE);
            TextView lab = (TextView) v.findViewById(R.id.nav_label);
            lab.setTextColor(Ui.color(act, on ? R.color.text_primary : R.color.text_secondary));
        }
        updateSubtitle();
    }

    private void updateSubtitle() {
        if (subtitle == null) {
            return;
        }
        String s;
        if (PAGE_MEASURE.equals(current)) {
            s = "权限 → 路由 → 噪声 → 测量 → 门控";
        } else if (PAGE_RESULT.equals(current)) {
            // 显示"当前风格"而不是会话原始风格：切换预设后目标曲线已经变了
            s = session == null ? act.getString(R.string.result_empty)
                    : session.tag + " · " + com.wb.audiotune.data.PresetRepo.byId(style).name;
        } else if (PAGE_EQ.equals(current)) {
            s = preview.nFilters + " 段 · preamp " + Ui.db1(preview.preampDb)
                    + " · makeup " + Ui.db1(preview.makeupDb);
        } else if (PAGE_DIAG.equals(current)) {
            s = session == null ? act.getString(R.string.result_empty)
                    : "置信度 " + Ui.confidenceLabel(session.confidence)
                    + " · SNR " + Ui.dbPlain(session.snrDb);
        } else {
            s = store.list().size() + " 个 take";
        }
        subtitle.setText(s);
    }

    public void setTitle(String t) {
        if (title != null) {
            title.setText(t);
        }
    }

    // ------------------------------------------------------------------ 会话

    private void autoLoad() {
        if (session != null) {
            return;
        }
        List<SessionStore.Entry> entries = store.list();
        for (SessionStore.Entry e : entries) {
            if (e.hasResult) {
                loadSession(e.tag);
                return;
            }
        }
    }

    public void loadSession(String tag) {
        SessionResult s = store.loadResult(tag);
        if (s == null) {
            Ui.toast(act, "没有找到 " + tag + "_result.json");
            return;
        }
        session = s;
        meta = store.loadMeta(tag);
        style = s.style;
        EqPlan fromFile = store.loadPlanForStyle(style);
        if (fromFile != null) {
            plan = fromFile;
            planOriginal = fromFile.copy();
            planSource = "已载入控制端生成的 eq_" + style + ".json";
        } else {
            plan = s.eq.copy();
            planOriginal = s.eq.copy();
            planSource = "使用分析结果内嵌的 EQ 参数（未找到 eq_" + style + ".json）";
        }
        planDirty = false;
        bypass = false;
        recompute();
        notifySession();
        notifyStyle();
        notifyPlan(true);
        updateSubtitle();
    }

    /** 切换风格：只改目标曲线；有对应 eq_<style>.json 时一并载入参数。 */
    public void setStyle(String style) {
        this.style = style;
        EqPlan p = store.loadPlanForStyle(style);
        boolean structural = false;
        if (p != null) {
            plan = p;
            planOriginal = p.copy();
            planSource = "已载入控制端生成的 eq_" + style + ".json";
            planDirty = false;
            structural = true;
        } else {
            planSource = "未找到 eq_" + style + ".json：沿用当前 EQ 参数，仅预览目标曲线；"
                    + "请用 python deployment/presets.py " + currentTagOrHint()
                    + " 生成后推回本目录";
        }
        recompute();
        notifyStyle();
        notifyPlan(structural);
        updateSubtitle();
    }

    private String currentTagOrHint() {
        return session == null ? "<tag>" : session.tag;
    }

    public void refresh() {
        if (session != null && store.hasResult(session.tag)) {
            String tag = session.tag;
            SessionResult s = store.loadResult(tag);
            if (s != null) {
                session = s;
                meta = store.loadMeta(tag);
                if (!planDirty) {
                    EqPlan p = store.loadPlanForStyle(style);
                    if (p != null) {
                        plan = p;
                        planOriginal = p.copy();
                        planSource = "已载入控制端生成的 eq_" + style + ".json";
                    } else {
                        plan = s.eq.copy();
                        planOriginal = s.eq.copy();
                    }
                    notifyPlan(true);
                }
                recompute();
                notifySession();
            }
        } else {
            session = null;
            meta = null;
            autoLoad();
            recompute();
            notifySession();
            notifyPlan(true);
        }
        for (Page p : pages) {
            p.onRefresh();
        }
        updateSubtitle();
        Ui.toast(act, "已刷新");
    }

    // ------------------------------------------------------------------ EQ 编辑

    public void updateFilter(int index, EqFilter f) {
        if (index < 0 || index >= plan.filters.size()) {
            return;
        }
        plan.filters.set(index, f);
        planDirty = true;
        recompute();
        notifyPlan(false);
        updateSubtitle();
    }

    /** 一次性提交整组滤波器：滑杆连续拖动时只触发一次重算与重绘。 */
    public void updateFilters(List<EqFilter> list) {
        plan.filters.clear();
        for (EqFilter f : list) {
            plan.filters.add(f.copy());
        }
        planDirty = true;
        recompute();
        notifyPlan(false);
        updateSubtitle();
    }

    public void toggleFilter(int index) {
        if (index < 0 || index >= plan.filters.size()) {
            return;
        }
        EqFilter f = plan.filters.get(index);
        f.enabled = !f.enabled;
        planDirty = true;
        recompute();
        notifyPlan(false);
        updateSubtitle();
    }

    public void removeFilter(int index) {
        if (index < 0 || index >= plan.filters.size()) {
            return;
        }
        plan.filters.remove(index);
        planDirty = true;
        recompute();
        notifyPlan(true);
        updateSubtitle();
    }

    public void addFilter() {
        if (plan.filters.size() >= EqPreview.MAX_FILTERS) {
            Ui.toast(act, "最多 " + EqPreview.MAX_FILTERS + " 段（硬约束 C3）");
            return;
        }
        plan.filters.add(new EqFilter("peak", 1000.0, 0.0, 1.0));
        planDirty = true;
        recompute();
        notifyPlan(true);
        updateSubtitle();
    }

    public void resetPlan() {
        plan = planOriginal.copy();
        planDirty = false;
        bypass = false;
        recompute();
        notifyPlan(true);
        updateSubtitle();
    }

    public void setBypass(boolean b) {
        bypass = b;
        recompute();
        notifyPlan(false);
        updateSubtitle();
    }

    /** 下发/导出用的压缩 JSON（只含启用的滤波器）。 */
    public String planJson() {
        return plan.toCompactString();
    }

    private void recompute() {
        preview = EqPreview.compute(session, plan, style, bypass);
    }

    // ------------------------------------------------------------------ 闭环

    public void setBaseTag(String tag) {
        baseTag = tag;
        for (Page p : pages) {
            p.onRefresh();
        }
    }

    public void setAfterTag(String tag) {
        afterTag = tag;
        for (Page p : pages) {
            p.onRefresh();
        }
    }

    public void clearCompare() {
        baseTag = null;
        afterTag = null;
        for (Page p : pages) {
            p.onRefresh();
        }
    }

    /**
     * 复测那一次<b>实际下发</b>的 EQ。
     *
     * <p>优先级：{@code meta_<tag>.json} 里记录的 eq 字符串（这是真正下发给播放链路的东西）
     * → 控制端生成的 {@code eq_<style>.json} → 复测结果内嵌的 eq（注意：那是"对复测曲线重新拟合"
     * 的结果，不是下发的方案，用它做闭环会把结论带偏）。
     */
    private EqPlan appliedPlan(SessionResult after, String afterTag) {
        SessionMeta m = store.loadMeta(afterTag);
        if (m != null && m.eq != null && !m.eq.trim().isEmpty() && !"{}".equals(m.eq.trim())) {
            try {
                EqPlan p = EqPlan.fromJson(new org.json.JSONObject(m.eq));
                if (!p.filters.isEmpty()) {
                    return p;
                }
            } catch (Exception ignored) {
                // meta 里的 eq 解析失败就继续往下退
            }
        }
        EqPlan byStyle = store.loadPlanForStyle(style);
        if (byStyle != null && !byStyle.filters.isEmpty()) {
            return byStyle;
        }
        if (after != null && !after.eq.filters.isEmpty()) {
            return after.eq;
        }
        return plan;
    }

    public EqPreview.ClosedLoop closedLoop() {
        if (baseTag == null || afterTag == null) {
            return null;
        }
        SessionResult b = store.loadResult(baseTag);
        SessionResult a = store.loadResult(afterTag);
        if (b == null || a == null) {
            return null;
        }
        return EqPreview.closedLoop(b, a, appliedPlan(a, afterTag), style, 1000.0, 7000.0);
    }

    public List<double[]> ineffectiveBands() {
        if (baseTag == null || afterTag == null) {
            return new ArrayList<double[]>();
        }
        SessionResult b = store.loadResult(baseTag);
        SessionResult a = store.loadResult(afterTag);
        if (b == null || a == null) {
            return new ArrayList<double[]>();
        }
        return EqPreview.ineffectiveBands(b, a, appliedPlan(a, afterTag));
    }

    /** 闭环对比用的是哪一份 EQ 参数——必须写出来，否则数字无法复现。 */
    public String appliedPlanLabel() {
        if (afterTag == null) {
            return "";
        }
        SessionMeta m = store.loadMeta(afterTag);
        if (m != null && m.eq != null && !m.eq.trim().isEmpty() && !"{}".equals(m.eq.trim())) {
            return "meta_" + afterTag + ".json 记录的下发参数";
        }
        if (store.hasPlanForStyle(style)) {
            return "eq_" + style + ".json";
        }
        return "复测结果内嵌的 EQ（不是下发参数，结论仅供參考）";
    }

    // ------------------------------------------------------------------ 权限

    public boolean hasMicPermission() {
        return act.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public void requestMicPermission() {
        act.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
    }

    public void onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_MIC) {
            return;
        }
        for (Page p : pages) {
            p.onRefresh();
        }
    }

    // ------------------------------------------------------------------ 状态保存

    public void saveState(Bundle out) {
        out.putString(K_PAGE, current);
        if (session != null) {
            out.putString(K_TAG, session.tag);
        }
        out.putString(K_STYLE, style);
        if (baseTag != null) {
            out.putString(K_BASE, baseTag);
        }
        if (afterTag != null) {
            out.putString(K_AFTER, afterTag);
        }
    }

    private void restore(Bundle b) {
        String page = b.getString(K_PAGE);
        if (page != null) {
            current = page;
        }
        String tag = b.getString(K_TAG);
        if (tag != null && store.hasResult(tag)) {
            loadSession(tag);
        }
        String st = b.getString(K_STYLE);
        if (st != null && session != null) {
            style = st;
        }
        baseTag = b.getString(K_BASE);
        afterTag = b.getString(K_AFTER);
    }

    // ------------------------------------------------------------------ 通知

    private void notifySession() {
        for (Page p : pages) {
            p.onSessionChanged();
        }
    }

    private void notifyPlan(boolean structural) {
        for (Page p : pages) {
            p.onPlanChanged(structural);
        }
    }

    private void notifyStyle() {
        for (Page p : pages) {
            p.onStyleChanged();
        }
    }
}
