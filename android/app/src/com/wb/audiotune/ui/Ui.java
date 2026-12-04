package com.wb.audiotune.ui;

import android.content.Context;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.wb.audiotune.R;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 界面层的小工具：单位格式化、键值行、徽标。单位一律进方法名，避免到处写错。 */
public final class Ui {

    public static final int LEVEL_INFO = 0;
    public static final int LEVEL_GOOD = 1;
    public static final int LEVEL_WARN = 2;
    public static final int LEVEL_BAD = 3;

    private Ui() {
    }

    public static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    public static int color(Context c, int res) {
        return c.getColor(res);
    }

    /** 频率一律用 Hz（AGENTS.md §8），不用 kHz，避免与 Python 侧口径不一致。 */
    public static String hz(double f) {
        if (f >= 1000.0) {
            return String.format(Locale.US, "%.0f Hz", f);
        }
        return String.format(Locale.US, "%.1f Hz", f);
    }

    /** 频段范围只在末尾写一次单位，避免窄屏上被折成两行。 */
    public static String hzRange(double lo, double hi) {
        String a = lo >= 1000.0 ? String.format(Locale.US, "%.0f", lo)
                : String.format(Locale.US, "%.1f", lo);
        String b = hi >= 1000.0 ? String.format(Locale.US, "%.0f", hi)
                : String.format(Locale.US, "%.1f", hi);
        return a + " – " + b + " Hz";
    }

    public static String db(double v) {
        return String.format(Locale.US, "%+.2f dB", v);
    }

    public static String db1(double v) {
        return String.format(Locale.US, "%+.1f dB", v);
    }

    public static String dbPlain(double v) {
        return String.format(Locale.US, "%.2f dB", v);
    }

    public static String pct(double v) {
        return String.format(Locale.US, "%.1f%%", v);
    }

    public static String seconds(double s) {
        return String.format(Locale.US, "%.2f s", s);
    }

    public static String kindLabel(Context c, String kind) {
        if ("lowshelf".equals(kind)) {
            return c.getString(R.string.eq_kind_lowshelf);
        }
        if ("highshelf".equals(kind)) {
            return c.getString(R.string.eq_kind_highshelf);
        }
        return c.getString(R.string.eq_kind_peak);
    }

    public static String confidenceLabel(String c) {
        if ("high".equals(c)) {
            return "高";
        }
        if ("low".equals(c)) {
            return "低";
        }
        return "中";
    }

    public static String time(long ts) {
        if (ts <= 0) {
            return "";
        }
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date(ts));
    }

    public static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_SHORT).show();
    }

    /** 键值行：标签与值按比例分列，窄屏自动换行不截断。 */
    public static View kv(LayoutInflater inf, ViewGroup parent, String label, String value) {
        View v = inf.inflate(R.layout.item_kv, parent, false);
        ((TextView) v.findViewById(R.id.kv_label)).setText(label);
        ((TextView) v.findViewById(R.id.kv_value)).setText(value);
        return v;
    }

    public static void addKv(LayoutInflater inf, ViewGroup parent, String label, String value) {
        parent.addView(kv(inf, parent, label, value));
    }

    public static TextView badge(Context c, String text, int level) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setSingleLine(true);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, c.getResources().getDimension(R.dimen.text_micro));
        t.setTextColor(color(c, R.color.text_primary));
        int bg;
        switch (level) {
            case LEVEL_GOOD:
                bg = R.drawable.bg_badge_good;
                break;
            case LEVEL_WARN:
                bg = R.drawable.bg_badge_warn;
                break;
            case LEVEL_BAD:
                bg = R.drawable.bg_badge_bad;
                break;
            default:
                bg = R.drawable.bg_badge_info;
                break;
        }
        t.setBackgroundResource(bg);
        int px = dp(c, 8f);
        t.setPadding(px, dp(c, 3f), px, dp(c, 3f));
        return t;
    }

    /**
     * 一组徽标，按可用宽度自动折行。
     *
     * <p>横向 LinearLayout 不会折行：徽标一多就会被挤出屏幕或被迫内部换行。
     * 这里把容器改成纵向，内部按"实测宽度 + 间距"装箱，一行放不下就开新行。
     */
    public static void setBadges(LinearLayout container, String[] texts, int[] levels) {
        container.setOrientation(LinearLayout.VERTICAL);
        container.removeAllViews();
        Context c = container.getContext();
        int avail = container.getWidth();
        if (avail <= 0) {
            avail = c.getResources().getDisplayMetrics().widthPixels - dp(c, 64f);
        }
        int gap = dp(c, 6f);
        LinearLayout row = null;
        int used = 0;
        for (int i = 0; i < texts.length; i++) {
            TextView t = badge(c, texts[i], levels[i]);
            t.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int w = t.getMeasuredWidth() + gap;
            if (row == null || used + w > avail) {
                row = new LinearLayout(c);
                row.setOrientation(LinearLayout.HORIZONTAL);
                container.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                used = 0;
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = gap;
            lp.bottomMargin = dp(c, 4f);
            row.addView(t, lp);
            used += w;
        }
    }

    public static int parseColor(String hex) {
        try {
            return Color.parseColor(hex);
        } catch (IllegalArgumentException e) {
            return Color.GRAY;
        }
    }
}
