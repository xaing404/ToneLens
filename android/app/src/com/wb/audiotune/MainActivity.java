package com.wb.audiotune;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.widget.TextView;

import com.wb.audiotune.ui.MainUi;

import java.io.File;

/**
 * 入口有两条路径，互不干扰：
 *
 * <ul>
 *   <li><b>探针模式</b>（intent 带 {@code mode} extra）：无 UI，由 adb 驱动，行为与验收时
 *       完全一致——写 {@code rec_<tag>.pcm} / {@code meta_<tag>.json} / {@code done_<tag>.json}，
 *       供 {@code deployment/run_take.py} 轮询与拉取。</li>
 *   <li><b>界面模式</b>（从桌面启动，不带 extra）：进入 {@link MainUi}。</li>
 * </ul>
 *
 * <p>两条路径共用 {@link SessionRunner}，因此界面量出来的 take 与脚本量出来的 take
 * 是同一套文件、同一套口径。
 */
public class MainActivity extends Activity {

    private static final String TAG = "AudioTune";
    private static final int REQ_MIC = 1001;

    private TextView statusView;
    private boolean started = false;
    private MainUi ui;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Intent it = getIntent();
        if (it != null && it.hasExtra("mode")) {
            setupProbe();
        } else {
            ui = new MainUi(this);
            ui.start(savedInstanceState);
        }
    }

    // ------------------------------------------------------------------ 探针模式

    private void setupProbe() {
        // 探针模式固定竖屏：与验收时姿态一致，避免旋转重建打断正在写盘的采集线程
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        statusView = new TextView(this);
        statusView.setTextSize(14f);
        statusView.setPadding(40, 80, 40, 40);
        setContentView(statusView);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusView.setText("requesting RECORD_AUDIO ...");
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startWork();
    }

    private void startWork() {
        if (started) {
            return;
        }
        started = true;
        final Intent intent = getIntent();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    String mode = SessionRunner.safe(intent.getStringExtra("mode"), "measure");
                    String signal = SessionRunner.safe(intent.getStringExtra("signal"), "sweep_full");
                    String tag = SessionRunner.safe(intent.getStringExtra("tag"),
                            "run" + System.currentTimeMillis() / 1000);
                    String eqJson = intent.getStringExtra("eq");
                    int loops = 1;
                    try {
                        loops = Integer.parseInt(SessionRunner.safe(intent.getStringExtra("loops"), "1"));
                    } catch (Exception ignored) {
                        // 非法 loops 退回 1，与原实现一致
                    }
                    int volume = intent.getIntExtra("volume", -1);
                    SessionRunner.Result r = SessionRunner.run(getApplicationContext(), mode,
                            signal, tag, eqJson, volume, loops);
                    msg = r.message;
                } catch (Throwable t) {
                    msg = "ERROR " + Log.getStackTraceString(t);
                    Log.e(TAG, msg);
                }
                final String out = msg;
                Log.i(TAG, out);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        statusView.setText(out);
                    }
                });
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                    // 等待 200 ms 只为让控制端看到状态文本
                }
                finish();
            }
        }, "work").start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (ui != null) {
            ui.onPermissionResult(requestCode, grantResults);
            return;
        }
        if (requestCode == REQ_MIC) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startWork();
            } else {
                try {
                    File dir = getExternalFilesDir(null);
                    String tag = SessionRunner.safe(getIntent().getStringExtra("tag"), "perm");
                    SessionRunner.write(new File(dir, "done_" + tag + ".json"),
                            "{\"status\":\"permission_denied\"}");
                } catch (Exception ignored) {
                    // 写不出标记不影响 finish：控制端会因超时失败，而不是拿到错误结论
                }
                statusView.setText("RECORD_AUDIO denied");
                finish();
            }
        }
    }

    // ------------------------------------------------------------------ 界面模式

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (ui != null) {
            ui.saveState(outState);
        }
    }
}
