package com.dsh.padkeymap;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 进程内共享的实时按键日志 + 捕捉状态 */
public class KeyLog {
    public static class Entry {
        public final String time;
        public final String text;
        Entry(String t, String x) { time = t; text = x; }
    }

    private static final int MAX = 300;
    private static final List<Entry> BUF = new ArrayList<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static volatile Runnable listener;

    public static void add(String text) {
        synchronized (BUF) {
            BUF.add(new Entry(FMT.format(new Date()), text));
            if (BUF.size() > MAX) BUF.remove(0);
        }
        Runnable r = listener;
        if (r != null) r.run();
    }

    public static List<Entry> snapshot() {
        synchronized (BUF) { return new ArrayList<>(BUF); }
    }

    public static void clear() { synchronized (BUF) { BUF.clear(); } }

    public static void setListener(Runnable r) { listener = r; }

    // ---------- 捕捉模式 ----------
    public static volatile boolean capturing = false;
    public static volatile boolean captureTarget = false;   // false=捕源键 true=捕目标键
    public static final List<Integer> captured = new ArrayList<>();
    public static volatile Runnable captureDone;
    /** 捕捉模式：只记录，不做映射 */
    public static volatile boolean passThrough = false;
}
