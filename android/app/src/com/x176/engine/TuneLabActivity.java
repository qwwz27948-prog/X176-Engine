package com.x176.engine;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.x176.engine.eel.EelCallParser;
import com.x176.engine.eel.ParamSchema;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * X176 v4 深度调参台（oil5 预实现组件的 APK 内集成）。
 *
 * <p>定位：原生调参页负责把参数写回 EEL2 脚本并重编译；本页是它的“预演台”，
 * 用同一份 oil5 原型扩展为完整工程台（多补丁 / 快照 / Morph / 分析仪 / 诊断 / 命令面板），
 * 读取当前脚本的真实参数清单作为上下文，导出的 JSON / 系数头文件落系统下载目录。
 *
 * <p>不直接改写脚本：参数语义与写回仍由 {@link EelParams} 的原生链路负责，
 * 避免原型台和引擎两套模型互相污染。返回键退出。
 */
public class TuneLabActivity extends Activity {

    private static final int REQ_FILE = 9001;

    private WebView web;
    private FrameLayout rootView;
    private File scriptFile;
    private ValueCallback<Uri[]> fileCallback;

    private volatile boolean pumping;
    private Thread pumpThread;
    private final short[] pumpBuf = new short[4800];   // 50 ms 立体声 @48k
    private final long[] pumpCur = {0};

    @Override
    protected void onCreate(Bundle state) {
        Themes.apply(this);
        super.onCreate(state);
        scriptFile = scriptFromIntent(getIntent());
        FrameLayout root = new FrameLayout(this);
        rootView = root;
        root.setBackgroundColor(Color.parseColor("#f4eddc"));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#f4eddc"));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return !url.startsWith("file:///android_asset/");
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                android.util.Log.d("X176Web", m.message() + " @" + m.lineNumber());
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(Intent.createChooser(i, "选择 JSON"), REQ_FILE);
                    return true;
                } catch (Throwable t) {
                    fileCallback = null;
                    return false;
                }
            }
        });
        web.addJavascriptInterface(new Host(), "X176Host");

        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        applyPaperSystemBars(root);
        web.loadUrl("file:///android_asset/tune/index.html");
        if (getIntent() != null && getIntent().getBooleanExtra("engine", false)) {
            web.postDelayed(() -> web.evaluateJavascript(
                    "window.__openEngine&&window.__openEngine()", null), 1200);
        }
        startAudioPump();
        Toast.makeText(this, "深度调参台 · 实时引擎音频", Toast.LENGTH_SHORT).show();
    }

    /** 把引擎处理后的 PCM 以 50 ms 块推给页面（base64 → Int16Array）。 */
    private void startAudioPump() {
        if (pumpThread != null) return;
        AudioTap.setEnabled(true);
        pumping = true;
        pumpThread = new Thread(() -> {
            long pkts = 0;
            final java.nio.ByteBuffer bb = java.nio.ByteBuffer
                    .allocate(pumpBuf.length * 2)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            while (pumping) {
                int n = AudioTap.read(pumpBuf, pumpCur);
                if (n >= 2) {
                    pkts++;
                    if ((pkts % 20) == 1) {
                        android.util.Log.d("X176Audio", "push #" + pkts + " n=" + n
                                + " sr=" + AudioTap.SAMPLE_RATE);
                    }
                    bb.clear();
                    bb.asShortBuffer().put(pumpBuf, 0, n);
                    String b64 = android.util.Base64.encodeToString(
                            bb.array(), 0, n * 2, android.util.Base64.NO_WRAP);
                    final String js = "window.X176Bridge&&(X176Bridge.setSource('X176'),"
                            + "X176Bridge.pushPCMB64('" + b64 + "',"
                            + AudioTap.SAMPLE_RATE + "))";
                    runOnUiThread(() -> {
                        if (web != null && pumping) {
                            try {
                                web.evaluateJavascript(js, null);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "x176-audio-pump");
        pumpThread.start();
    }

    private void stopAudioPump() {
        pumping = false;
        Thread t = pumpThread;
        pumpThread = null;
        if (t != null) t.interrupt();
        AudioTap.setEnabled(false);
    }

    private File scriptFromIntent(Intent i) {
        if (i == null) return null;
        String p = i.getStringExtra("script");
        if (p == null || p.isEmpty()) return null;
        File f = new File(p);
        return f.exists() ? f : null;
    }

    /**
     * 竖屏：纸色系统栏；横屏：沉浸式隐藏状态栏/导航栏（边缘滑动可临时呼出）。
     * insets 同时合并刘海区域，避免挖孔遮挡内容。
     */
    private void applyPaperSystemBars(View root) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 28) {
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= 21) {
            w.setStatusBarColor(Color.parseColor("#f4eddc"));
            w.setNavigationBarColor(Color.parseColor("#f4eddc"));
        }
        if (Build.VERSION.SDK_INT >= 23) {
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            w.getDecorView().setSystemUiVisibility(flags);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                boolean land = getResources().getConfiguration().orientation
                        == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
                if (land) {
                    c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(
                            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
            root.setOnApplyWindowInsetsListener((v, ins) -> {
                android.graphics.Insets bars = ins.getInsets(WindowInsets.Type.systemBars());
                android.graphics.Insets cut = ins.getInsets(WindowInsets.Type.displayCutout());
                v.setPadding(Math.max(bars.left, cut.left),
                        Math.max(bars.top, cut.top),
                        Math.max(bars.right, cut.right),
                        Math.max(bars.bottom, cut.bottom));
                return ins;
            });
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        if (rootView != null) applyPaperSystemBars(rootView);
    }

    /** 给 HTML 读取当前脚本的真实参数清单（只读，不写回）。 */
    private final class Host {
        @JavascriptInterface
        public String scriptInfo() {
            JSONObject o = new JSONObject();
            try {
                String name = scriptFile == null ? "未挂载脚本" : scriptFile.getName();
                int dot = name.lastIndexOf('.');
                if (dot > 0) name = name.substring(0, dot);
                o.put("name", name);
                o.put("path", scriptFile == null ? "" : scriptFile.getAbsolutePath());
                o.put("schema", ParamSchema.VERSION);
                JSONArray arr = new JSONArray();
                if (scriptFile != null) {
                    ParamSchema sc = EelCallParser.parse(scriptFile);
                    arr = sc.flatParams();
                    o.put("calls", sc.calls.size());
                    o.put("editable", sc.editableCount());
                }
                o.put("params", arr);
            } catch (Throwable t) {
                try {
                    o.put("name", "读取失败");
                    o.put("error", String.valueOf(t));
                } catch (Throwable ignored) {
                }
            }
            return o.toString();
        }

        /** 完整结构：调用、参数槽、节点/总线清单、受管区块位置。 */
        @JavascriptInterface
        public String schema() {
            if (scriptFile == null) {
                return "{\"schema\":" + ParamSchema.VERSION + ",\"name\":\"未挂载脚本\",\"error\":\"no script\"}";
            }
            try {
                long t0 = System.currentTimeMillis();
                ParamSchema sc = EelCallParser.parse(scriptFile);
                JSONObject o = new JSONObject(sc.toJson());
                o.put("parseMs", System.currentTimeMillis() - t0);
                o.put("size", scriptFile.length());
                return o.toString();
            } catch (Throwable t) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("schema", ParamSchema.VERSION);
                    o.put("name", scriptFile.getName());
                    o.put("path", scriptFile.getAbsolutePath());
                    o.put("error", String.valueOf(t));
                    return o.toString();
                } catch (Throwable ignored) {
                    return "{\"schema\":" + ParamSchema.VERSION + ",\"error\":\"parse failed\"}";
                }
            }
        }

        /**
         * 提交写回。json = {"mode":"values"|"config", ...}：
         * values 只改数字槽；config 重写受管区（可增删模块）。
         */
        @JavascriptInterface
        public String applyEdits(final String json) {
            JSONObject o = new JSONObject();
            try {
                if (scriptFile == null) {
                    o.put("ok", false);
                    o.put("message", "未挂载脚本");
                    return o.toString();
                }
                boolean started = TuneSession.commitAsync(TuneLabActivity.this, scriptFile, json);
                o.put("ok", started);
                o.put("busy", true);
                o.put("message", started ? "已提交" : "已有写回任务在跑");
            } catch (Throwable t) {
                try {
                    o.put("ok", false);
                    o.put("message", "提交失败：" + t);
                } catch (Throwable ignored) {
                }
            }
            return o.toString();
        }

        /** 轮询写回/编译状态：{busy, ok, message, file}。 */
        @JavascriptInterface
        public String commitState() {
            return TuneSession.stateJson();
        }

        /** 横竖屏切换：页面顶栏的全屏按钮调用。 */
        @JavascriptInterface
        public void toggleFullscreen() {
            runOnUiThread(() -> {
                boolean land = getResources().getConfiguration().orientation
                        == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
                setRequestedOrientation(land
                        ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            });
        }

        /** 实时音频旁路状态：页面据此显示 LIVE / 等待引擎。 */
        @JavascriptInterface
        public String audioState() {
            try {
                JSONObject o = new JSONObject();
                o.put("enabled", AudioTap.enabled());
                o.put("sampleRate", AudioTap.SAMPLE_RATE);
                o.put("pumping", pumping);
                return o.toString();
            } catch (Throwable t) {
                return "{\"enabled\":false}";
            }
        }

        /** 把原型台导出的 JSON / .h 落进系统下载目录，返回给 WebView 自己 toast。 */
        @JavascriptInterface
        public void saveJson(final String rawName, final String text) {
            String name = rawName == null ? "x176_export.txt" : rawName;
            name = name.replaceAll("[^A-Za-z0-9._-]", "_");
            if (name.isEmpty()) name = "x176_export.txt";
            final String fn = name;
            runOnUiThread(() -> {
                String r = DownloadsIo.save(TuneLabActivity.this, fn, text == null ? "" : text);
                if (r.startsWith("需要 Android 10+")) {
                    try {
                        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                        if (dir == null) dir = getFilesDir();
                        if (!dir.exists()) dir.mkdirs();
                        File f = new File(dir, fn);
                        try (FileOutputStream os = new FileOutputStream(f)) {
                            os.write((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
                        }
                        r = "已保存到 " + f.getAbsolutePath();
                    } catch (Throwable t) {
                        r = "保存失败：" + t;
                    }
                }
                Toast.makeText(TuneLabActivity.this, r, Toast.LENGTH_SHORT).show();
            });
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCallback != null) {
            Uri[] out = null;
            if (res == RESULT_OK && data != null && data.getData() != null) {
                out = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(out);
            fileCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        stopAudioPump();
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
        startAudioPump();
    }

    @Override
    protected void onDestroy() {
        stopAudioPump();
        if (web != null) {
            try {
                web.removeJavascriptInterface("X176Host");
                web.stopLoading();
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }
}
