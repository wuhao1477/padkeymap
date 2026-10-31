package com.dsh.padkeymap;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import rikka.shizuku.Shizuku;

/**
 * {@code padkeymapd} 守护进程的客户端。
 *
 * <p>守护进程以 shell 身份（Shizuku）运行，用 {@code EVIOCGRAB} 独占物理键盘，
 * 在 evdev 层完成映射后经 uinput 注入 —— 系统 InputReader 完全看不到原始按键。
 *
 * <h3>为什么 Meta(Win) 键要特殊处理</h3>
 * Android 的 {@code PhoneWindowManager.interceptKeyBeforeDispatching()} 会吞掉
 * {@code KEYCODE_META_LEFT/RIGHT}，任何第三方 App 的窗口都收不到。绕过它有两条路：
 * <ol>
 *   <li><b>IME 桥接</b> —— {@code InputConnection.sendKeyEvent()} 绕过 InputDispatcher，
 *       直达目标 View。前提：本 App 是当前输入法，且前台有可编辑焦点。</li>
 *   <li><b>uinput 注入</b> —— 直接写虚拟键盘。普通 App 依然被系统吞掉，
 *       但<b>无障碍层在吞键之前</b>就能拿到，所以用无障碍抓键的远控 App
 *       （如 UU远程的「键盘外设」）能收到真正的 Win 键。</li>
 * </ol>
 * 另有第三条只在本 App 内部有效：内置浏览器的 {@code WebView.dispatchKeyEvent()}。
 *
 * <p>通道选择由 {@link #metaChannel} 控制，默认两条都发以最大化成功率。
 */
public class UinputInjector {

    private static final String TAG = "PadKeyMap";
    private static final int PERM_REQ = 4210;

    // ---------- evdev 码常量 ----------
    private static final int EV_LEFTMETA  = 125;
    private static final int EV_RIGHTMETA = 126;

    /**
     * 方向键（evdev 103/108/105/106）。
     * 虚拟键盘若声明了全部四个方向键，Android 会给它加上 {@code SOURCE_DPAD}，
     * 而带 DPAD 的设备其事件会被 Chrome / UU远程 等整体拒收 —— 所以这几个键
     * 不走虚拟键盘，改由 WebView 直投或 Shizuku {@code input} 注入。
     */
    private static final int[] ARROW_EVDEV   = {103, 108, 105, 106};
    private static final int[] ARROW_ANDROID = {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT};

    /** 需要保持启用的无障碍服务。UU远程「键盘外设」是它收到 Win 键的关键，不能少 */
    public static final String A11Y_SERVICES =
            "com.lenovo.penservice/.service.ViewEventService"
          + ":com.lenovo.styluspen/.services.EventService"
          + ":com.dsh.padkeymap/com.dsh.padkeymap.RemapService"
          + ":com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService";

    public static final String OUR_IME = "com.dsh.padkeymap/.PadKeyMapIme";

    public static final int CH_AUTO = 0, CH_IME = 1, CH_UINPUT = 2, CH_BOTH = 3;

    /**
     * 语言切换键映射成哪个 Win 键：{@link #EV_LEFTMETA}(125) 或 {@link #EV_RIGHTMETA}(126)。
     *
     * <p>做成运行时可切是因为：左 Win / 右 Win 在 Windows 侧的处理路径不同 ——
     * 实体左 Win 会同时触发开始菜单和浏览器，而某些远控被控端注入左 Win 时
     * 浏览器收不到（只弹开始菜单）。遇到这种情况可以切到右 Win 试试。
     */
    public static volatile int winKeyEvdev = EV_LEFTMETA;
    /** Meta 发送通道：0=自动(IME 可用就 IME) 1=只用 IME 2=只用 uinput 3=两条都发 */
    public static volatile int metaChannel = CH_BOTH;

    // ---------- 单例 ----------
    private static UinputInjector sInstance;

    public static synchronized UinputInjector get(Context c) {
        if (sInstance == null) sInstance = new UinputInjector(c.getApplicationContext());
        return sInstance;
    }

    public static UinputInjector get() { return sInstance; }

    /** 引擎事件回调（主界面监视区用） */
    public interface Listener {
        void onKey(int evdev, int value, boolean mapped);
        void onInfo(String msg);
    }

    // ---------- 状态 ----------
    private final Context ctx;
    private Process proc;
    private BufferedWriter stdin;
    private volatile boolean ready = false;
    private volatile boolean grabbed = false;
    private volatile String lastError = "";
    private volatile Listener listener;

    /** 按源 evdev 码索引的直投表：源键 → 目标 evdev 数组 */
    private final Map<Integer, int[]> imeBridge = new HashMap<>();
    /** 按 MSC_SCAN（HID usage）索引的直投表 —— 语言切换键走这条 */
    private final Map<Integer, int[]> scanBridge = new HashMap<>();

    private UinputInjector(Context c) { this.ctx = c; }

    public void setListener(Listener l) { listener = l; }
    public boolean isReady() { return ready; }
    public boolean isGrabbed() { return grabbed; }
    public String lastError() { return lastError; }

    // ==================== Shizuku ====================

    public boolean shizukuAlive() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    public boolean hasShizukuPermission() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return false; }
    }

    public void requestShizukuPermission() {
        try { Shizuku.requestPermission(PERM_REQ); } catch (Throwable t) { Log.w(TAG, "req", t); }
    }

    /** 以 shell 身份执行一条命令（走 Shizuku）。{@code newProcess} 是隐藏 API，用反射调 */
    public void shellExec(String cmd) {
        if (!shizukuAlive()) return;
        try {
            Process p = newProcess(new String[]{"sh", "-c", cmd});
            if (p != null) p.waitFor();
        } catch (Throwable t) {
            Log.w(TAG, "shellExec 失败: " + cmd, t);
        }
    }

    private static Process newProcess(String[] cmd) throws Exception {
        java.lang.reflect.Method np = Shizuku.class.getDeclaredMethod(
                "newProcess", String[].class, String[].class, String.class);
        np.setAccessible(true);
        return (Process) np.invoke(null, cmd, null, null);
    }

    /**
     * 自动配置（幂等，可反复调用）：
     * <ol>
     *   <li>把自己设回当前输入法 —— IME 桥接通道的前提</li>
     *   <li>保持无障碍服务列表 —— 含 UU远程「键盘外设」，它才能收到 Win 键</li>
     * </ol>
     * 系统会周期性把这两项重置回去，所以由看门狗（{@code KeepAliveService}）定时重放。
     */
    public void autoConfigure() {
        if (!shizukuAlive() || !hasShizukuPermission()) return;
        try {
            String curIme = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            if (!OUR_IME.equals(curIme)) {
                shellExec("ime enable " + OUR_IME);
                shellExec("ime set " + OUR_IME);
                Log.i(TAG, "自动配置：输入法 " + curIme + " → " + OUR_IME);
            }
            String curA11y = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (curA11y == null
                    || !curA11y.contains("UURemoteAccessibilityService")
                    || !curA11y.contains("com.dsh.padkeymap")) {
                shellExec("settings put secure enabled_accessibility_services '" + A11Y_SERVICES + "'");
                shellExec("settings put secure accessibility_enabled 1");
                Log.i(TAG, "自动配置：已重设无障碍服务列表");
            }
        } catch (Throwable t) {
            Log.w(TAG, "autoConfigure", t);
        }
    }

    // ==================== 引擎生命周期 ====================

    public synchronized boolean start() {
        autoConfigure();
        if (ready) return true;
        stop();
        if (!shizukuAlive()) { lastError = "Shizuku 未运行"; return false; }
        if (!hasShizukuPermission()) { lastError = "未授予 Shizuku 权限"; return false; }

        try {
            // 1) 把 assets 里的引擎释放到可执行位置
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

            // 2) 先清掉上一个实例 —— 否则它占着 EVIOCGRAB，新实例抢不到键盘
            //    注意必须用 pkill -x（精确进程名）；用 -f 会匹配到自己这条 sh 命令行而自杀
            String cmd = "pkill -x padkeymapd 2>/dev/null; sleep 0.5;"
                       + " cat '" + bin.getAbsolutePath() + "' > /data/local/tmp/padkeymapd"
                       + " && chmod 755 /data/local/tmp/padkeymapd"
                       + " && exec /data/local/tmp/padkeymapd";
            proc = newProcess(new String[]{"sh", "-c", cmd});
            if (proc == null) { lastError = "Shizuku 无法启动进程"; return false; }
            stdin = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream()));

            // 3) 后台线程读引擎输出
            final Process p = proc;
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) handleLine(line);
                } catch (Exception ignored) {
                    // 进程退出时正常
                }
                ready = false;
                grabbed = false;
            }, "pm-daemon");
            t.setDaemon(true);
            t.start();

            for (int i = 0; i < 60 && !ready; i++) Thread.sleep(100);
            lastError = ready ? "" : "padkeymapd 启动超时";
            Log.i(TAG, "daemon start ready=" + ready + " err=" + lastError);
            return ready;
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            lastError = String.valueOf(t.getMessage());
            return false;
        }
    }

    public synchronized void stop() {
        ready = false;
        grabbed = false;
        try { if (stdin != null) { stdin.write("Q\n"); stdin.flush(); } } catch (Exception ignored) { }
        try { if (proc != null) proc.destroy(); } catch (Exception ignored) { }
        stdin = null;
        proc = null;
    }

    // ==================== 引擎输出 ====================

    /**
     * 引擎输出行格式：
     * <pre>
     *   R                              引擎就绪
     *   E &lt;文本&gt;                       信息 / 错误
     *   K &lt;evdev&gt; &lt;0|1&gt; &lt;mode&gt; &lt;scan&gt;  按键事件
     *       mode 0 = 已转发给系统（普通键）
     *       mode 1 = 已按映射表处理
     *       mode 2 = 只上报不转发，等 App 用直投/桥接发出去
     * </pre>
     */
    private void handleLine(String line) {
        if (line.isEmpty()) return;
        switch (line.charAt(0)) {
            case 'R':
                ready = true;
                break;
            case 'K':
                onKeyLine(line);
                break;
            case 'E': {
                String msg = line.length() > 2 ? line.substring(2) : "";
                if (msg.contains("已独占")) grabbed = true;
                if (msg.contains("已释放")) grabbed = false;
                Listener l = listener;
                if (l != null) l.onInfo(msg);
                Log.i(TAG, "daemon: " + msg);
                break;
            }
            default:
                break;
        }
    }

    private void onKeyLine(String line) {
        String[] p = line.split(" ");
        if (p.length < 4) return;
        try {
            int ev = Integer.parseInt(p[1]);
            int val = Integer.parseInt(p[2]);
            String mode = p[3];
            int scan = p.length >= 5 ? Integer.parseInt(p[4]) : 0;

            boolean swallowed = "2".equals(mode);
            if (!swallowed) {
                Log.i(TAG, "键事件 evdev=" + ev + " value=" + val
                        + " scancode=0x" + Integer.toHexString(scan)
                        + " android=" + EvdevMap.toAndroid(ev));
            } else if (val == 0 || val == 1) {
                dispatchSwallowedKey(ev, val == 1, scan);
            }

            Listener l = listener;
            if (l != null) l.onKey(ev, val, "1".equals(mode));
        } catch (NumberFormatException ignored) {
            // 引擎输出异常，跳过这一行
        }
    }

    /** 把被引擎吞下的键送出去：先看方向键，再按通道偏好发 Meta/普通键 */
    private void dispatchSwallowedKey(int ev, boolean down, int scan) {
        // 方向键：虚拟键盘发不了（会触发 SOURCE_DPAD），走 WebView 直投或 Shizuku 注入
        for (int i = 0; i < ARROW_EVDEV.length; i++) {
            if (ev == ARROW_EVDEV[i]) {
                WebViewActivity wv = WebViewActivity.get();
                if (wv != null && wv.isReady()) wv.sendKeyRaw(ARROW_ANDROID[i], ev, down);
                else injectViaShizuku(ARROW_ANDROID[i], down);
                return;
            }
        }

        int[] targets = resolveTargets(ev, scan);

        // ① 内置浏览器在前台 —— 直接喂给 WebView，网页能拿到完整 KeyEvent
        WebViewActivity wv = WebViewActivity.get();
        if (wv != null && wv.isReady()) {
            for (int t : targets) wv.sendKeyRaw(toAndroidKeyCode(t), t, down);
            Log.i(TAG, "WebView 直投 evdev=" + ev + " down=" + down);
            return;
        }

        // ② IME 桥接 / ③ uinput 注入（按 metaChannel 选择，默认都发）
        PadKeyMapIme ime = PadKeyMapIme.get();
        boolean imeOk = ime != null && ime.isConnected();
        int ch = metaChannel;
        if ((ch == CH_AUTO && imeOk) || ch == CH_IME || ch == CH_BOTH) {
            boolean ok = false;
            for (int t : targets) ok |= ime != null && ime.sendKeyRaw(toAndroidKeyCode(t), down);
            Log.i(TAG, "IME 桥接发送 evdev=" + ev + " down=" + down + " ok=" + ok);
        }
        if ((ch == CH_AUTO && !imeOk) || ch == CH_UINPUT || ch == CH_BOTH) {
            // 保留目标键原本的左右 —— 左 Win 和右 Win 在 Windows/浏览器里的处理路径不同
            for (int t : targets) sendRaw(t, down);
            Log.i(TAG, "uinput 注入 evdev=" + ev + " down=" + down);
        }
    }

    /** 查直投表：先按源 evdev 码，再按 MSC_SCAN；都没配就身份直投 */
    private int[] resolveTargets(int ev, int scan) {
        int[] targets;
        synchronized (imeBridge) { targets = imeBridge.get(ev); }
        if (targets == null && scan != 0) {
            synchronized (scanBridge) { targets = scanBridge.get(scan); }
        }
        return targets != null ? targets : new int[]{ev};
    }

    private static boolean isMeta(int evdev) { return evdev == EV_LEFTMETA || evdev == EV_RIGHTMETA; }

    /** evdev → Android keycode；查不到时按 Meta 处理（Meta 是被系统吞掉的那类键） */
    private static int toAndroidKeyCode(int evdev) {
        int ac = EvdevMap.toAndroid(evdev);
        return ac > 0 ? ac : KeyEvent.KEYCODE_META_LEFT;
    }

    /**
     * 方向键兜底：以 shell 身份用 {@code input keyevent} 注入。
     * 这条路绕不开 UU远程 的按键处理，只在本 App 场景外使用。
     */
    private void injectViaShizuku(int androidKeyCode, boolean down) {
        if (!down) return;   // input keyevent 自带按下+抬起，按下时发一次即可
        final int kc = androidKeyCode;
        Thread t = new Thread(() -> {
            try {
                Process p = newProcess(new String[]{"sh", "-c", "input keyevent " + kc});
                if (p != null) p.waitFor();
            } catch (Throwable e) {
                Log.w(TAG, "Shizuku 注入方向键失败", e);
            }
        }, "pm-arrow");
        t.setDaemon(true);
        t.start();
    }

    // ==================== 下发指令 ====================

    public void send(String cmd) {
        if (stdin == null) return;
        try {
            stdin.write(cmd);
            stdin.write("\n");
            stdin.flush();
        } catch (Exception e) {
            Log.w(TAG, "send failed", e);
        }
    }

    /** 直写 uinput，绕过引擎的映射逻辑 —— 防止兜底注入被再次捕获造成死循环 */
    public void sendRaw(int evdev, boolean down) {
        if (evdev > 0) send("I " + evdev + " " + (down ? 1 : 0));
    }

    /** 自动识别并独占物理键盘 */
    public void grabAuto() { send("A"); }

    /**
     * 下发映射表，并按规则类型分流：
     * <ul>
     *   <li>{@code scan != 0} → 引擎按 MSC_SCAN 吞键（语言切换键）</li>
     *   <li>目标是 Meta，或 WebView 在前台 → 吞键后由 App 直投/桥接</li>
     *   <li>其余 → 引擎在 evdev 层直接映射并转发</li>
     * </ul>
     * 另外常驻吞掉四个方向键（理由见 {@link #ARROW_EVDEV}）。
     */
    public void setMaps(List<Mapping> maps) {
        StringBuilder normal = new StringBuilder("M ");
        StringBuilder swallowEv = new StringBuilder("X ");
        StringBuilder swallowScan = new StringBuilder("S ");

        synchronized (imeBridge) { imeBridge.clear(); }
        synchronized (scanBridge) { scanBridge.clear(); }

        // 只有 WebView 真正在前台才接管按键；退到后台要让位给 IME / uinput 通道
        WebViewActivity wv = WebViewActivity.get();
        boolean webViewActive = wv != null && wv.isReady();

        for (Mapping m : maps) {
            // 按 MSC_SCAN 匹配的规则（语言切换键）
            if (m.scan != 0) {
                // 目标以预设为准；只有当预设给的就是 Win/⌘ 时，
                // 才用 winKeyEvdev 决定要左 Win 还是右 Win
                int[] tg = m.to;
                if (m.to.length == 1 && isMeta(m.to[0])) {
                    tg = new int[]{ winKeyEvdev };
                }
                synchronized (scanBridge) { scanBridge.put(m.scan, tg); }
                if (swallowScan.length() > 2) swallowScan.append(',');
                swallowScan.append(Integer.toHexString(m.scan));
                continue;
            }

            // 目标是 Meta（或 WebView 前台）→ 吞键，交给 App 直投/桥接
            boolean viaBridge = webViewActive;
            for (int t : m.to) if (isMeta(t)) viaBridge = true;
            if (viaBridge) {
                for (int f : m.from) {
                    if (swallowEv.length() > 2) swallowEv.append(',');
                    swallowEv.append(f);
                    synchronized (imeBridge) { imeBridge.put(f, m.to.clone()); }
                }
                continue;
            }

            // 普通映射 → 引擎直接处理
            if (m.from.length == 0 || m.to.length == 0) continue;
            if (normal.length() > 2) normal.append(';');
            appendCsv(normal, m.from).append('>');
            appendCsv(normal, m.to).append('>').append(m.consume ? 1 : 0);
        }

        send(normal.toString());
        send(swallowScan.length() > 2 ? swallowScan.toString() : "S ");
        send("K 103,108,105,106");   // 方向键常驻吞掉

        if (webViewActive) {
            // WebView 前台：吞掉所有键，全部直投给它
            send("B 1");
            send("X ");
        } else {
            send("B 0");
            send(swallowEv.length() > 2 ? swallowEv.toString() : "X ");
        }
    }

    private static StringBuilder appendCsv(StringBuilder sb, int[] a) {
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(a[i]);
        }
        return sb;
    }
}
