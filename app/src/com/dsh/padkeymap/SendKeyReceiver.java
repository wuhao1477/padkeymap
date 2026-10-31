package com.dsh.padkeymap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * adb 广播入口 —— 全部用于调试与免开界面的远程操作。
 *
 * <p><b>注意</b>：这些 action 名必须与 {@code AndroidManifest.xml} 里注册的一致
 * （manifest 不能引用 Java 常量，两边要手工同步）。
 *
 * <pre>
 * # 切换预设（0=macOS 1=Windows）
 * adb shell am broadcast -a com.dsh.padkeymap.SET_MODE --ei mode 0 -f 0x01000000
 *
 * # 切换 Meta 通道（0=自动 1=IME 2=uinput 3=两条都发）
 * adb shell am broadcast -a com.dsh.padkeymap.SET_CHANNEL --ei ch 3 -f 0x01000000
 *
 * # 给引擎发原始命令（A/G/M/X/S/K/B/I/P/L/T/Z/D/U/C/Q…）
 * adb shell am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "Z 240 c0390" -f 0x01000000
 *
 * # 内置浏览器 JS 探针
 * adb shell am broadcast -a com.dsh.padkeymap.WV_PROBE -f 0x01000000
 * adb shell am broadcast -a com.dsh.padkeymap.WV_READ  -f 0x01000000
 * adb shell am broadcast -a com.dsh.padkeymap.WV_EVAL --es js "document.title" -f 0x01000000
 *
 * # 直接让 IME 发键（key=Android keycode，main 可选=组合主键）
 * adb shell am broadcast -a com.dsh.padkeymap.SEND_KEY --ei key 117 -f 0x01000000
 * adb shell am broadcast -a com.dsh.padkeymap.SEND_KEY --ei key 117 --ei main 29 -f 0x01000000
 * </pre>
 *
 * <p>生产链路上不需要广播 —— 引擎的按键事件直接回调 {@link PadKeyMapIme}。
 */
public class SendKeyReceiver extends BroadcastReceiver {

    private static final String TAG = "PadKeyMap";

    // 必须与 AndroidManifest.xml 里的 <action> 保持一致
    public static final String A_SET_MODE    = "com.dsh.padkeymap.SET_MODE";
    public static final String A_SET_CHANNEL = "com.dsh.padkeymap.SET_CHANNEL";
    public static final String A_SET_WINKEY  = "com.dsh.padkeymap.SET_WINKEY";
    public static final String A_DAEMON_CMD  = "com.dsh.padkeymap.DAEMON_CMD";
    public static final String A_SEND_KEY    = "com.dsh.padkeymap.SEND_KEY";
    public static final String A_WV_PROBE    = "com.dsh.padkeymap.WV_PROBE";
    public static final String A_WV_READ     = "com.dsh.padkeymap.WV_READ";
    public static final String A_WV_EVAL     = "com.dsh.padkeymap.WV_EVAL";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        if (action == null) return;

        switch (action) {
            case A_SET_MODE:
                applyPreset(ctx, intent.getIntExtra("mode", Presets.MODE_MACOS));
                return;
            case A_SET_CHANNEL:
                setChannel(intent.getIntExtra("ch", UinputInjector.CH_AUTO));
                return;
            case A_SET_WINKEY:
                setWinKey(ctx, intent.getIntExtra("right", 0));
                return;
            case A_DAEMON_CMD:
                sendDaemonCmd(ctx, intent.getStringExtra("cmd"));
                return;
            case A_WV_PROBE:
                withWebView(WebViewActivity::installProbe);
                return;
            case A_WV_READ:
                withWebView(WebViewActivity::readProbe);
                return;
            case A_WV_EVAL:
                withWebView(wv -> wv.evalJs(intent.getStringExtra("js")));
                return;
            case A_SEND_KEY:
                sendViaIme(intent.getIntExtra("key", -1), intent.getIntExtra("main", -1));
                return;
            default:
                // 未知 action，忽略
        }
    }

    // ==================== 各 action 的实现 ====================

    private void applyPreset(Context ctx, int mode) {
        Prefs.applyPreset(ctx, mode);
        UinputInjector inj = UinputInjector.get(ctx);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(ctx));
        int n = Prefs.maps(ctx).size();
        KeyLog.add("★ 已套用预设 " + Presets.modeName(mode) + "，规则 " + n + " 条");
        Log.i(TAG, "set mode=" + mode + " maps=" + n);
    }

    private void setChannel(int ch) {
        UinputInjector.metaChannel = ch;
        Log.i(TAG, "Meta 通道已设为 " + ch + "（0=自动 1=IME 2=uinput 3=both）");
    }

    /** right=0 → 左 Win(125)，right=1 → 右 Win(126) */
    private void setWinKey(Context ctx, int right) {
        UinputInjector.winKeyEvdev = right != 0 ? 126 : 125;
        UinputInjector inj = UinputInjector.get(ctx);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(ctx));
        Log.i(TAG, "语言键目标已设为 " + (right != 0 ? "右 Win(126)" : "左 Win(125)"));
    }

    private void sendDaemonCmd(Context ctx, String cmd) {
        if (cmd == null) return;
        UinputInjector inj = UinputInjector.get(ctx);
        if (inj != null) inj.send(cmd);
    }

    private interface WebViewAction { void run(WebViewActivity wv); }

    private void withWebView(WebViewAction fn) {
        WebViewActivity wv = WebViewActivity.get();
        if (wv == null) {
            Log.w(TAG, "WebView 未启动");
            return;
        }
        fn.run(wv);
    }

    /** 让 IME 以 {@code InputConnection.sendKeyEvent()} 发键 —— 能绕过系统吞 Meta */
    private void sendViaIme(int key, int main) {
        if (key < 0) return;
        PadKeyMapIme ime = PadKeyMapIme.get();
        if (ime == null) { Log.w(TAG, "IME 未启动"); return; }
        if (!ime.isConnected()) {
            Log.w(TAG, "IME 无输入连接（前台没有可编辑焦点）");
            return;
        }
        boolean ok = main >= 0 ? ime.sendCombo(new int[]{key}, main) : ime.sendKey(key);
        String what = "key=" + key + (main >= 0 ? " + " + main : "");
        KeyLog.add("★ 广播触发 IME 发键 " + what + " 结果=" + ok);
        Log.i(TAG, "broadcast send " + what + " ok=" + ok);
    }
}
