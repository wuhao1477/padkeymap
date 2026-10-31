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

/**
 * 常驻前台服务 —— 保证引擎在后台也能正常工作。
 *
 * 为什么必须要有它：
 *   1. Android 13 的「后台进程冻结」（Cached Apps Freezer）会冻住后台 App，
 *      被冻住后引擎的输出没人处理、按键注入也停摆 → 表现就是"后台不能用"。
 *   2. 看门狗（自动重设输入法 + 无障碍服务）挂在 Activity 上，
 *      Activity 一被回收就停了。
 *
 * 前台服务有常驻通知，进程不会被冻结/回收。
 */
public class KeepAliveService extends Service {
    public static final String TAG = "PadKeyMap";
    private static final String CH_ID = "padkeymap_keepalive";
    private static final int NOTI_ID = 1001;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) { Log.w(TAG, "启动常驻服务失败", t); }
    }

    public static void stop(Context c) {
        try { c.stopService(new Intent(c, KeepAliveService.class)); } catch (Throwable ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        try {
            startForeground(NOTI_ID, buildNotification("引擎运行中"));
        } catch (Throwable t) { Log.w(TAG, "startForeground 失败", t); }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            running = true;
            ui.postDelayed(this::tick, 1500);
        }
        // 被系统杀掉后自动重启
        return START_STICKY;
    }

    /** 看门狗：拉起引擎 + 重设输入法与无障碍服务（系统会周期性重置它们） */
    private void tick() {
        try {
            UinputInjector inj = UinputInjector.get(this);
            if (inj != null) {
                if (inj.shizukuAlive() && inj.hasShizukuPermission() && !inj.isReady()) {
                    inj.start();                       // 引擎掉了就重新拉起
                }
                if (inj.isReady()) {
                    inj.autoConfigure();               // 输入法 + 无障碍服务
                    inj.setMaps(Prefs.maps(this));     // 重放映射表（防系统重置）
                    if (!inj.isGrabbed()) inj.send("A");   // 键盘没独占就重抓
                }
            }
            notify(buildNotification(inj != null && inj.isReady() ? "引擎运行中" : "等待 Shizuku 授权"));
        } catch (Throwable t) { Log.w(TAG, "tick", t); }
        ui.postDelayed(this::tick, 8000);
    }

    private void notify(Notification n) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTI_ID, n);
        } catch (Throwable ignored) { }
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
        running = false;
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
