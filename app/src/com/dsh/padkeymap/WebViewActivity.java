package com.dsh.padkeymap;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 内置 WebView 浏览器 —— 网页键盘检测专用。
 *
 * <p>为什么必须用它：Chrome 等第三方浏览器拿不到 Win 键 ——
 * Android 的 {@code PhoneWindowManager.interceptKeyBeforeDispatching()} 会在
 * App 之前吞掉 {@code KEYCODE_META_LEFT/RIGHT}，而 IME 的 {@code InputConnection}
 * 通道又要求页面有可编辑焦点（键盘测试页通常没有）。
 *
 * <p>这里直接调用 {@code WebView.dispatchKeyEvent()}，把 KeyEvent 塞进 View 树，
 * 完全不经过 InputDispatcher / PhoneWindowManager，也不需要任何编辑器。
 *
 * <p>只在 {@link #foreground} 为 true 时接管按键，退到后台就让位给 IME / uinput 通道。
 *
 * <p>启动方式：{@code adb shell am start -a android.intent.action.VIEW -d "pkweb://open?url=URL"}
 */
public class WebViewActivity extends Activity {

    public static final String TAG = "PadKeyMap";

    private static final String DEFAULT_URL = "https://www.keyboardtest.cn/";
    /** 伪装成桌面 Chrome —— 否则站点按 UA 返回移动端门户页 */
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Linux; Android 13; Lenovo TB-J716F) AppleWebKit/537.36 "
          + "(KHTML, like Gecko) Chrome/120.0.6099.230 Safari/537.36";

    private static WebViewActivity sInstance;

    public static WebViewActivity get() { return sInstance; }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean foreground = false;
    private WebView web;
    private EditText urlBar;
    private TextView hint;

    // ==================== 生命周期 ====================

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sInstance = this;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // 地址栏
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        urlBar = new EditText(this);
        urlBar.setText(DEFAULT_URL);
        urlBar.setTextSize(13);
        Button go = new Button(this);
        go.setText("打开");
        go.setOnClickListener(v -> load(urlBar.getText().toString()));
        bar.addView(urlBar, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(go);
        root.addView(bar);

        hint = new TextView(this);
        hint.setTextSize(12);
        hint.setTextColor(Color.rgb(0, 120, 60));
        hint.setText("等待按键…（此页直接把 KeyEvent 喂给 WebView，绕过系统吞 Meta）");
        root.addView(hint);

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setUserAgentString(DESKTOP_UA);
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        // 等引擎就绪后再通知它切通道
        ui.postDelayed(this::refreshMaps, 1500);

        String url = urlFromIntent();
        if (url != null && !url.isEmpty()) {
            urlBar.setText(url);
            load(url);
        } else {
            load(urlBar.getText().toString());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        refreshMaps();
    }

    @Override
    protected void onPause() {
        foreground = false;
        refreshMaps();   // 让引擎恢复 IME / uinput 通道
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        sInstance = null;
        refreshMaps();
        super.onDestroy();
    }

    // ==================== 对引擎暴露 ====================

    /** 只有真正在前台时才接管按键（后台时让 uinput / IME 通道工作） */
    public boolean isReady() { return web != null && foreground; }

    /**
     * 把按键直接塞进 WebView，不经过系统输入栈。
     *
     * @param androidKeyCode Android keycode —— 决定 {@code event.key}
     * @param scanCode       evdev 码 —— Chrome 靠它算 {@code event.code}（如 MetaLeft）
     */
    public void sendKeyRaw(int androidKeyCode, int scanCode, boolean down) {
        if (web == null) return;
        long t = SystemClock.uptimeMillis();
        int action = down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        KeyEvent ev = new KeyEvent(t, t, action, androidKeyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, scanCode, 0);
        final boolean handled = web.dispatchKeyEvent(ev);
        runOnUiThread(() -> hint.setText("已发送 " + KeyEvent.keyCodeToString(androidKeyCode)
                + (down ? " DOWN" : " UP") + "  结果=" + handled));
        Log.i(TAG, "WebView send " + androidKeyCode + " down=" + down + " ok=" + handled);
    }

    // ==================== 调试桥（adb 广播触发） ====================

    /** 在页面里装按键探针：从 JS 层直接记录 keydown/keyup，比截图可靠 */
    public void installProbe() {
        if (web == null) return;
        String js = "(function(){window.__pk=[];"
            + "var f=function(e){window.__pk.push(e.type+' key='+e.key+' code='+e.code"
            + "+' keyCode='+e.keyCode+' meta='+e.metaKey+' ctrl='+e.ctrlKey+' alt='+e.altKey);"
            + "if(window.__pk.length>40)window.__pk.shift();};"
            + "document.addEventListener('keydown',f,true);"
            + "document.addEventListener('keyup',f,true);"
            + "return 'probe installed';})()";
        web.evaluateJavascript(js, v -> {
            Log.i(TAG, "probe install -> " + v);
            KeyLog.add("【探针】安装结果 " + v);
        });
    }

    /** 读回探针记录 */
    public void readProbe() {
        if (web == null) return;
        web.evaluateJavascript("(window.__pk?window.__pk.join(' || '):'NO PROBE')", v -> {
            Log.i(TAG, "probe read -> " + v);
            KeyLog.add("【探针结果】" + v);
        });
    }

    /** 执行任意 JS 并回读结果（排查页面行为用） */
    public void evalJs(String js) {
        if (web == null || js == null) return;
        web.evaluateJavascript(js, v -> {
            Log.i(TAG, "evalJs -> " + v);
            KeyLog.add("【JS】" + v);
        });
    }

    // ==================== 内部 ====================

    private void load(String u) {
        if (u == null || u.isEmpty()) return;
        if (!u.startsWith("http")) u = "https://" + u;
        web.loadUrl(u);
        KeyLog.add("【WebView】加载 " + u);
    }

    /** 从 {@code pkweb://open?url=...} 里取出目标地址 */
    private String urlFromIntent() {
        if (getIntent() == null || getIntent().getData() == null) return null;
        String data = getIntent().getData().toString();
        int i = data.indexOf("url=");
        return i >= 0 ? Uri.decode(data.substring(i + 4)) : null;
    }

    /** 重放映射表 —— WebView 前台与否会改变引擎的分流方式 */
    private void refreshMaps() {
        UinputInjector inj = UinputInjector.get(this);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(this));
    }
}
