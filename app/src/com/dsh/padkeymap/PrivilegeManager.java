package com.dsh.padkeymap;

import android.Manifest;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/**
 * 统一权限后端与系统特权桥接管理器。
 *
 * <p>职责：
 * <ol>
 *   <li><b>多后端抽象</b>：支持 Shizuku（免 Root）与可选 Root（su），自动/手动切换。</li>
 *   <li><b>事件驱动生命周期</b>：监听 Shizuku Binder 到达、断开与授权回调，立即通知服务与界面。</li>
 *   <li><b>Binder 直调输入注入</b>：优先通过 {@code ShizukuBinderWrapper + IInputManager.injectInputEvent}
 *       低延迟注入方向键（支持独立 DOWN/UP 与连发），不可用时自动平滑回落到 shell {@code input keyevent}。</li>
 *   <li><b>原生安全设置维护</b>：尝试通过特权一次授予 {@code WRITE_SECURE_SETTINGS}（重启永久有效），
 *       之后直接用 {@link Settings.Secure#putString} 增量合并无障碍服务与输入法，零子进程开销且不覆盖用户原有无障碍服务。</li>
 * </ol>
 */
public class PrivilegeManager {

    private static final String TAG = "PadKeyMap";
    public static final int PERM_REQ = 4210;

    public static final int ACTIVE_NONE    = 0;
    public static final int ACTIVE_SHIZUKU = 1;
    public static final int ACTIVE_ROOT    = 2;

    public static final String OUR_IME = "com.dsh.padkeymap/.PadKeyMapIme";
    public static final String OUR_A11Y = "com.dsh.padkeymap/com.dsh.padkeymap.RemapService";
    public static final String UU_PKG = "com.netease.uuremote";
    public static final String UU_A11Y =
            "com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService";

    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    private static final long ROOT_CACHE_TTL_MS = 15_000L;

    public interface StateListener {
        void onPrivilegeStateChanged();
    }

    public static final class ExecResult {
        public final boolean ok;
        public final int exitCode;
        public final String output;

        public ExecResult(boolean ok, int exitCode, String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }
    }

    private static PrivilegeManager sInstance;

    public static synchronized PrivilegeManager get(Context c) {
        if (sInstance == null) sInstance = new PrivilegeManager(c.getApplicationContext());
        return sInstance;
    }

    private final Context ctx;
    private final CopyOnWriteArraySet<StateListener> listeners = new CopyOnWriteArraySet<>();

    /** 专用于方向键注入的串行执行器：既不阻塞 padkeymapd 读线程，又严格保证按下/抬起顺序 */
    private final ExecutorService inputExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pm-input-inject");
        t.setDaemon(true);
        return t;
    });

    /** 专用于异步探测 Root 的单线程执行器 */
    private final ExecutorService probeExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pm-priv-probe");
        t.setDaemon(true);
        return t;
    });

    // Root 探测缓存（避免主线程阻塞）
    private volatile boolean rootAvailable = false;
    private volatile long lastRootProbeMs = 0L;
    private volatile boolean rootProbing = false;

    // IInputManager Binder 代理缓存
    private final Object inputBinderLock = new Object();
    private Object inputManagerProxy;
    private Method injectInputEventMethod;
    private boolean binderInputUnavailable = false;
    private volatile String binderInputStatus = "未初始化";

    // 方向键按下时间与重复计数（仅在 inputExec 单线程内访问）
    private final Map<Integer, Long> keyDownTimes = new HashMap<>();
    private final Map<Integer, Integer> keyRepeats = new HashMap<>();

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> {
        Log.i(TAG, "Shizuku Binder 已连接");
        resetInputBinder();
        notifyStateChanged();
    };

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> {
        Log.w(TAG, "Shizuku Binder 已断开");
        resetInputBinder();
        notifyStateChanged();
    };

    private final Shizuku.OnRequestPermissionResultListener permListener = (requestCode, grantResult) -> {
        if (requestCode != PERM_REQ) return;
        Log.i(TAG, "Shizuku 授权回调 grantResult=" + grantResult);
        resetInputBinder();
        notifyStateChanged();
    };

    private PrivilegeManager(Context c) {
        this.ctx = c;
        try {
            Shizuku.addBinderDeadListener(binderDeadListener);
            Shizuku.addRequestPermissionResultListener(permListener);
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        } catch (Throwable t) {
            Log.w(TAG, "注册 Shizuku 监听失败", t);
        }
        probeRootAsync(false);
    }

    public void addStateListener(StateListener l) {
        if (l != null) listeners.add(l);
    }

    public void removeStateListener(StateListener l) {
        if (l != null) listeners.remove(l);
    }

    public void notifyStateChanged() {
        for (StateListener l : listeners) {
            try {
                l.onPrivilegeStateChanged();
            } catch (Throwable ignored) { }
        }
    }

    // ==================== 后端检测 ====================

    public boolean shizukuAlive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean hasShizukuPermission() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public void requestShizukuPermission() {
        try {
            Shizuku.requestPermission(PERM_REQ);
        } catch (Throwable t) {
            Log.w(TAG, "requestShizukuPermission failed", t);
        }
    }

    /** 非阻塞读取 Root 缓存；若已过期则在后台刷新 */
    public boolean isRootAvailableCached() {
        if (SystemClock.elapsedRealtime() - lastRootProbeMs > ROOT_CACHE_TTL_MS) {
            probeRootAsync(false);
        }
        return rootAvailable;
    }

    public void probeRootAsync(boolean force) {
        if (rootProbing) return;
        if (!force && lastRootProbeMs > 0
                && SystemClock.elapsedRealtime() - lastRootProbeMs <= ROOT_CACHE_TTL_MS) {
            return;
        }
        rootProbing = true;
        probeExec.execute(() -> {
            try {
                boolean prev = rootAvailable;
                boolean cur = probeRootSync();
                if (prev != cur) notifyStateChanged();
            } finally {
                rootProbing = false;
            }
        });
    }

    /** 在工作线程执行一次短超时 su 探测 */
    public boolean probeRootSync() {
        boolean ok = false;
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb.length() < 512) sb.append(line).append('\n');
                }
            }
            if (p.waitFor(2, TimeUnit.SECONDS)) {
                ok = p.exitValue() == 0 && sb.toString().contains("uid=0");
            }
        } catch (Throwable ignored) {
            ok = false;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) { }
            }
        }
        rootAvailable = ok;
        lastRootProbeMs = SystemClock.elapsedRealtime();
        return ok;
    }

    /**
     * 解析当前生效的权限后端（非阻塞，适合 UI 渲染）。
     * 后台启动引擎时建议先 {@link #resolveActiveBackendBlocking()}。
     */
    public int activeBackend() {
        int pref = Prefs.backend(ctx);
        boolean shReady = hasShizukuPermission();
        if (pref == Prefs.BACKEND_SHIZUKU) {
            return shReady ? ACTIVE_SHIZUKU : ACTIVE_NONE;
        }
        if (pref == Prefs.BACKEND_ROOT) {
            return isRootAvailableCached() ? ACTIVE_ROOT : ACTIVE_NONE;
        }
        // AUTO：优先 Shizuku，Shizuku 不可用时回落 Root
        if (shReady) return ACTIVE_SHIZUKU;
        if (isRootAvailableCached()) return ACTIVE_ROOT;
        return ACTIVE_NONE;
    }

    /** 工作线程解析当前生效的权限后端（需要时同步探测一次 Root） */
    public int resolveActiveBackendBlocking() {
        int pref = Prefs.backend(ctx);
        boolean shReady = hasShizukuPermission();
        if (pref == Prefs.BACKEND_SHIZUKU) {
            return shReady ? ACTIVE_SHIZUKU : ACTIVE_NONE;
        }
        if (pref == Prefs.BACKEND_ROOT) {
            return probeRootSync() ? ACTIVE_ROOT : ACTIVE_NONE;
        }
        if (shReady) return ACTIVE_SHIZUKU;
        return probeRootSync() ? ACTIVE_ROOT : ACTIVE_NONE;
    }

    public String activeBackendName() {
        switch (activeBackend()) {
            case ACTIVE_SHIZUKU: return "Shizuku (shell)";
            case ACTIVE_ROOT:    return "Root (su)";
            default:             return "未就绪";
        }
    }

    // ==================== 进程启动与命令执行 ====================

    /** 以当前生效的特权后端启动一条持久 shell 命令（供 padkeymapd 使用） */
    public Process startPrivilegedProcess(String shellCmd, int backend) throws Exception {
        if (backend == ACTIVE_SHIZUKU) {
            return newShizukuProcess(new String[]{"sh", "-c", shellCmd});
        }
        if (backend == ACTIVE_ROOT) {
            return new ProcessBuilder("su", "-c", shellCmd)
                    .redirectErrorStream(true)
                    .start();
        }
        throw new IllegalStateException("没有可用的权限后端（Shizuku 未授权且未检测到 Root）");
    }

    /** 执行短命令并返回退出码与合并输出 */
    public ExecResult exec(String shellCmd, long timeoutMs) {
        int backend = resolveActiveBackendBlocking();
        if (backend == ACTIVE_NONE) {
            return new ExecResult(false, -1, "无可用权限后端");
        }
        Process p = null;
        try {
            String cmdWithErr = "(" + shellCmd + ") 2>&1";
            p = startPrivilegedProcess(cmdWithErr, backend);
            if (p == null) return new ExecResult(false, -1, "进程启动返回 null");

            final Process proc = p;
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (out.length() < 32768) {
                            if (out.length() > 0) out.append('\n');
                            out.append(line);
                        }
                    }
                } catch (Throwable ignored) { }
            }, "pm-exec-out");
            reader.setDaemon(true);
            reader.start();

            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                try { p.destroy(); } catch (Throwable ignored) { }
                return new ExecResult(false, -2, "命令超时（" + timeoutMs + "ms）");
            }
            reader.join(500);
            int code = p.exitValue();
            return new ExecResult(code == 0, code, out.toString().trim());
        } catch (Throwable t) {
            return new ExecResult(false, -1, String.valueOf(t.getMessage()));
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) { }
            }
        }
    }

    private static Process newShizukuProcess(String[] cmd) throws Exception {
        Method np = Shizuku.class.getDeclaredMethod(
                "newProcess", String[].class, String[].class, String.class);
        np.setAccessible(true);
        return (Process) np.invoke(null, cmd, null, null);
    }

    // ==================== Binder 直调 IInputManager（低延迟方向键） ====================

    private void resetInputBinder() {
        synchronized (inputBinderLock) {
            inputManagerProxy = null;
            injectInputEventMethod = null;
            binderInputUnavailable = false;
            binderInputStatus = "待初始化";
        }
    }

    public String inputInjectStatus() {
        return binderInputStatus;
    }

    /**
     * 注入单个按键事件（主要用于虚拟键盘不能声明的四个方向键）。
     *
     * <p>优先走 Shizuku Binder 直调 {@code IInputManager.injectInputEvent}（毫秒级延迟，
     * 完整支持按下、长按重复与抬起）；若处于 Root 模式或隐藏 API 不可达，则自动回落到
     * shell {@code input keyevent}。
     */
    public void injectKeyAsync(int androidKeyCode, int scanCode, int evdevValue) {
        if (androidKeyCode <= 0) return;
        inputExec.execute(() -> {
            boolean down = evdevValue != 0;
            boolean isRepeat = evdevValue == 2;
            if (tryInjectViaBinder(androidKeyCode, scanCode, down, isRepeat)) {
                return;
            }
            // 回落路径：input keyevent 自带按下+抬起，仅首次按下触发一次
            if (evdevValue == 1) {
                exec("input keyevent " + androidKeyCode, 2000L);
            }
        });
    }

    private boolean tryInjectViaBinder(int androidKeyCode, int scanCode, boolean down, boolean isRepeat) {
        if (!hasShizukuPermission()) {
            binderInputStatus = activeBackend() == ACTIVE_ROOT
                    ? "Shell fallback（Root 模式）" : "未就绪";
            return false;
        }
        Object mgr;
        Method m;
        synchronized (inputBinderLock) {
            if (binderInputUnavailable) return false;
            if (inputManagerProxy == null || injectInputEventMethod == null) {
                if (!initInputBinderLocked()) {
                    binderInputUnavailable = true;
                    return false;
                }
            }
            mgr = inputManagerProxy;
            m = injectInputEventMethod;
        }

        try {
            long now = SystemClock.uptimeMillis();
            long downTime;
            int repeat;
            int action;
            if (down) {
                action = KeyEvent.ACTION_DOWN;
                Long prev = keyDownTimes.get(androidKeyCode);
                if (isRepeat && prev != null) {
                    downTime = prev;
                    repeat = keyRepeats.getOrDefault(androidKeyCode, 0) + 1;
                } else {
                    downTime = now;
                    repeat = 0;
                    keyDownTimes.put(androidKeyCode, downTime);
                }
                keyRepeats.put(androidKeyCode, repeat);
            } else {
                action = KeyEvent.ACTION_UP;
                Long prev = keyDownTimes.remove(androidKeyCode);
                keyRepeats.remove(androidKeyCode);
                downTime = prev != null ? prev : now;
                repeat = 0;
            }

            KeyEvent ev = new KeyEvent(
                    downTime, now, action, androidKeyCode, repeat,
                    0, KeyCharacterMap.VIRTUAL_KEYBOARD, scanCode,
                    0, InputDevice.SOURCE_KEYBOARD);
            Object res = m.invoke(mgr, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
            boolean ok = Boolean.TRUE.equals(res);
            if (ok) {
                binderInputStatus = "Binder (IInputManager)";
                return true;
            }
            binderInputStatus = "Shell fallback（injectInputEvent 返回 false）";
            return false;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, "Binder injectInputEvent 失败，回落到 shell input keyevent", cause);
            synchronized (inputBinderLock) {
                inputManagerProxy = null;
                injectInputEventMethod = null;
                binderInputUnavailable = true;
                binderInputStatus = "Shell fallback（" + cause.getClass().getSimpleName() + "）";
            }
            return false;
        }
    }

    private boolean initInputBinderLocked() {
        try {
            IBinder raw = SystemServiceHelper.getSystemService(Context.INPUT_SERVICE);
            if (raw == null) {
                binderInputStatus = "Shell fallback（找不到 input 服务）";
                return false;
            }
            IBinder wrapped = new ShizukuBinderWrapper(raw);
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            Object mgr = asInterface.invoke(null, wrapped);
            if (mgr == null) {
                binderInputStatus = "Shell fallback（asInterface 返回 null）";
                return false;
            }
            Method inject = mgr.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
            inject.setAccessible(true);
            inputManagerProxy = mgr;
            injectInputEventMethod = inject;
            binderInputStatus = "Binder (IInputManager)";
            Log.i(TAG, "IInputManager Binder 代理初始化成功");
            return true;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, "初始化 IInputManager Binder 失败，将使用 shell 回落", cause);
            binderInputStatus = "Shell fallback（" + cause.getClass().getSimpleName() + "）";
            return false;
        }
    }

    // ==================== WRITE_SECURE_SETTINGS 与增量配置 ====================

    public boolean hasWriteSecureSettings() {
        try {
            return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 尝试通过当前特权后端授予自身 {@code WRITE_SECURE_SETTINGS}。
     * 一旦授予即重启永久保留，之后修改输入法与无障碍服务不再需要每次 fork shell。
     */
    public boolean tryGrantWriteSecureSettings() {
        if (hasWriteSecureSettings()) return true;
        ExecResult r = exec(
                "pm grant " + shellQuote(ctx.getPackageName())
                        + " android.permission.WRITE_SECURE_SETTINGS",
                5000L);
        if (r.ok && hasWriteSecureSettings()) {
            Log.i(TAG, "已自动授予 WRITE_SECURE_SETTINGS（重启永久有效）");
            return true;
        }
        return false;
    }

    /**
     * 幂等、增量维护输入法与无障碍服务：
     * <ul>
     *   <li>保留设备中用户已启用的其他无障碍服务，只补齐缺失的本 App 服务与已安装的远控服务。</li>
     *   <li>若已有 {@code WRITE_SECURE_SETTINGS}，直接原生写 {@link Settings.Secure}，零子进程开销。</li>
     *   <li>否则回落到特权 shell 命令。</li>
     * </ul>
     */
    public void ensureImeAndA11y() {
        boolean canWriteNative = hasWriteSecureSettings();
        if (!canWriteNative && activeBackend() != ACTIVE_NONE) {
            canWriteNative = tryGrantWriteSecureSettings();
        }
        if (!canWriteNative && resolveActiveBackendBlocking() == ACTIVE_NONE) {
            return;
        }

        ContentResolver cr = ctx.getContentResolver();
        try {
            // 1) 输入法：增量确保 OUR_IME 已启用并设为默认
            String curIme = Settings.Secure.getString(cr, Settings.Secure.DEFAULT_INPUT_METHOD);
            if (!OUR_IME.equals(curIme)) {
                if (canWriteNative) {
                    String enabledImes = Settings.Secure.getString(cr, Settings.Secure.ENABLED_INPUT_METHODS);
                    String mergedImes = mergeColonList(enabledImes, OUR_IME);
                    if (!TextUtils.equals(enabledImes, mergedImes)) {
                        Settings.Secure.putString(cr, Settings.Secure.ENABLED_INPUT_METHODS, mergedImes);
                    }
                    Settings.Secure.putString(cr, Settings.Secure.DEFAULT_INPUT_METHOD, OUR_IME);
                } else {
                    exec("ime enable " + shellQuote(OUR_IME) + " && ime set " + shellQuote(OUR_IME), 5000L);
                }
                Log.i(TAG, "自动配置：输入法 " + curIme + " → " + OUR_IME
                        + (canWriteNative ? "（原生）" : "（shell）"));
            }

            // 2) 无障碍服务：增量补齐本 App + 已安装的 UU 远程，绝不覆盖用户其他服务
            String curA11y = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            List<String> required = new ArrayList<>();
            required.add(OUR_A11Y);
            if (isPackageInstalled(UU_PKG)) {
                required.add(UU_A11Y);
            }
            String mergedA11y = mergeA11yServices(curA11y, required);
            int a11yEnabled = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0);

            boolean listChanged = !TextUtils.equals(curA11y, mergedA11y);
            if (listChanged || a11yEnabled != 1) {
                if (canWriteNative) {
                    if (listChanged) {
                        Settings.Secure.putString(
                                cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, mergedA11y);
                    }
                    if (a11yEnabled != 1) {
                        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                    }
                } else {
                    StringBuilder cmd = new StringBuilder();
                    if (listChanged) {
                        cmd.append("settings put secure enabled_accessibility_services ")
                           .append(shellQuote(mergedA11y));
                    }
                    if (a11yEnabled != 1) {
                        if (cmd.length() > 0) cmd.append(" && ");
                        cmd.append("settings put secure accessibility_enabled 1");
                    }
                    exec(cmd.toString(), 5000L);
                }
                Log.i(TAG, "自动配置：增量更新无障碍服务"
                        + (canWriteNative ? "（原生）" : "（shell）"));
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureImeAndA11y 失败", t);
        }
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 冒号分隔列表保序增量追加（用于 enabled_input_methods） */
    static String mergeColonList(String current, String toAdd) {
        List<String> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (current != null && !current.isEmpty()) {
            for (String s : current.split(":")) {
                String t = s.trim();
                if (!t.isEmpty() && seen.add(t)) items.add(t);
            }
        }
        if (toAdd != null && !toAdd.isEmpty() && seen.add(toAdd)) {
            items.add(toAdd);
        }
        return TextUtils.join(":", items);
    }

    /** 无障碍服务保序去重增量合并（兼容短类名 pkg/.Cls 与全类名 pkg/pkg.Cls） */
    static String mergeA11yServices(String current, List<String> required) {
        List<String> items = new ArrayList<>();
        Set<String> normalizedSeen = new HashSet<>();
        if (current != null && !current.isEmpty()) {
            for (String s : current.split(":")) {
                String t = s.trim();
                if (t.isEmpty()) continue;
                String norm = normalizeComponent(t);
                if (normalizedSeen.add(norm)) items.add(t);
            }
        }
        for (String req : required) {
            if (req == null || req.isEmpty()) continue;
            String norm = normalizeComponent(req);
            if (normalizedSeen.add(norm)) items.add(req);
        }
        return TextUtils.join(":", items);
    }

    private static String normalizeComponent(String raw) {
        ComponentName cn = ComponentName.unflattenFromString(raw);
        return cn != null ? cn.flattenToString() : raw;
    }

    public static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
