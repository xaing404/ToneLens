package com.wb.audiotune.data;

import android.content.Context;
import android.util.Log;

import com.wb.audiotune.model.EqPlan;
import com.wb.audiotune.model.SessionMeta;
import com.wb.audiotune.model.SessionResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 会话与资产的落盘读写。
 *
 * <p>目录固定为 {@code getExternalFilesDir(null)}，与探针模式写出的
 * {@code rec_<tag>.pcm} / {@code meta_<tag>.json} / {@code done_<tag>.json} 同目录，
 * 这样控制端 {@code deployment/run_take.py} 的拉取路径不用改，界面与自动化共用一份数据。
 *
 * <p>分析结果（{@code <tag>_result.json}）与预设方案（{@code eq_<style>.json}）
 * 由控制端生成后推回本目录；端侧不重算反卷积与 PEQ 拟合。
 */
public final class SessionStore {

    private static final String TAG = "AudioTune";

    /** 一个 take 在磁盘上的可见部分。 */
    public static final class Entry {
        public String tag;
        public boolean hasResult;
        public boolean hasMeta;
        public long mtime;

        public String label() {
            return tag;
        }
    }

    /** assets/tones/meta.json 里的一条测试音记录。 */
    public static final class Tone {
        public String name;
        public String type;
        public double durationS;
        public double peakDbfs;
        public double f1;
        public double f2;
        public int count;
    }

    private final Context ctx;
    private final File dir;

    public SessionStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        File d = this.ctx.getExternalFilesDir(null);
        if (d == null) {
            d = this.ctx.getFilesDir();
        }
        if (!d.exists()) {
            // mkdirs 失败不致命：后续写入会给出更明确的异常
            d.mkdirs();
        }
        this.dir = d;
    }

    public File dir() {
        return dir;
    }

    public File exportDir() {
        File e = new File(dir, "export");
        if (!e.exists()) {
            e.mkdirs();
        }
        return e;
    }

    public File file(String name) {
        return new File(dir, name);
    }

    /** 扫描目录，合并 result 与 meta 两类文件，按修改时间倒序。 */
    public List<Entry> list() {
        List<Entry> out = new ArrayList<Entry>();
        File[] files = dir.listFiles();
        if (files == null) {
            return out;
        }
        for (File f : files) {
            String n = f.getName();
            String tag = null;
            boolean isResult = false;
            if (n.endsWith("_result.json")) {
                tag = n.substring(0, n.length() - "_result.json".length());
                isResult = true;
            } else if (n.startsWith("meta_") && n.endsWith(".json")) {
                tag = n.substring("meta_".length(), n.length() - ".json".length());
            }
            if (tag == null || tag.isEmpty()) {
                continue;
            }
            Entry e = find(out, tag);
            if (e == null) {
                e = new Entry();
                e.tag = tag;
                out.add(e);
            }
            if (isResult) {
                e.hasResult = true;
            } else {
                e.hasMeta = true;
            }
            e.mtime = Math.max(e.mtime, f.lastModified());
        }
        Collections.sort(out, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return a.mtime < b.mtime ? 1 : (a.mtime > b.mtime ? -1 : 0);
            }
        });
        return out;
    }

    private static Entry find(List<Entry> list, String tag) {
        for (Entry e : list) {
            if (e.tag.equals(tag)) {
                return e;
            }
        }
        return null;
    }

    public boolean hasResult(String tag) {
        return file(tag + "_result.json").exists();
    }

    public SessionResult loadResult(String tag) {
        File f = file(tag + "_result.json");
        if (!f.exists()) {
            return null;
        }
        try {
            return SessionResult.fromJson(readJson(f), tag, f.lastModified());
        } catch (Exception e) {
            Log.w(TAG, "bad result json: " + f, e);
            return null;
        }
    }

    public SessionMeta loadMeta(String tag) {
        File f = file("meta_" + tag + ".json");
        if (!f.exists()) {
            return null;
        }
        try {
            return SessionMeta.fromJson(readJson(f), tag);
        } catch (Exception e) {
            Log.w(TAG, "bad meta json: " + f, e);
            return null;
        }
    }

    /** 读取控制端生成的 {@code eq_<style>.json}；不存在返回 null。 */
    public EqPlan loadPlanForStyle(String style) {
        File f = file("eq_" + style + ".json");
        if (!f.exists()) {
            return null;
        }
        try {
            return EqPlan.fromJson(readJson(f));
        } catch (Exception e) {
            Log.w(TAG, "bad eq json: " + f, e);
            return null;
        }
    }

    public boolean hasPlanForStyle(String style) {
        return file("eq_" + style + ".json").exists();
    }

    /** 目录里已有的预设方案 id，用于在预设卡片上标出"可载入"。 */
    public List<String> availablePlanStyles() {
        List<String> out = new ArrayList<String>();
        File[] files = dir.listFiles();
        if (files == null) {
            return out;
        }
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith("eq_") && n.endsWith(".json")) {
                out.add(n.substring("eq_".length(), n.length() - ".json".length()));
            }
        }
        return out;
    }

    public List<Tone> tones() {
        List<Tone> out = new ArrayList<Tone>();
        try {
            InputStream in = ctx.getAssets().open("tones/meta.json");
            try {
                JSONObject o = new JSONObject(readAll(in));
                JSONArray arr = o.optJSONArray("assets");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject a = arr.optJSONObject(i);
                        if (a == null) {
                            continue;
                        }
                        Tone t = new Tone();
                        String fileName = a.optString("file", "");
                        t.name = fileName.endsWith(".wav")
                                ? fileName.substring(0, fileName.length() - 4) : fileName;
                        t.type = a.optString("type", "");
                        t.durationS = a.optDouble("duration_s", 0);
                        t.peakDbfs = a.optDouble("peak_dbfs", 0);
                        t.f1 = a.optDouble("f1", 0);
                        t.f2 = a.optDouble("f2", 0);
                        t.count = a.optInt("count", 0);
                        out.add(t);
                    }
                }
            } finally {
                in.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot read tones/meta.json", e);
        }
        return out;
    }

    public File writeText(File target, String content) throws Exception {
        FileOutputStream fos = new FileOutputStream(target);
        try {
            fos.write(content.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
        return target;
    }

    public File writeBytes(File target, byte[] content) throws Exception {
        FileOutputStream fos = new FileOutputStream(target);
        try {
            fos.write(content);
        } finally {
            fos.close();
        }
        return target;
    }

    public JSONObject readJson(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            return new JSONObject(readAll(in));
        } finally {
            in.close();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }
}
