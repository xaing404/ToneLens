package com.wb.audiotune.audio;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * 环境噪声与路由探测。
 *
 * <p>与 {@code AudioEngine} 使用<b>同一条</b>录音源回退链
 * （UNPROCESSED → VOICE_RECOGNITION → MIC），否则"环境检查"与"正式测量"
 * 走的可能是两条不同的处理链，噪声底数字就不可比。
 *
 * <p>这里刻意不复用 {@code AudioEngine.measure()}：那条路径会同时播放测试音，
 * 而环境检查必须只录不播。回退链是重复的，但换来的是"已验收的测量路径一行不改"。
 */
public final class MicProbe {

    private static final String TAG = "AudioTune";
    public static final int FS = 48000;

    /** 一次背景噪声采集的结论。 */
    public static final class Ambient {
        public boolean ok;
        public String error = "";
        public String source = "?";
        public int frames;
        public double rmsDbfs;
        public double peakDbfs;
        public boolean clipped;
    }

    /** 一个音频路由（输出或输入）。 */
    public static final class Route {
        public int type;
        public String typeName = "";
        public String productName = "";
        public boolean bluetooth;
        public boolean wired;
        public boolean builtin;
        /** 是否值得展示：系统会枚举出大量虚拟/远端设备（remote submix 等），与测量无关。 */
        public boolean relevant;
    }

    private MicProbe() {
    }

    /**
     * 只录不播，采集 durationMs 毫秒的背景噪声。
     *
     * @return 采集失败时 {@link Ambient#ok} 为 false，原因写在 {@link Ambient#error}
     */
    public static Ambient ambient(Context ctx, int durationMs) {
        Ambient out = new Ambient();
        int minBuf = AudioRecord.getMinBufferSize(FS,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        int bufBytes = Math.max(minBuf * 4, FS / 2 * 4);

        int[] sources = {
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        String[] names = {"UNPROCESSED", "VOICE_RECOGNITION", "MIC"};

        AudioRecord rec = null;
        for (int i = 0; i < sources.length; i++) {
            AudioRecord r = null;
            try {
                r = new AudioRecord.Builder()
                        .setAudioSource(sources[i])
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                .setSampleRate(FS)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .build())
                        .setBufferSizeInBytes(bufBytes)
                        .build();
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    r.release();
                    continue;
                }
                r.startRecording();
                if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    r.release();
                    continue;
                }
                rec = r;
                out.source = names[i];
                break;
            } catch (Throwable t) {
                Log.w(TAG, "ambient source " + names[i] + " failed: " + t);
                if (r != null) {
                    try {
                        r.release();
                    } catch (Throwable ignored) {
                        // 释放失败不影响后续回退
                    }
                }
            }
        }
        if (rec == null) {
            out.error = "没有可用的 AudioRecord（麦克风被占用或权限未授予）";
            return out;
        }

        int total = (int) (FS * (durationMs / 1000.0));
        float[] buf = new float[4096];
        double sumSq = 0.0;
        float peak = 0f;
        boolean clipped = false;
        int written = 0;
        try {
            while (written < total) {
                int want = Math.min(buf.length, total - written);
                int n = rec.read(buf, 0, want, AudioRecord.READ_BLOCKING);
                if (n <= 0) {
                    break;
                }
                for (int i = 0; i < n; i++) {
                    float v = buf[i];
                    sumSq += v * (double) v;
                    float a = Math.abs(v);
                    if (a > peak) {
                        peak = a;
                    }
                    if (a >= 0.999f) {
                        clipped = true;
                    }
                }
                written += n;
            }
        } catch (Throwable t) {
            out.error = "采集失败：" + t;
            Log.w(TAG, "ambient read failed", t);
        } finally {
            try {
                rec.stop();
            } catch (Throwable ignored) {
                // 停止失败不影响释放
            }
            rec.release();
        }

        out.frames = written;
        if (written > 0) {
            double rms = Math.sqrt(sumSq / written);
            out.rmsDbfs = 20.0 * Math.log10(Math.max(rms, 1e-9));
            out.peakDbfs = 20.0 * Math.log10(Math.max(peak, 1e-9));
            out.clipped = clipped;
            out.ok = true;
        } else if (out.error.isEmpty()) {
            out.error = "没有采到任何采样";
        }
        return out;
    }

    public static List<Route> outputs(Context ctx) {
        return devices(ctx, AudioManager.GET_DEVICES_OUTPUTS);
    }

    public static List<Route> inputs(Context ctx) {
        return devices(ctx, AudioManager.GET_DEVICES_INPUTS);
    }

    private static List<Route> devices(Context ctx, int flags) {
        List<Route> out = new ArrayList<Route>();
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return out;
        }
        AudioDeviceInfo[] infos;
        try {
            infos = am.getDevices(flags);
        } catch (Throwable t) {
            Log.w(TAG, "getDevices failed", t);
            return out;
        }
        if (infos == null) {
            return out;
        }
        for (AudioDeviceInfo info : infos) {
            Route r = new Route();
            r.type = info.getType();
            r.typeName = typeName(r.type);
            CharSequence pn = info.getProductName();
            r.productName = pn == null ? "" : pn.toString();
            r.bluetooth = r.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || r.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || r.type == AudioDeviceInfo.TYPE_BLE_HEADSET;
            r.wired = r.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || r.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || r.type == AudioDeviceInfo.TYPE_USB_DEVICE
                    || r.type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
            r.builtin = r.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    || r.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    || r.type == AudioDeviceInfo.TYPE_BUILTIN_MIC;
            r.relevant = relevant(r.type, flags == AudioManager.GET_DEVICES_OUTPUTS);
            out.add(r);
        }
        return out;
    }

    /** 机型差异走系统常量，不在代码里硬编码型号（AGENTS.md §8）。 */
    public static String typeName(int type) {        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                return "内置扬声器";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
                return "听筒";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                return "内置麦克风";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return "有线耳机（带麦）";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                return "有线耳机";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                return "蓝牙 A2DP";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return "蓝牙 SCO";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
                return "USB 音频";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return "USB 配件";
            case AudioDeviceInfo.TYPE_HDMI:
                return "HDMI";
            case AudioDeviceInfo.TYPE_TELEPHONY:
                return "通话链路";
            case AudioDeviceInfo.TYPE_AUX_LINE:
                return "AUX";
            default:
                return "类型 " + type;
        }
    }

    /**
     * 只有"真的会被用来放/录测试音"的路由才算相关。
     *
     * <p>{@code getDevices()} 会把 remote submix、虚拟声卡等一并枚举出来，
     * 直接全量展示既噪音又误导；这里按类型白名单过滤，不依赖机型。
     */
    private static boolean relevant(int type, boolean output) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_AUX_LINE:
                return true;
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                return !output;
            default:
                return false;
        }
    }
}
