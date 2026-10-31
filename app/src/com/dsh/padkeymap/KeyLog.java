package com.dsh.padkeymap;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 进程内共享的实时按键日志 + 按键捕捉状态。
 *
 * <p>写入方有多个（引擎回调、无障碍服务、注入器），读取方是主界面的日志窗口，
 * 所以所有访问都走同步块。
 */
public class KeyLog {

    /**
     * 一条日志。
     *
     * <p>{@link #seq} 是单调递增序号 —— 界面靠它做「增量渲染」：
     * 缓冲区满了之后会从头部丢弃，下标会整体前移，所以下标不能当游标用，
     * 只有 seq 是稳定的。
     */
    public static class Entry {
        public final long seq;
        public final String time;
        public final String text;
        Entry(long s, String t, String x) { seq = s; time = t; text = x; }
    }

    private static final int MAX = 300;
    private static final List<Entry> BUF = new ArrayList<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static volatile Runnable listener;
    private static long SEQ = 0;

    public static void add(String text) {
        synchronized (BUF) {
            BUF.add(new Entry(++SEQ, FMT.format(new Date()), text));
            if (BUF.size() > MAX) BUF.remove(0);
        }
        Runnable r = listener;
        if (r != null) r.run();
    }

    /** 最新一条的序号；缓冲区为空时返回 0 */
    public static long lastSeq() {
        synchronized (BUF) { return BUF.isEmpty() ? 0 : BUF.get(BUF.size() - 1).seq; }
    }

    public static List<Entry> snapshot() {
        synchronized (BUF) { return new ArrayList<>(BUF); }
    }

    public static void clear() { synchronized (BUF) { BUF.clear(); } }

    public static void setListener(Runnable r) { listener = r; }

    // ---------- 按键捕捉（主界面「捕捉源键/目标键」用）----------

    /** 是否处于捕捉模式 */
    public static volatile boolean capturing = false;
    /** false = 捕源键，true = 捕目标键 */
    public static volatile boolean captureTarget = false;
    /**
     * 无障碍层捕捉到的 Android keycode。
     *
     * <p>只作旁证：主力捕捉走 evdev 引擎（能拿到语言切换键这种 Android
     * keycode = -1 的键）。引擎没独占成功时，这里的记录可以用来判断
     * 「键到底有没有到系统」。
     */
    public static final List<Integer> captured = new ArrayList<>();
}
