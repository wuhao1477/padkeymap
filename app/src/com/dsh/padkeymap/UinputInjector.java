package com.dsh.padkeymap;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.List;

import rikka.shizuku.Shizuku;

/**
 * padkeymapd 守护进程客户端。
 * 守护进程以 shell 身份运行，用 EVIOCGRAB 独占物理键盘，
 * 在 evdev 层完成映射后经 uinput 注入 —— 系统完全看不到原始按键
 * （所以像 204 触发语音助手这类系统行为被彻底掐断）。
 */
public class UinputInjector {
    private static final String TAG = "PadKeyMap";
    private static final int PERM_REQ = 4210;
    private static UinputInjector sInstance;

    public interface Listener {
        void onKey(int evdev, int value, boolean mapped);
        void onInfo(String msg);
    }

    public static synchronized UinputInjector get(Context c) {
        if (sInstance == null) sInstance = new UinputInjector(c.getApplicationContext());
        return sInstance;
    }
    public static UinputInjector get() { return sInstance; }

    private final Context ctx;
    private Process proc;
    private BufferedWriter stdin;
    private volatile boolean ready = false;
    private volatile boolean grabbed = false;
    private volatile String lastError = "";
    private volatile Listener listener;
    /** Meta 发送通道偏好：0=自动(IME优先) 1=只用IME 2=只用uinput 3=两个都发 */
    public static volatile int metaChannel = 3;   // 默认两条通道都发，最大化成功率
    /** IME 桥接：evdev 源键 → 目标 Android keycode 数组（Meta 这类被系统吞掉的键走这条路） */
    private final java.util.Map<Integer, int[]> imeBridge = new java.util.HashMap<>();
    /** 按 MSC_SCAN 匹配的桥接表：HID usage → 目标 evdev 数组 */
    private final java.util.Map<Integer, int[]> scanBridge = new java.util.HashMap<>();

    private UinputInjector(Context c) { this.ctx = c; }

    public void setListener(Listener l) { listener = l; }
    public boolean isReady() { return ready; }
    public boolean isGrabbed() { return grabbed; }
    public String lastError() { return lastError; }

    public boolean shizukuAlive() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }
    public boolean hasShizukuPermission() {
        try { return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED; }
        catch (Throwable t) { return false; }
    }
    /** 以 shell 身份执行一条命令（走 Shizuku） */
    public void shellExec(String cmd) {
        if (!shizukuAlive()) return;
        try {
            java.lang.reflect.Method np = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            np.setAccessible(true);
            Process p = (Process) np.invoke(null, new String[]{"sh", "-c", cmd}, null, null);
            p.waitFor();
        } catch (Throwable t) { Log.w(TAG, "shellExec 失败: " + cmd, t); }
    }

    /** 需要保持启用的无障碍服务（含 UU远程 的「键盘外设」，它负责把 Win 键转给远控端） */
    public static final String A11Y_SERVICES =
            "com.lenovo.penservice/.service.ViewEventService"
          + ":com.lenovo.styluspen/.services.EventService"
          + ":com.dsh.padkeymap/com.dsh.padkeymap.RemapService"
          + ":com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService";

    public static final String OUR_IME = "com.dsh.padkeymap/.PadKeyMapIme";

    /**
     * 自动配置（幂等，可反复调用）：
     *   ① 把自己设为当前输入法      —— IME 桥接通道的前提
     *   ② 保持无障碍服务启用        —— 含 UU远程「键盘外设」，它才能收到 Win 键
     * 系统会周期性地把这两项重置回去，所以由看门狗定时重放。
     */
    public void autoConfigure() {
        if (!shizukuAlive() || !hasShizukuPermission()) return;
        try {
            String curIme = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            if (!OUR_IME.equals(curIme)) {
                shellExec("ime enable " + OUR_IME);
                shellExec("ime set " + OUR_IME);
                Log.i(TAG, "自动配置：已切换输入法 " + curIme + " → " + OUR_IME);
            }
            String curA11y = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (curA11y == null || !curA11y.contains("UURemoteAccessibilityService")
                    || !curA11y.contains("com.dsh.padkeymap")) {
                shellExec("settings put secure enabled_accessibility_services '" + A11Y_SERVICES + "'");
                shellExec("settings put secure accessibility_enabled 1");
                Log.i(TAG, "自动配置：已重设无障碍服务列表");
            }
        } catch (Throwable t) { Log.w(TAG, "autoConfigure", t); }
    }

    /**
     * 是否有「别的」无障碍服务在过滤按键（capabilities 含 FLAG_REQUEST_FILTER_KEY_EVENTS）。
     * 典型例子：UU远程 的「键盘外设」。
     *
     * 这类 App 从无障碍层拿键，而 IME 桥接绕过了无障碍层 —— 对它必须走 uinput 注入。
     */
    private boolean otherKeyFilterA11y() {
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                    ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) return false;
            java.util.List<android.accessibilityservice.AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(
                            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            for (android.accessibilityservice.AccessibilityServiceInfo i : list) {
                if ((i.getCapabilities() & 8) != 0   /* 8 = FLAG_REQUEST_FILTER_KEY_EVENTS */
                    && !i.getId().contains("com.dsh.padkeymap")) {
                    Log.i(TAG, "检测到按键过滤类无障碍服务：" + i.getId() + " → 走 uinput 注入");
                    return true;
                }
            }
        } catch (Throwable t) { Log.w(TAG, "otherKeyFilterA11y", t); }
        return false;
    }

    public void requestShizukuPermission() {
        try { Shizuku.requestPermission(PERM_REQ); } catch (Throwable t) { Log.w(TAG, "req", t); }
    }

    public synchronized boolean start() {
        autoConfigure();
        if (ready) return true;
        stop();
        if (!shizukuAlive()) { lastError = "Shizuku 未运行"; return false; }
        if (!hasShizukuPermission()) { lastError = "未授予 Shizuku 权限"; return false; }
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) dir = ctx.getFilesDir();
            File bin = new File(dir, "padkeymapd");
            try (InputStream in = ctx.getAssets().open("padkeymapd");
                 FileOutputStream out = new FileOutputStream(bin)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            bin.setExecutable(true, false);

            // 先清掉上一个实例（否则它占着 EVIOCGRAB，新实例抢不到）
            // 注意：必须用 pkill -x（精确进程名），否则 -f 会匹配到自己这条 sh 命令行而自杀
            String cmd = "pkill -x padkeymapd 2>/dev/null; sleep 0.5;"
                       + " cat '" + bin.getAbsolutePath() + "' > /data/local/tmp/padkeymapd"
                       + " && chmod 755 /data/local/tmp/padkeymapd"
                       + " && exec /data/local/tmp/padkeymapd";
            java.lang.reflect.Method np = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            np.setAccessible(true);
            proc = (Process) np.invoke(null, new String[]{"sh", "-c", cmd}, null, null);
            stdin = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream()));

            final Process p = proc;
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) handleLine(line);
                } catch (Exception ignored) { }
                ready = false;
                grabbed = false;
            }, "pm-daemon");
            t.setDaemon(true);
            t.start();

            for (int i = 0; i < 60 && !ready; i++) Thread.sleep(100);
            if (!ready) lastError = "padkeymapd 启动超时";
            else lastError = "";
            Log.i(TAG, "daemon start ready=" + ready + " err=" + lastError);
            return ready;
        } catch (Throwable t) {
            lastError = "启动失败: " + t;
            Log.e(TAG, "start failed", t);
            return false;
        }
    }

    private void handleLine(String line) {
        if (line.isEmpty()) return;
        switch (line.charAt(0)) {
            case 'R':
                ready = true;
                break;
            case 'K': {
                String[] p = line.split(" ");
                if (p.length >= 4) {
                    try {
                        int ev = Integer.parseInt(p[1]);
                        int val = Integer.parseInt(p[2]);
                        boolean mapped = "1".equals(p[3]);
                        int scan = p.length >= 5 ? Integer.parseInt(p[4]) : 0;
                        if (!"2".equals(p[3])) Log.i(TAG, "键事件 evdev=" + ev + " value=" + val
                                + " scancode=0x" + Integer.toHexString(scan)
                                + " android=" + EvdevMap.toAndroid(ev));
                        if ("2".equals(p[3])) {
                            // 直投键：由 App 通过 WebView / InputConnection 发给前台 App
                            int[] targets;
                            synchronized (imeBridge) { targets = imeBridge.get(ev); }
                            if (targets == null && scan != 0) {
                                synchronized (scanBridge) { targets = scanBridge.get(scan); }   // 按 HID usage 匹配
                            }
                            if (targets == null) targets = new int[]{ ev };   // 未配映射 → 身份直投
                            // 方向键特殊处理：WebView 前台时同样直投，否则走 Shizuku 注入
                            for (int i = 0; i < ARROW_EVDEV.length; i++) {
                                if (ev == ARROW_EVDEV[i]) {
                                    WebViewActivity wv2 = WebViewActivity.get();
                                    if (wv2 != null && wv2.isReady()) {
                                        wv2.sendKeyRaw(ARROW_ANDROID[i], ev, val == 1);
                                    } else {
                                        injectViaShizuku(ARROW_ANDROID[i], val == 1);
                                    }
                                    return;
                                }
                            }
                            if (targets != null && (val == 0 || val == 1)) {
                                WebViewActivity wv = WebViewActivity.get();
                                PadKeyMapIme ime = PadKeyMapIme.get();
                                if (wv != null && wv.isReady()) {
                                    for (int t : targets) {
                                        int ac = EvdevMap.toAndroid(t);
                                        Log.i(TAG, "WebView 转换 evdev=" + t + " -> android=" + ac);
                                        if (ac <= 0) ac = android.view.KeyEvent.KEYCODE_META_LEFT;
                                        wv.sendKeyRaw(ac, t, val == 1);   // keyCode + 目标 evdev 作为 scancode
                                    }
                                    Log.i(TAG, "WebView 直投 evdev=" + ev + " down=" + (val == 1));
                                } else {
                                    boolean imeOk = ime != null && ime.isConnected();
                                    int ch = metaChannel;
                                    boolean useIme = (ch == 0 && imeOk) || ch == 1 || ch == 3;
                                    boolean useUin = (ch == 0 && !imeOk) || ch == 2 || ch == 3;
                                    if (useIme) {
                                        boolean ok = false;
                                        for (int t : targets) {
                                            int ac = EvdevMap.toAndroid(t);
                                            if (ac <= 0) ac = android.view.KeyEvent.KEYCODE_META_LEFT;
                                            ok |= ime.sendKeyRaw(ac, val == 1);
                                        }
                                        Log.i(TAG, "IME 桥接发送 evdev=" + ev + " down=" + (val == 1) + " ok=" + ok);
                                    }
                                    if (useUin) {
                                        UinputInjector self = UinputInjector.get();
                                        if (self != null) for (int t : targets) {
                                            int fb = (t == 125 || t == 126) ? 125 : t;
                                            self.sendRaw(fb, val == 1);
                                        }
                                        Log.i(TAG, "uinput 注入 evdev=" + ev + " down=" + (val == 1));
                                    }
                                }
                            }
                        }
                        Listener l = listener;
                        if (l != null) l.onKey(ev, val, mapped);
                    } catch (NumberFormatException ignored) { }
                }
                break;
            }
            case 'E': {
                String msg = line.length() > 2 ? line.substring(2) : "";
                if (msg.contains("已独占")) grabbed = true;
                if (msg.contains("已释放")) grabbed = false;
                Listener l = listener;
                if (l != null) l.onInfo(msg);
                Log.i(TAG, "daemon: " + msg);
                break;
            }
            default: break;
        }
    }

    /** 方向键（evdev 103/108/105/106）：虚拟键盘声明了会被判成 DPAD 设备，Chrome 会拒收，
     *  所以这几个键改由 Shizuku 以 shell 身份用 input 命令注入 */
    private static final int[] ARROW_EVDEV = {103, 108, 105, 106};
    private static final int[] ARROW_ANDROID = {19, 20, 21, 22};   // UP DOWN LEFT RIGHT

    private void injectViaShizuku(int androidKeyCode, boolean down) {
        // input keyevent 只能整键按下+抬起，按下时发一次即可
        if (!down) return;
        final int kc = androidKeyCode;
        new Thread(() -> {
            try {
                java.lang.reflect.Method np = Shizuku.class.getDeclaredMethod(
                        "newProcess", String[].class, String[].class, String.class);
                np.setAccessible(true);
                Process p = (Process) np.invoke(null,
                        new String[]{"sh", "-c", "input keyevent " + kc}, null, null);
                p.waitFor();
            } catch (Throwable t) { Log.w(TAG, "Shizuku 注入方向键失败", t); }
        }, "pm-arrow").start();
    }

    /** 直写 uinput（绕过映射逻辑，防止兜底注入被再次捕获造成死循环） */
    public void sendRaw(int evdev, boolean down) {
        if (evdev > 0) send("I " + evdev + " " + (down ? 1 : 0));
    }

    public void send(String cmd) {
        if (stdin == null) return;
        try { stdin.write(cmd); stdin.write("\n"); stdin.flush(); }
        catch (Exception e) { Log.w(TAG, "send failed", e); }
    }

    /** 自动识别并独占物理键盘 */
    public void grabAuto() { send("A"); }

    /** 下发映射表：目标是 Meta 的走 IME 桥接（系统会吞 Meta），其余走 uinput */
    public void setMaps(List<Mapping> maps) {
        StringBuilder sb = new StringBuilder("M ");
        StringBuilder sw = new StringBuilder("X ");
        StringBuilder ss = new StringBuilder("S ");
        synchronized (imeBridge) { imeBridge.clear(); }
        synchronized (scanBridge) { scanBridge.clear(); }
        boolean wvActive = WebViewActivity.get() != null;
        for (Mapping m : maps) {
            // 按 MSC_SCAN 匹配的规则（如语言切换键 0x0c0390）
            if (m.scan != 0) {
                int[] tg = new int[m.to.length];
                for (int i = 0; i < m.to.length; i++) tg[i] = m.to[i];
                synchronized (scanBridge) { scanBridge.put(m.scan, tg); }
                if (ss.length() > 2) ss.append(',');
                ss.append(Integer.toHexString(m.scan));
                continue;
            }
            boolean viaIme = false;
            for (int t : m.to) if (t == 125 || t == 126) viaIme = true;   // KEY_LEFTMETA / RIGHTMETA
            if (wvActive) viaIme = true;   // WebView 激活时所有键都直投给它
            if (viaIme) {
                int[] targets = new int[m.to.length];
                for (int i = 0; i < m.to.length; i++) targets[i] = m.to[i];   // 保存目标 evdev 码
                for (int f : m.from) {
                    if (sw.length() > 2) sw.append(',');
                    sw.append(f);
                    synchronized (imeBridge) { imeBridge.put(f, targets); }
                }
                continue;
            }
            StringBuilder f = new StringBuilder(), t = new StringBuilder();
            for (int i = 0; i < m.from.length; i++) {
                if (f.length() > 0) f.append(',');
                f.append(m.from[i]);
            }
            for (int i = 0; i < m.to.length; i++) {
                if (t.length() > 0) t.append(',');
                t.append(m.to[i]);
            }
            if (f.length() == 0 || t.length() == 0) continue;
            if (sb.length() > 2) sb.append(';');
            sb.append(f).append('>').append(t).append('>').append(m.consume ? 1 : 0);
        }
        send(sb.toString());
        send(ss.length() > 2 ? ss.toString() : "S ");
        send("K 103,108,105,106");   // 方向键常驻吞掉，改由 Shizuku 注入
        if (wvActive) { send("B 1"); send("X "); }        // WebView 激活：吞掉所有键，全键直投
        else { send("B 0"); if (sw.length() > 2) send(sw.toString()); else send("X "); }
    }

    public synchronized void stop() {
        ready = false; grabbed = false;
        try { if (stdin != null) { stdin.write("Q\n"); stdin.flush(); } } catch (Exception ignored) { }
        try { if (proc != null) proc.destroy(); } catch (Exception ignored) { }
        stdin = null; proc = null;
    }
}
