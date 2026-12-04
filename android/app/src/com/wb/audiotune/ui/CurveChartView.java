package com.wb.audiotune.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import com.wb.audiotune.R;
import com.wb.audiotune.dsp.BiquadMag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 频响曲线图（自绘 Canvas，不依赖任何图表库）。
 *
 * <p>口径来自报告 §5.10：X 轴对数 20 Hz–20 kHz、Y 轴 −20～+15 dB、1 dB 网格；
 * 三条曲线为 实测（灰）/ 目标（蓝虚线）/ 预测校正（红），可选叠加 EQ 合成响应。
 * 配色与 {@code tools/analyze.py::plot_result} 一致，离线 PNG 与端侧图可直接对照。
 *
 * <p>叠加的区域语义（不可校正区必须"看得见"）：
 * <ul>
 *   <li>低于 {@code lowRefHz} 与高于麦克风置信上限的频段用斜纹标注"参考"；</li>
 *   <li>提升受限区（limited）用橙色半透明带；</li>
 *   <li>深窄凹陷（null）用紫色半透明带；</li>
 *   <li>可用频段在底部用一条括线标出。</li>
 * </ul>
 *
 * <p>性能：路径只在数据或尺寸变化时重建，{@code onDraw} 内不分配对象。
 */
public final class CurveChartView extends View {

    public interface OnCursorListener {
        void onCursor(String readout);
    }

    private static final double F_MIN = 20.0;
    private static final double F_MAX = 20000.0;
    private static final double DB_MIN = -20.0;
    private static final double DB_MAX = 15.0;
    private static final double[] TICKS = {20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000};
    private static final String[] TICK_LABELS = {
            "20", "50", "100", "200", "500", "1000", "2000", "5000", "10000", "20000"};
    private static final int[] DB_TICKS = {-20, -15, -10, -5, 0, 5, 10, 15};
    private static final String[] DB_LABELS = {
            "-20", "-15", "-10", "-5", "0", "+5", "+10", "+15"};

    private double[] freq = new double[0];
    private double[] measured = new double[0];
    private double[] target = new double[0];
    private double[] predicted = new double[0];
    private double[] eqDb = new double[0];

    private double usableLo = 0.0;
    private double usableHi = 0.0;
    private double maxFreq = 7000.0;
    private double lowRefHz = 80.0;
    private final List<double[]> limited = new ArrayList<double[]>();
    private final List<double[]> nulls = new ArrayList<double[]>();

    private boolean showTarget = true;
    private boolean showPredicted = true;
    private boolean showEq = false;
    private boolean showRegions = true;
    private double smoothFrac = 0.0;

    private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGridMinor = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGridMajor = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pMeasured = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTarget = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPredicted = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pEq = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRef = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pLimited = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pNull = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pUsable = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCursor = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path pathMeasured = new Path();
    private final Path pathTarget = new Path();
    private final Path pathPredicted = new Path();
    private final Path pathEq = new Path();
    private final RectF plot = new RectF();
    private final RectF tmp = new RectF();

    private int cursorIdx = -1;
    private String readout = "";
    private OnCursorListener listener;

    public CurveChartView(Context ctx) {
        super(ctx);
        init();
    }

    public CurveChartView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        init();
    }

    public CurveChartView(Context ctx, AttributeSet attrs, int defStyleAttr) {
        super(ctx, attrs, defStyleAttr);
        init();
    }

    private void init() {
        Context c = getContext();
        float d = c.getResources().getDisplayMetrics().density;

        pBg.setColor(Ui.color(c, R.color.bg_surface_alt));
        pGridMinor.setColor(Ui.color(c, R.color.grid_minor));
        pGridMinor.setStrokeWidth(1f);
        pGridMajor.setColor(Ui.color(c, R.color.grid_major));
        pGridMajor.setStrokeWidth(1f);
        pText.setColor(Ui.color(c, R.color.axis_text));
        pText.setTextSize(c.getResources().getDimension(R.dimen.text_micro));

        pMeasured.setStyle(Paint.Style.STROKE);
        pMeasured.setStrokeWidth(1.8f * d);
        pMeasured.setColor(Ui.color(c, R.color.curve_measured));

        pTarget.setStyle(Paint.Style.STROKE);
        pTarget.setStrokeWidth(1.8f * d);
        pTarget.setColor(Ui.color(c, R.color.curve_target));
        pTarget.setPathEffect(new DashPathEffect(new float[]{6f * d, 4f * d}, 0f));

        pPredicted.setStyle(Paint.Style.STROKE);
        pPredicted.setStrokeWidth(2.0f * d);
        pPredicted.setColor(Ui.color(c, R.color.curve_predicted));

        pEq.setStyle(Paint.Style.STROKE);
        pEq.setStrokeWidth(1.4f * d);
        pEq.setColor(Ui.color(c, R.color.curve_eq));

        pRef.setColor(Ui.color(c, R.color.reference_soft));
        pLimited.setColor(Ui.color(c, R.color.limited_soft));
        pNull.setColor(Ui.color(c, R.color.null_soft));
        pUsable.setStyle(Paint.Style.STROKE);
        pUsable.setStrokeWidth(2f * d);
        pUsable.setColor(Ui.color(c, R.color.good));
        pCursor.setStyle(Paint.Style.STROKE);
        pCursor.setStrokeWidth(1f * d);
        pCursor.setColor(Ui.color(c, R.color.cursor));
    }

    public void setOnCursorListener(OnCursorListener l) {
        this.listener = l;
    }

    public void setData(double[] freq, double[] measured, double[] target,
                        double[] predicted, double[] eqDb) {
        this.freq = freq == null ? new double[0] : freq;
        this.measured = measured == null ? new double[0] : measured;
        this.target = target == null ? new double[0] : target;
        this.predicted = predicted == null ? new double[0] : predicted;
        this.eqDb = eqDb == null ? new double[0] : eqDb;
        this.cursorIdx = -1;
        this.readout = "";
        rebuildPaths();
        invalidate();
    }

    /** 区域语义：可用频段、麦克风置信上限、低频参考线、不可校正区。 */
    public void setRegions(double usableLo, double usableHi, double maxFreq, double lowRefHz,
                           List<double[]> limited, List<double[]> nulls) {
        this.usableLo = usableLo;
        this.usableHi = usableHi;
        this.maxFreq = maxFreq;
        this.lowRefHz = lowRefHz;
        this.limited.clear();
        if (limited != null) {
            this.limited.addAll(limited);
        }
        this.nulls.clear();
        if (nulls != null) {
            this.nulls.addAll(nulls);
        }
        invalidate();
    }

    public void setShowTarget(boolean v) {
        showTarget = v;
        invalidate();
    }

    public void setShowPredicted(boolean v) {
        showPredicted = v;
        invalidate();
    }

    public void setShowEq(boolean v) {
        showEq = v;
        invalidate();
    }

    public void setShowRegions(boolean v) {
        showRegions = v;
        invalidate();
    }

    /** 额外显示平滑的分数倍频程；0 表示直接画存储曲线。 */
    public void setSmoothFrac(double frac) {
        if (smoothFrac == frac) {
            return;
        }
        smoothFrac = frac;
        rebuildPaths();
        invalidate();
    }

    public String readout() {
        return readout;
    }

    private void rebuildPaths() {
        pathMeasured.reset();
        pathTarget.reset();
        pathPredicted.reset();
        pathEq.reset();
        if (freq.length < 2 || plot.width() <= 0f || plot.height() <= 0f) {
            return;
        }
        buildPath(pathMeasured, applySmooth(measured));
        buildPath(pathTarget, applySmooth(target));
        buildPath(pathPredicted, applySmooth(predicted));
        buildPath(pathEq, applySmooth(eqDb));
    }

    private double[] applySmooth(double[] src) {
        if (smoothFrac <= 0.0 || src.length != freq.length) {
            return src;
        }
        return BiquadMag.smoothFracOctave(freq, src, smoothFrac, true);
    }

    private void buildPath(Path path, double[] y) {
        int n = Math.min(freq.length, y.length);
        boolean first = true;
        for (int i = 0; i < n; i++) {
            float px = xOf(freq[i]);
            float py = yOf(y[i]);
            if (first) {
                path.moveTo(px, py);
                first = false;
            } else {
                path.lineTo(px, py);
            }
        }
    }

    private float xOf(double f) {
        double t = (Math.log(Math.max(f, F_MIN)) - Math.log(F_MIN))
                / (Math.log(F_MAX) - Math.log(F_MIN));
        return (float) (plot.left + t * plot.width());
    }

    private float yOf(double db) {
        double v = Math.max(DB_MIN, Math.min(DB_MAX, db));
        double t = (v - DB_MIN) / (DB_MAX - DB_MIN);
        return (float) (plot.bottom - t * plot.height());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        Context c = getContext();
        plot.set(getResources().getDimensionPixelSize(R.dimen.chart_pad_left),
                getResources().getDimensionPixelSize(R.dimen.chart_pad_top),
                w - getResources().getDimensionPixelSize(R.dimen.chart_pad_right),
                h - getResources().getDimensionPixelSize(R.dimen.chart_pad_bottom));
        rebuildPaths();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (plot.width() <= 0f || plot.height() <= 0f) {
            return;
        }
        canvas.drawRoundRect(plot, 6f, 6f, pBg);

        int save = canvas.save();
        canvas.clipRect(plot);

        // 1 dB 细网格 + 5 dB 粗网格
        for (int db = (int) DB_MIN; db <= (int) DB_MAX; db++) {
            float y = yOf(db);
            canvas.drawLine(plot.left, y, plot.right, y, (db % 5 == 0) ? pGridMajor : pGridMinor);
        }
        for (int i = 0; i < TICKS.length; i++) {
            float x = xOf(TICKS[i]);
            canvas.drawLine(x, plot.top, x, plot.bottom, pGridMajor);
        }

        if (showRegions) {
            drawRegions(canvas);
        }

        if (showEq && eqDb.length > 1) {
            canvas.drawPath(pathEq, pEq);
        }
        if (showTarget && target.length > 1) {
            canvas.drawPath(pathTarget, pTarget);
        }
        if (showPredicted && predicted.length > 1) {
            canvas.drawPath(pathPredicted, pPredicted);
        }
        if (measured.length > 1) {
            canvas.drawPath(pathMeasured, pMeasured);
        }

        if (cursorIdx >= 0 && cursorIdx < freq.length) {
            float x = xOf(freq[cursorIdx]);
            canvas.drawLine(x, plot.top, x, plot.bottom, pCursor);
        }
        canvas.restoreToCount(save);

        // 轴标签（不参与裁剪）。对数轴高端刻度间距很小，固定全画会互相压住，
        // 因此先保证十倍频程（20/100/1000/10000），其余按剩余空间补。
        float textY = plot.bottom + Ui.dp(getContext(), 14f);
        float gap = Ui.dp(getContext(), 4f);
        float lastRight = -1e9f;
        int[] order = {0, 2, 5, 8, 1, 3, 4, 6, 7, 9};
        for (int k = 0; k < order.length; k++) {
            int i = order[k];
            float x = xOf(TICKS[i]);
            float w = pText.measureText(TICK_LABELS[i]);
            float left = x - w / 2f;
            if (left > lastRight + gap) {
                canvas.drawText(TICK_LABELS[i], left, textY, pText);
                lastRight = x + w / 2f;
            }
        }
        for (int i = 0; i < DB_TICKS.length; i++) {
            float y = yOf(DB_TICKS[i]) + pText.getTextSize() / 3f;
            float w = pText.measureText(DB_LABELS[i]);
            canvas.drawText(DB_LABELS[i], plot.left - w - Ui.dp(getContext(), 4f), y, pText);
        }
        canvas.drawText("Hz", plot.right - pText.measureText("Hz"),
                plot.top - Ui.dp(getContext(), 1f), pText);
    }

    private void drawRegions(Canvas canvas) {
        // 低频参考区与高频参考区：斜纹 + 半透明底
        if (lowRefHz > F_MIN) {
            drawHatched(canvas, plot.left, xOf(lowRefHz));
        }
        if (maxFreq < F_MAX) {
            drawHatched(canvas, xOf(maxFreq), plot.right);
        }
        for (int i = 0; i < limited.size(); i++) {
            double[] b = limited.get(i);
            tmp.set(xOf(b[0]), plot.top, xOf(b[1]), plot.bottom);
            canvas.drawRect(tmp, pLimited);
        }
        for (int i = 0; i < nulls.size(); i++) {
            double[] b = nulls.get(i);
            tmp.set(xOf(b[0]), plot.top, xOf(b[1]), plot.bottom);
            canvas.drawRect(tmp, pNull);
        }
        if (usableHi > usableLo) {
            float y = plot.bottom - Ui.dp(getContext(), 3f);
            canvas.drawLine(xOf(usableLo), y, xOf(usableHi), y, pUsable);
        }
    }

    private void drawHatched(Canvas canvas, float x0, float x1) {
        if (x1 <= x0) {
            return;
        }
        tmp.set(x0, plot.top, x1, plot.bottom);
        canvas.drawRect(tmp, pRef);
        int save = canvas.save();
        canvas.clipRect(tmp);
        float step = Ui.dp(getContext(), 8f);
        float h = plot.height();
        for (float x = x0 - h; x < x1 + step; x += step) {
            canvas.drawLine(x, plot.bottom, x + h, plot.top, pGridMajor);
        }
        canvas.restoreToCount(save);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (freq.length < 2) {
            return super.onTouchEvent(event);
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
            updateCursor(event.getX());
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            performClick();
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private void updateCursor(float x) {
        if (x < plot.left || x > plot.right) {
            return;
        }
        double t = (x - plot.left) / plot.width();
        double f = Math.exp(Math.log(F_MIN) + t * (Math.log(F_MAX) - Math.log(F_MIN)));
        int idx = 0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < freq.length; i++) {
            double d = Math.abs(Math.log(freq[i]) - Math.log(f));
            if (d < best) {
                best = d;
                idx = i;
            }
        }
        cursorIdx = idx;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "%.1f Hz", freq[idx]));
        if (idx < measured.length) {
            sb.append("  实测 ").append(String.format(Locale.US, "%+.2f", measured[idx]));
        }
        if (idx < target.length) {
            sb.append("  目标 ").append(String.format(Locale.US, "%+.2f", target[idx]));
        }
        if (idx < predicted.length) {
            sb.append("  预测 ").append(String.format(Locale.US, "%+.2f", predicted[idx]));
        }
        if (idx < measured.length && idx < target.length) {
            sb.append("  Δ ").append(String.format(Locale.US, "%+.2f", target[idx] - measured[idx]));
        }
        readout = sb.toString();
        if (listener != null) {
            listener.onCursor(readout);
        }
        invalidate();
    }
}
