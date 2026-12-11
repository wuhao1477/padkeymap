package com.dsh.padkeymap;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 常驻前台服务 & 唯一后台状态协调器（单看门狗）。
 *
 * <p>相比早期版本在 {@code MainActivity} 和 {@code KeepAliveService} 两处各挂一个主线程看门狗，
 * 现在所有启停、看门狗与 Shizuku 事件恢复统一收口到这里，通过单线程串行执行器 +
 * 代际计数（generation）协调，解决三个问题：
 * <ol>
 *   <li>避免双看门狗并发抢锁或重复下发 {@code EVIOCGRAB}。</li>
 *   <li>严禁在主线程执行 {@code start()} / shell 命令，彻底消除 UI 卡顿或 ANR 风险。</li>
 *   <li>严格遵守 {@link Prefs#enabled(Context)}：用户关闭总开关后立刻停引擎，绝不再私自重拉。</li>
 * </ol>
 */
public class KeepAliveService extends Service implements PrivilegeManager.StateListener {
    public static final String TAG = "PadKeyMap";
    private static final String CH_ID = "padkeymap_keepalive";
    private static final int NOTI_ID = 1001;
    private static final long WATCHDOG_INTERVAL_MS = 8000L;

    public static final String ACTION_SYNC = "com.dsh.padkeymap.ACTION_SYNC";
    public static final String ACTION_RESTART = "com.dsh.padkeymap.ACTION_RESTART";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pm-keepalive-coord");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong generation = new AtomicLong(0L);
    private volatile boolean scheduled = false;

    public static void start(Context c) {
        sendAction(c, ACTION_SYNC);
    }

    public static void syncNow(Context c) {
        sendAction(c, ACTION_SYNC);
    }

    public static void restartEngine(Context c) {
        sendAction(c, ACTION_RESTART);
    }

    private static void sendAction(Context c, String action) {
        try {
            Intent i = new Intent(c, KeepAliveService.class);
            i.setAction(action);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "启动/同步常驻服务失败: " + action, t);
        }
    }

    public static void stop(Context c) {
        try { c.stopService(new Intent(c, KeepAliveService.class)); } catch (Throwable ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        try {
            startForeground(NOTI_ID, buildNotification("正在初始化…"));
        } catch (Throwable t) {
            Log.w(TAG, "startForeground 失败", t);
        }
        PrivilegeManager.get(this).addStateListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean forceRestart = intent != null && ACTION_RESTART.equals(intent.getAction());
        scheduleReconcile(forceRestart);
        if (!scheduled) {
            scheduled = true;
            ui.postDelayed(this::onWatchdogTick, WATCHDOG_INTERVAL_MS);
        }
        return START_STICKY;
    }

    /** Shizuku 连接、断开或授权回调：立即异步重调，不必等 8 秒看门狗 */
    @Override
    public void onPrivilegeStateChanged() {
        scheduleReconcile(false);
    }

    private void onWatchdogTick() {
        if (!scheduled) return;
        scheduleReconcile(false);
        ui.postDelayed(this::onWatchdogTick, WATCHDOG_INTERVAL_MS);
    }

    private void scheduleReconcile(boolean forceRestart) {
        final long gen = generation.incrementAndGet();
        worker.execute(() -> reconcile(gen, forceRestart));
    }

    private void reconcile(long gen, boolean forceRestart) {
        try {
            UinputInjector inj = UinputInjector.get(this);
            PrivilegeManager priv = PrivilegeManager.get(this);

            // 1) 总开关关闭：立即停止引擎，不修改系统设置
            if (!Prefs.enabled(this)) {
                if (inj.isReady()) inj.stop();
                notifyStatus("映射已停用");
                return;
            }

            // 2) 检查后端策略是否与当前运行的引擎匹配
            int active = priv.resolveActiveBackendBlocking();
            if (generation.get() != gen && !forceRestart) return;

            if (active == PrivilegeManager.ACTIVE_NONE) {
                // 即使暂无特权后端，若之前已授予 WRITE_SECURE_SETTINGS 仍可原生维护配置
                if (priv.hasWriteSecureSettings()) {
                    inj.autoConfigure();
                }
                if (inj.isReady()) inj.stop();
                notifyStatus(Prefs.backend(this) == Prefs.BACKEND_ROOT
                        ? "等待 Root 权限" : "等待 Shizuku 授权");
                return;
            }

            boolean backendChanged = inj.isReady() && inj.runningBackend() != active;
            if (forceRestart || backendChanged || !inj.isReady()) {
                if (forceRestart || backendChanged) inj.stop();
                boolean ok = inj.start();
                if (ok) {
                    inj.grabAuto();
                    try { Thread.sleep(350); } catch (InterruptedException ignored) { }
                    inj.setMaps(Prefs.maps(this));
                }
            } else {
                inj.autoConfigure();
                if (!inj.isGrabbed()) {
                    inj.grabAuto();
                    inj.setMaps(Prefs.maps(this));
                }
            }

            if (inj.isReady()) {
                String tag = active == PrivilegeManager.ACTIVE_ROOT ? "Root" : "Shizuku";
                notifyStatus("引擎运行中（" + tag + (inj.isGrabbed() ? " · 已独占" : " · 待独占") + "）");
            } else {
                String err = inj.lastError();
                notifyStatus(err.isEmpty() ? "引擎未就绪" : "引擎异常：" + err);
            }
        } catch (Throwable t) {
            Log.w(TAG, "reconcile 异常", t);
        }
    }

    private void notifyStatus(String text) {
        ui.post(() -> {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTI_ID, buildNotification(text));
            } catch (Throwable ignored) { }
        });
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, "键盘映射引擎",
                NotificationManager.IMPORTANCE_MIN);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("PadKeyMap")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        scheduled = false;
        ui.removeCallbacksAndMessages(null);
        PrivilegeManager.get(this).removeStateListener(this);
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
