package com.dsh.padkeymap;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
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
 * 内置 WebView 浏览器 —— 最后一层绕过方案。
 *
 * 为什么需要它：Android 的 PhoneWindowManager 会吞掉 KEYCODE_META_LEFT/RIGHT，
 * 而 IME 的 InputConnection 通道又要求页面有可编辑焦点（键盘测试页通常没有）。
 *
 * 这里我们直接调用 WebView.dispatchKeyEvent()，把 KeyEvent 塞进 View 树，
 * 完全不经过 InputDispatcher / PhoneWindowManager，也不需要任何编辑器。
 */
public class WebViewActivity extends Activity {
    public static final String TAG = "PadKeyMap";
    private static WebViewActivity sInstance;
    public static WebViewActivity get() { return sInstance; }

    private volatile boolean foreground = false;
    private WebView web;
    private EditText urlBar;
    private TextView hint;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sInstance = this;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        urlBar = new EditText(this);
        urlBar.setText("https://www.keyboardtest.cn/");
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
        // 关键：伪装成桌面 Chrome，否则站点按 UA 返回移动端门户页
        ws.setUserAgentString("Mozilla/5.0 (Linux; Android 13; Lenovo TB-J716F) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0.6099.230 Safari/537.36");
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
        // 通知引擎：WebView 已激活，所有映射键改走直投
        ui.postDelayed(this::refreshMaps, 1500);
        String u = null;
        if (getIntent() != null && getIntent().getData() != null) {
            String d = getIntent().getData().toString();
            int i = d.indexOf("url=");
            if (i >= 0) u = android.net.Uri.decode(d.substring(i + 4));
        }
        if (u != null && !u.isEmpty()) { urlBar.setText(u); load(u); }
        else load(urlBar.getText().toString());
    }

    private void load(String u) {
        if (u == null || u.isEmpty()) return;
        if (!u.startsWith("http")) u = "https://" + u;
        web.loadUrl(u);
        KeyLog.add("【WebView】加载 " + u);
    }

    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    private void refreshMaps() {
        UinputInjector inj = UinputInjector.get(this);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(this));
    }

    @Override
    protected void onDestroy() {
        sInstance = null;
        UinputInjector inj = UinputInjector.get(this);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(this));   // 恢复 uinput 模式
        super.onDestroy();
    }

    /** 只有真正在前台时才接管按键（后台时让 uinput/IME 通道工作） */
    public boolean isReady() { return web != null && foreground; }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        refreshMaps();
    }

    @Override protected void onPause() {
        foreground = false;
        refreshMaps();
        super.onPause();
    }

    /** 在页面里安装按键探针（JS 层直接记录 keydown/keyup） */
    public void installProbe() {
        if (web == null) return;
        String js = "(function(){window.__pk=[];"
            + "var f=function(e){window.__pk.push(e.type+' key='+e.key+' code='+e.code+' keyCode='+e.keyCode+' meta='+e.metaKey+' ctrl='+e.ctrlKey+' alt='+e.altKey);"
            + "if(window.__pk.length>40)window.__pk.shift();};"
            + "document.addEventListener('keydown',f,true);"
            + "document.addEventListener('keyup',f,true);"
            + "return 'probe installed';})()";
        web.evaluateJavascript(js, v -> {
            Log.i(TAG, "probe install -> " + v);
            KeyLog.add("【探针】安装结果 " + v);
        });
    }

    /** 执行任意 JS 并回读结果（调试用） */
    public void evalJs(String js) {
        if (web == null || js == null) return;
        web.evaluateJavascript(js, v -> {
            Log.i(TAG, "evalJs -> " + v);
            KeyLog.add("【JS】" + v);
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

    /** 把按键直接塞进 WebView（不经过系统输入栈）。scanCode 用 evdev 码，Chrome 靠它算 event.code */
    public void sendKeyRaw(int androidKeyCode, int scanCode, boolean down) {
        if (web == null) return;
        long t = SystemClock.uptimeMillis();
        int action = down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        KeyEvent ev = new KeyEvent(t, t, action, androidKeyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, scanCode, 0);
        final boolean ok = web.dispatchKeyEvent(ev);
        runOnUiThread(() -> hint.setText("已发送 " + KeyEvent.keyCodeToString(androidKeyCode)
                + (down ? " DOWN" : " UP") + "  结果=" + ok));
        Log.i(TAG, "WebView send " + androidKeyCode + " down=" + down + " ok=" + ok);
    }
}
