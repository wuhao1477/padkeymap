package com.dsh.padkeymap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 触发 IME 桥接发键。
 *   adb shell am broadcast -a com.dsh.padkeymap.SEND_KEY --ei key 117
 *   adb shell am broadcast -a com.dsh.padkeymap.SEND_KEY --ei key 117 --ei main 29   (Meta+A)
 * 生产环境由 daemon 的按键事件回调直接调用 PadKeyMapIme，无需广播。
 */
public class SendKeyReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        // 远程切换预设（方便调试/免开界面）
        if ("com.dsh.padkeymap.SET_MODE".equals(intent.getAction())) {
            int mode = intent.getIntExtra("mode", 0);
            Prefs.applyPreset(ctx, mode);
            UinputInjector inj = UinputInjector.get(ctx);
            if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(ctx));
            KeyLog.add("★ 已套用预设 " + Presets.modeName(mode) + "，规则 " + Prefs.maps(ctx).size() + " 条");
            Log.i("PadKeyMap", "set mode=" + mode + " maps=" + Prefs.maps(ctx).size());
            return;
        }
        // 给 daemon 发原始命令（调试用）
        if ("com.dsh.padkeymap.DAEMON_CMD".equals(intent.getAction())) {
            String cmd = intent.getStringExtra("cmd");
            UinputInjector inj = UinputInjector.get(ctx);
            if (inj != null && cmd != null) inj.send(cmd);
            return;
        }
        if ("com.dsh.padkeymap.SET_CHANNEL".equals(intent.getAction())) {
            int ch = intent.getIntExtra("ch", 0);
            UinputInjector.metaChannel = ch;
            Log.i("PadKeyMap", "Meta 通道已设为 " + ch + "（0=自动 1=IME 2=uinput 3=both）");
            return;
        }
        // WebView 探针控制
        String act = intent.getAction();
        if ("com.dsh.padkeymap.WV_PROBE".equals(act)) {
            WebViewActivity wv = WebViewActivity.get();
            if (wv == null) { Log.w("PadKeyMap", "WebView 未启动"); return; }
            wv.installProbe();
            return;
        }
        if ("com.dsh.padkeymap.WV_EVAL".equals(act)) {
            WebViewActivity wv = WebViewActivity.get();
            if (wv == null) { Log.w("PadKeyMap", "WebView 未启动"); return; }
            wv.evalJs(intent.getStringExtra("js"));
            return;
        }
        if ("com.dsh.padkeymap.WV_READ".equals(act)) {
            WebViewActivity wv = WebViewActivity.get();
            if (wv == null) { Log.w("PadKeyMap", "WebView 未启动"); return; }
            wv.readProbe();
            return;
        }
        PadKeyMapIme ime = PadKeyMapIme.get();
        if (ime == null) { Log.w("PadKeyMap", "IME 未启动"); return; }
        if (!ime.isConnected()) { Log.w("PadKeyMap", "IME 无输入连接（前台没有可编辑焦点）"); return; }
        int key = intent.getIntExtra("key", -1);
        int main = intent.getIntExtra("main", -1);
        if (key < 0) return;
        boolean ok;
        if (main >= 0) ok = ime.sendCombo(new int[]{key}, main);
        else           ok = ime.sendKey(key);
        KeyLog.add("★ 广播触发 IME 发键 key=" + key + (main >= 0 ? " + " + main : "") + " 结果=" + ok);
        Log.i("PadKeyMap", "broadcast send key=" + key + " main=" + main + " ok=" + ok);
    }
}
