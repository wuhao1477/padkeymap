package com.dsh.padkeymap;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code padkeymapd} 守护进程的客户端。
 *
 * <p>守护进程通过 {@link PrivilegeManager}（Shizuku shell 身份或可选 Root 身份）运行，
 * 用 {@code EVIOCGRAB} 独占物理键盘，在 evdev 层完成映射后经 uinput 注入 ——
 * 系统 InputReader 完全看不到原始按键。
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

    // ---------- evdev 码常量 ----------
    private static final int EV_LEFTMETA  = 125;
    private static final int EV_RIGHTMETA = 126;

    /**
     * 方向键（evdev 103/108/105/106）。
     * 虚拟键盘若声明了全部四个方向键，Android 会给它加上 {@code SOURCE_DPAD}，
     * 而带 DPAD 的设备其事件会被 Chrome / UU远程 等整体拒收 —— 所以这几个键
     * 不走虚拟键盘，改由 WebView 直投或 Binder ({@code IInputManager}) / shell 注入。
     */
    private static final int[] ARROW_EVDEV   = {103, 108, 105, 106};
    private static final int[] ARROW_ANDROID = {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT};

    public static final String OUR_IME = PrivilegeManager.OUR_IME;

    public static final int CH_AUTO = 0, CH_IME = 1, CH_UINPUT = 2, CH_BOTH = 3;

    /**
     * 语言切换键映射成哪个 Win 键：{@link #EV_LEFTMETA}(125) 或 {@link #EV_RIGHTMETA}(126)。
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
    private final PrivilegeManager priv;
    private Process proc;
    private BufferedWriter stdin;
    private volatile boolean ready = false;
    private volatile boolean grabbed = false;
    private volatile boolean processExited = false;
    private volatile int runningBackend = PrivilegeManager.ACTIVE_NONE;
    private volatile String lastError = "";
    private volatile String lastRawStderr = "";
    private volatile Listener listener;

    /** 守护进程最近原始日志（含 stderr），供诊断报告与排障透出 */
    private static final int MAX_DAEMON_LOGS = 40;
    private final Deque<String> recentDaemonLogs = new ArrayDeque<>();

    /** 按源 evdev 码索引的直投表：源键 → 目标 evdev 数组 */
    private final Map<Integer, int[]> imeBridge = new HashMap<>();
    /** 按 MSC_SCAN（HID usage）索引的直投表 —— 语言切换键走这条 */
    private final Map<Integer, int[]> scanBridge = new HashMap<>();

    private UinputInjector(Context c) {
        this.ctx = c;
        this.priv = PrivilegeManager.get(c);
    }

    public PrivilegeManager privilege() { return priv; }
    public void setListener(Listener l) { listener = l; }
    public boolean isReady() { return ready; }
    public boolean isGrabbed() { return grabbed; }
    public int runningBackend() { return runningBackend; }
    public String lastError() { return lastError; }

    // ==================== 权限委托（保持外部调用兼容） ====================

    public boolean shizukuAlive() { return priv.shizukuAlive(); }
    public boolean hasShizukuPermission() { return priv.hasShizukuPermission(); }
    public void requestShizukuPermission() { priv.requestShizukuPermission(); }

    public void shellExec(String cmd) {
        PrivilegeManager.ExecResult r = priv.exec(cmd, 8000L);
        if (!r.ok) {
            Log.w(TAG, "shellExec 失败: " + cmd + " -> " + r.output);
        }
    }

    /**
     * 幂等、增量维护输入法与无障碍服务（优先使用 WRITE_SECURE_SETTINGS 原生直写，
     * 保留设备已有无障碍服务，避免覆盖其他 App）。
     */
    public void autoConfigure() {
        priv.ensureImeAndA11y();
    }

    // ==================== 引擎生命周期 ====================

    public synchronized boolean start() {
        autoConfigure();
        if (ready) return true;
        stop();

        int backend = priv.resolveActiveBackendBlocking();
        if (backend == PrivilegeManager.ACTIVE_NONE) {
            lastError = describeUnavailableBackend();
            return false;
        }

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
            //    注意必须用 pkill -x（精确进程名）；合并 2>&1 以透出真实系统报错
            String cmd = "(pkill -x padkeymapd 2>/dev/null || true); sleep 0.5;"
                       + " cat " + PrivilegeManager.shellQuote(bin.getAbsolutePath())
                       + " > /data/local/tmp/padkeymapd"
                       + " && chmod 755 /data/local/tmp/padkeymapd"
                       + " && exec /data/local/tmp/padkeymapd 2>&1";

            processExited = false;
            lastRawStderr = "";
            runningBackend = backend;
            proc = priv.startPrivilegedProcess(cmd, backend);
            if (proc == null) {
                lastError = "权限后端无法启动进程";
                runningBackend = PrivilegeManager.ACTIVE_NONE;
                return false;
            }
            stdin = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream()));

            // 3) 后台线程读引擎输出（stdout + stderr 已合并）
            final Process p = proc;
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) handleLine(line);
                } catch (Exception e) {
                    recordDaemonLog("reader-ex: " + e.getMessage());
                }
                int code = -1;
                try { code = p.waitFor(); } catch (Throwable ignored) { }
                recordDaemonLog("daemon exited code=" + code);
                ready = false;
                grabbed = false;
                processExited = true;
                runningBackend = PrivilegeManager.ACTIVE_NONE;
                if (code != 0 && !lastRawStderr.isEmpty()) {
                    lastError = lastRawStderr;
                }
            }, "pm-daemon");
            t.setDaemon(true);
            t.start();

            // 最多等待 6 秒；若进程提前退出立刻中止等待并透出原始错误
            for (int i = 0; i < 60 && !ready && !processExited; i++) {
                Thread.sleep(100);
            }
            if (!ready) {
                if (!lastRawStderr.isEmpty()) {
                    lastError = lastRawStderr;
                } else if (processExited) {
                    lastError = "padkeymapd 启动后立即退出（请复制诊断信息查看日志）";
                } else {
                    lastError = "padkeymapd 启动超时";
                }
            } else {
                lastError = "";
            }
            Log.i(TAG, "daemon start ready=" + ready + " backend=" + backend + " err=" + lastError);
            return ready;
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            lastError = String.valueOf(t.getMessage());
            runningBackend = PrivilegeManager.ACTIVE_NONE;
            return false;
        }
    }

    private String describeUnavailableBackend() {
        int pref = Prefs.backend(ctx);
        if (pref == Prefs.BACKEND_ROOT) {
            return "未检测到可用 Root (su)";
        }
        if (pref == Prefs.BACKEND_SHIZUKU) {
            if (!priv.shizukuAlive()) return "Shizuku 未运行";
            if (!priv.hasShizukuPermission()) return "未授予 Shizuku 权限";
        }
        if (priv.shizukuAlive() && !priv.hasShizukuPermission()) {
            return "未授予 Shizuku 权限";
        }
        return "Shizuku 未运行且未检测到 Root";
    }

    public synchronized void stop() {
        ready = false;
        grabbed = false;
        runningBackend = PrivilegeManager.ACTIVE_NONE;
        try { if (stdin != null) { stdin.write("Q\n"); stdin.flush(); } } catch (Exception ignored) { }
        try { if (proc != null) proc.destroy(); } catch (Exception ignored) { }
        stdin = null;
        proc = null;
    }

    // ==================== 引擎输出 ====================

    private void recordDaemonLog(String line) {
        if (line == null || line.isEmpty()) return;
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (recentDaemonLogs) {
            if (recentDaemonLogs.size() >= MAX_DAEMON_LOGS) recentDaemonLogs.pollFirst();
            recentDaemonLogs.addLast(ts + " " + line);
        }
    }

    private void handleLine(String line) {
        if (line.isEmpty()) return;
        char c = line.charAt(0);
        if (c == 'R' && (line.length() == 1 || line.charAt(1) == ' ')) {
            ready = true;
            recordDaemonLog("R (ready)");
            return;
        }
        if (c == 'K' && line.length() > 2 && line.charAt(1) == ' ') {
            onKeyLine(line);
            return;
        }
        if (c == 'E' && line.length() > 2 && line.charAt(1) == ' ') {
            String msg = line.substring(2);
            recordDaemonLog("E " + msg);
            if (msg.contains("已独占")) grabbed = true;
            if (msg.contains("已释放")) grabbed = false;
            if (msg.contains("失败") || msg.contains("无法") || msg.contains("错误")
                    || msg.toLowerCase(Locale.US).contains("error")
                    || msg.toLowerCase(Locale.US).contains("denied")) {
                lastRawStderr = msg;
            }
            Listener l = listener;
            if (l != null) l.onInfo(msg);
            Log.i(TAG, "daemon: " + msg);
            return;
        }
        // 非协议输出（通常来自 stderr / sh / uinput 底层错误）：保留原样用于排障
        recordDaemonLog("RAW " + line);
        lastRawStderr = line;
        Log.w(TAG, "daemon raw: " + line);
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
            } else if (val == 0 || val == 1 || (val == 2 && isArrowEvdev(ev))) {
                dispatchSwallowedKey(ev, val, scan);
            }

            Listener l = listener;
            if (l != null) l.onKey(ev, val, "1".equals(mode));
        } catch (NumberFormatException ignored) {
            // 引擎输出异常，跳过这一行
        }
    }

    private static boolean isArrowEvdev(int ev) {
        for (int a : ARROW_EVDEV) if (a == ev) return true;
        return false;
    }

    /** 把被引擎吞下的键送出去：先看方向键，再按通道偏好发 Meta/普通键 */
    private void dispatchSwallowedKey(int ev, int val, int scan) {
        boolean down = val != 0;

        // 方向键：虚拟键盘发不了（会触发 SOURCE_DPAD），走 WebView 直投或 Binder(IInputManager) 注入
        for (int i = 0; i < ARROW_EVDEV.length; i++) {
            if (ev == ARROW_EVDEV[i]) {
                WebViewActivity wv = WebViewActivity.get();
                if (wv != null && wv.isReady()) {
                    if (val == 0 || val == 1) wv.sendKeyRaw(ARROW_ANDROID[i], ev, down);
                } else {
                    priv.injectKeyAsync(ARROW_ANDROID[i], ev, val);
                }
                return;
            }
        }

        if (val != 0 && val != 1) return;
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

    /** evdev → Android keycode；查不到时按 Meta 处理 */
    private static int toAndroidKeyCode(int evdev) {
        int ac = EvdevMap.toAndroid(evdev);
        return ac > 0 ? ac : KeyEvent.KEYCODE_META_LEFT;
    }

    // ==================== 下发指令 ====================

    public synchronized void send(String cmd) {
        if (stdin == null) return;
        try {
            stdin.write(cmd);
            stdin.write("\n");
            stdin.flush();
        } catch (Exception e) {
            Log.w(TAG, "send failed: " + cmd, e);
        }
    }

    /** 直写 uinput，绕过引擎的映射逻辑 —— 防止兜底注入被再次捕获造成死循环 */
    public void sendRaw(int evdev, boolean down) {
        if (evdev > 0) send("I " + evdev + " " + (down ? 1 : 0));
    }

    /** 自动识别并独占物理键盘 */
    public void grabAuto() { send("A"); }

    /** 下发映射表并按规则类型分流 */
    public void setMaps(List<Mapping> maps) {
        StringBuilder normal = new StringBuilder("M ");
        StringBuilder swallowEv = new StringBuilder("X ");
        StringBuilder swallowScan = new StringBuilder("S ");

        synchronized (imeBridge) { imeBridge.clear(); }
        synchronized (scanBridge) { scanBridge.clear(); }

        WebViewActivity wv = WebViewActivity.get();
        boolean webViewActive = wv != null && wv.isReady();

        for (Mapping m : maps) {
            if (m.scan != 0) {
                int[] tg = m.to;
                if (m.to.length == 1 && isMeta(m.to[0])) {
                    tg = new int[]{ winKeyEvdev };
                }
                synchronized (scanBridge) { scanBridge.put(m.scan, tg); }
                if (swallowScan.length() > 2) swallowScan.append(',');
                swallowScan.append(Integer.toHexString(m.scan));
                continue;
            }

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

            if (m.from.length == 0 || m.to.length == 0) continue;
            if (normal.length() > 2) normal.append(';');
            appendCsv(normal, m.from).append('>');
            appendCsv(normal, m.to).append('>').append(m.consume ? 1 : 0);
        }

        send(normal.toString());
        send(swallowScan.length() > 2 ? swallowScan.toString() : "S ");
        send("K 103,108,105,106");   // 方向键常驻吞掉

        if (webViewActive) {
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

    // ==================== 诊断报告 ====================

    /**
     * 采集结构化、已脱敏的环境与引擎诊断信息（在工作线程调用），
     * 方便排查启动失败或跨机型适配问题。
     */
    public String buildDiagnosticReport() {
        StringBuilder sb = new StringBuilder();
        String ver = "unknown";
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            ver = pi.versionName + " (" + pi.getLongVersionCode() + ")";
        } catch (Throwable ignored) { }

        sb.append("=== PadKeyMap 诊断报告 ===\n");
        sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("App 版本: ").append(ver).append('\n');
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (device=").append(Build.DEVICE).append(")\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE)
          .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n\n");

        sb.append("[权限与后端]\n");
        sb.append("后端策略: ").append(Prefs.backendLabel(Prefs.backend(ctx))).append('\n');
        sb.append("当前生效后端: ").append(priv.activeBackendName()).append('\n');
        sb.append("Shizuku 运行: ").append(priv.shizukuAlive())
          .append(" / 已授权: ").append(priv.hasShizukuPermission()).append('\n');
        sb.append("Root 可用: ").append(priv.probeRootSync()).append('\n');
        sb.append("WRITE_SECURE_SETTINGS: ").append(priv.hasWriteSecureSettings()).append('\n');
        sb.append("方向键注入通道: ").append(priv.inputInjectStatus()).append("\n\n");

        sb.append("[引擎与映射]\n");
        sb.append("总开关: ").append(Prefs.enabled(ctx)).append('\n');
        sb.append("引擎就绪: ").append(ready)
          .append(" / 键盘独占: ").append(grabbed)
          .append(" / 运行后端: ").append(runningBackend).append('\n');
        sb.append("最近错误: ").append(lastError.isEmpty() ? "(无)" : lastError).append('\n');
        sb.append("预设模式: ").append(Presets.modeName(Prefs.mode(ctx)))
          .append(" / 规则数: ").append(Prefs.maps(ctx).size()).append('\n');
        sb.append("Meta 通道: ").append(metaChannel)
          .append(" / Win 键 evdev: ").append(winKeyEvdev).append("\n\n");

        sb.append("[系统输入法与无障碍]\n");
        try {
            String ime = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            String a11y = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            int a11yOn = Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            sb.append("当前输入法: ").append(ime).append('\n');
            sb.append("无障碍总开关: ").append(a11yOn).append('\n');
            sb.append("已启无障碍服务: ").append(a11y == null ? "(空)" : a11y).append("\n\n");
        } catch (Throwable t) {
            sb.append("读取 Settings.Secure 失败: ").append(t.getMessage()).append("\n\n");
        }

        if (priv.resolveActiveBackendBlocking() != PrivilegeManager.ACTIVE_NONE) {
            PrivilegeManager.ExecResult inputDump = priv.exec(
                    "dumpsys input 2>/dev/null | grep -A 8 -E 'PadKeyMap Virtual|Keyboard' | head -n 36",
                    4000L);
            sb.append("[虚拟键盘 / 输入设备摘要]\n");
            sb.append(inputDump.output.isEmpty() ? "(无输出)" : inputDump.output).append("\n\n");

            PrivilegeManager.ExecResult fdDump = priv.exec(
                    "P=$(pidof padkeymapd); if [ -n \"$P\" ]; then ls -l /proc/$P/fd 2>/dev/null | grep '/dev/input/' || echo '(未打开 input 节点)'; else echo '(padkeymapd 未运行)'; fi",
                    3000L);
            sb.append("[padkeymapd 已打开输入节点]\n");
            sb.append(fdDump.output.isEmpty() ? "(无输出)" : fdDump.output).append("\n\n");
        }

        sb.append("[padkeymapd 最近日志]\n");
        synchronized (recentDaemonLogs) {
            if (recentDaemonLogs.isEmpty()) {
                sb.append("(无)\n");
            } else {
                for (String l : recentDaemonLogs) sb.append(l).append('\n');
            }
        }
        return sb.toString();
    }
}
