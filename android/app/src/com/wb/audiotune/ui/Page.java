package com.wb.audiotune.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

/**
 * 一个页面（导航项对应的一屏）。
 *
 * <p>页面只负责"把状态画出来"和"把用户动作交回 {@link MainUi}"，不自己读写磁盘、
 * 不自己算指标——所有口径都收敛在 {@code EqPreview} 与 {@code SessionStore}，
 * 避免同一个数字在两个页面各算一遍。
 */
public abstract class Page {

    protected final MainUi host;
    protected View root;

    public Page(MainUi host) {
        this.host = host;
    }

    public abstract String id();

    public abstract View onCreateView(LayoutInflater inflater, ViewGroup parent);

    public void onShow() {
    }

    public void onHide() {
    }

    /** 会话（分析结果 / 采集元数据）换了。 */
    public void onSessionChanged() {
    }

    /** EQ 方案变了；structural 为 true 表示滤波器数量或身份变化，需要重建行。 */
    public void onPlanChanged(boolean structural) {
    }

    /** 风格预设换了（只改目标曲线）。 */
    public void onStyleChanged() {
    }

    /** 顶栏"刷新"被按下，页面应重新扫盘。 */
    public void onRefresh() {
    }
}
