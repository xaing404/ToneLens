package com.wb.audiotune.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.wb.audiotune.R;

import java.util.Locale;

/**
 * 评分环：0–100，中心显示校正后分数，下方给出"前 → 后"。
 *
 * <p>评分口径是 {@code 100 − 4 × RMS}（AGENTS.md §7.5），只能用于前后对比，
 * 不是绝对音质——页面上的说明文字必须和这个组件一起出现。
 */
public final class ScoreGaugeView extends View {

    private int scoreBefore = 0;
    private int scoreAfter = 0;

    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pValue = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arc = new RectF();

    public ScoreGaugeView(Context ctx) {
        super(ctx);
        init();
    }

    public ScoreGaugeView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        init();
    }

    public ScoreGaugeView(Context ctx, AttributeSet attrs, int defStyleAttr) {
        super(ctx, attrs, defStyleAttr);
        init();
    }

    private void init() {
        Context c = getContext();
        pTrack.setStyle(Paint.Style.STROKE);
        pTrack.setStrokeWidth(Ui.dp(c, 8f));
        pTrack.setColor(Ui.color(c, R.color.bg_elevated));
        pValue.setStyle(Paint.Style.STROKE);
        pValue.setStrokeWidth(Ui.dp(c, 8f));
        pValue.setStrokeCap(Paint.Cap.ROUND);
        pText.setColor(Ui.color(c, R.color.text_primary));
        pText.setTextSize(c.getResources().getDimension(R.dimen.text_display));
        pText.setFakeBoldText(true);
        pSub.setColor(Ui.color(c, R.color.text_secondary));
        pSub.setTextSize(c.getResources().getDimension(R.dimen.text_micro));
    }

    public void setScores(int before, int after) {
        this.scoreBefore = before;
        this.scoreAfter = after;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float pad = Ui.dp(getContext(), 8f);
        arc.set(pad, pad, w - pad, h - pad);
        float start = 135f;
        float sweep = 270f;
        canvas.drawArc(arc, start, sweep, false, pTrack);

        float v = Math.max(0f, Math.min(100f, scoreAfter)) / 100f;
        int color;
        if (scoreAfter >= 85) {
            color = Ui.color(getContext(), R.color.good);
        } else if (scoreAfter >= 70) {
            color = Ui.color(getContext(), R.color.warn);
        } else {
            color = Ui.color(getContext(), R.color.bad);
        }
        pValue.setColor(color);
        canvas.drawArc(arc, start, sweep * v, false, pValue);

        String main = String.valueOf(scoreAfter);
        float mw = pText.measureText(main);
        canvas.drawText(main, (w - mw) / 2f, h / 2f + pText.getTextSize() / 3f, pText);

        String sub = String.format(Locale.US, "%d → %d", scoreBefore, scoreAfter);
        float sw = pSub.measureText(sub);
        canvas.drawText(sub, (w - sw) / 2f, h - pad, pSub);
    }
}
