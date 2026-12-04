package com.wb.audiotune.data;

import com.wb.audiotune.model.Preset;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 7 套内置风格预设。
 *
 * <p>数值逐字抄自 {@code tools/analyze.py::TARGETS}（报告 §5.9 的表格是它的说明）。
 * 改动任何一项都必须同步 Python 侧，否则"界面上预览的目标曲线"和
 * "Python 实际拟合用的目标曲线"会不一致——那属于 AGENTS.md §10 的硬约束回归。
 */
public final class PresetRepo {

    private static final List<Preset> ALL;

    static {
        List<Preset> list = new ArrayList<Preset>();

        list.add(new Preset("flat", "均衡 / 平直",
                "参考级监听，尽量还原录音原貌；房间内高频略降以避免过亮。",
                "监听、古典、追求还原",
                "低频可能偏薄；小房间会显得干", 0.0)
                .add("highshelf", 9000.0, -1.0, 0.7));

        list.add(new Preset("harman_room", "房间均衡（Harman 风格）",
                "低频搁架抬升 + 高频缓降，符合多数人在客厅的听感偏好。",
                "客厅通用、流行 / 摇滚",
                "低频提升受房间模态影响，可能加重轰隆", -0.3)
                .add("lowshelf", 105.0, 5.0, 0.7)
                .add("peak", 1800.0, 1.0, 1.0)
                .add("highshelf", 8000.0, -2.0, 0.7));

        list.add(new Preset("bass_boost", "低音增强",
                "40–90 Hz 抬升，适合流行 / 电子 / 电影；对小音箱需配合高通保护。",
                "电子、嘻哈、电影",
                "小音箱易失真或触发保护；扰邻；模态区被放大", -0.2)
                .add("lowshelf", 80.0, 8.0, 0.7)
                .add("peak", 42.0, 3.0, 1.2)
                .add("highshelf", 10000.0, -1.0, 0.7));

        list.add(new Preset("vocal", "人声清晰",
                "削减 200–400 Hz 浑浊区，抬升 2–4 kHz 辅音区；适合播客 / 新闻 / 有声书。",
                "播客、新闻、有声书、会议",
                "低频薄；齿音可能变重；音乐场景不适用", 0.0)
                .add("peak", 260.0, -3.0, 1.0)
                .add("peak", 3200.0, 2.5, 1.2)
                .add("highshelf", 10000.0, 1.0, 0.7)
                .add("lowshelf", 70.0, -2.0, 0.7));

        list.add(new Preset("cinema", "影院 / 大动态",
                "低频下潜 + 高频缓降（接近 X-curve），久听不刺耳，对白靠中频支撑。",
                "电影、剧集、游戏",
                "对白可能被低频掩蔽；需要功放余量", -0.4)
                .add("lowshelf", 55.0, 6.0, 0.7)
                .add("peak", 3500.0, 2.0, 1.0)
                .add("highshelf", 9000.0, -3.5, 0.7));

        list.add(new Preset("night", "夜间 / 小音量",
                "等响补偿：小音量下低频与高频听感损失最多，故两端抬升、中频略降。",
                "夜间、公寓、背景音乐",
                "大音量下会过亮；等响补偿只对小音量有效", 0.0)
                .add("lowshelf", 90.0, 5.0, 0.7)
                .add("peak", 900.0, -2.0, 0.8)
                .add("highshelf", 9000.0, 2.5, 0.7));

        list.add(new Preset("warm", "温暖 / 耐听",
                "削 3 kHz 齿音区、补 150–250 Hz 厚度；适合华语流行与长时间背景音乐。",
                "华语流行、长时间背景",
                "细节与空气感下降；录音本身偏暗时更闷", -0.1)
                .add("peak", 3000.0, -2.0, 0.9)
                .add("peak", 180.0, 2.0, 0.8)
                .add("highshelf", 11000.0, -1.5, 0.7));

        ALL = Collections.unmodifiableList(list);
    }

    private PresetRepo() {
    }

    public static List<Preset> all() {
        return ALL;
    }

    public static Preset byId(String id) {
        for (Preset p : ALL) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        return ALL.get(1);
    }

    public static String[] ids() {
        String[] out = new String[ALL.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = ALL.get(i).id;
        }
        return out;
    }
}
