package com.wb.audiotune.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.wb.audiotune.R;

/**
 * 电平条：把 dBFS 映射成一条可扫视的条带，范围 −60…0 dBFS。
 *
 * <p>用途只有两个：环境噪声检查时看噪声底是否抬升，正式测量前确认没有削波风险。
 * 它不是 RTA，也不参与任何计算。
 */
public final class LevelMeterView extends View {

    private static final double DB_MIN = -60.0;
    private static final double DB_MAX = 0.0;

    private double levelDb = -120.0;
    private double peakDb = -120.0;
    private boolean clipped = false;

    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPeak = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public LevelMeterView(Context ctx) {
        super(ctx);
        init();
    }

    public LevelMeterView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        init();
    }

    public LevelMeterView(Context ctx, AttributeSet attrs, int defStyleAttr) {
        super(ctx, attrs, defStyleAttr);
        init();
    }

    private void init() {
        Context c = getContext();
        pTrack.setColor(Ui.color(c, R.color.bg_elevated));
        pFill.setColor(Ui.color(c, R.color.good));
        pPeak.setColor(Ui.color(c, R.color.text_primary));
    }

    public void setLevel(double rmsDbfs, double peakDbfs, boolean clipped) {
        this.levelDb = rmsDbfs;
        this.peakDb = peakDbfs;
        this.clipped = clipped;
        invalidate();
    }

    public void reset() {
        levelDb = -120.0;
        peakDb = -120.0;
        clipped = false;
        invalidate();
    }

    private float xOf(double db, float left, float right) {
        double t = (Math.max(DB_MIN, Math.min(DB_MAX, db)) - DB_MIN) / (DB_MAX - DB_MIN);
        return (float) (left + t * (right - left));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float r = h / 2f;
        rect.set(0, 0, w, h);
        canvas.drawRoundRect(rect, r, r, pTrack);

        if (levelDb > DB_MIN) {
            float x = xOf(levelDb, 0, w);
            rect.set(0, 0, x, h);
            if (clipped || levelDb >= -3.0) {
                pFill.setColor(Ui.color(getContext(), R.color.bad));
            } else if (levelDb >= -12.0) {
                pFill.setColor(Ui.color(getContext(), R.color.warn));
            } else {
                pFill.setColor(Ui.color(getContext(), R.color.good));
            }
            canvas.drawRoundRect(rect, r, r, pFill);
        }
        if (peakDb > DB_MIN) {
            float x = xOf(peakDb, 0, w);
            canvas.drawLine(x, 0, x, h, pPeak);
        }
    }
}
