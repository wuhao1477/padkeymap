package com.dsh.padkeymap;

import java.util.List;

/**
 * 一条映射规则：源键组合 → 目标键组合。
 *
 * <p>键值一律用 Linux evdev 码（不是 Android keycode）—— 映射发生在
 * {@code padkeymapd} 的 evdev 层，早于系统 InputReader。
 *
 * <p>匹配有两种方式：
 * <ul>
 *   <li>{@link #from} 非空 —— 按 evdev 码匹配（普通规则）</li>
 *   <li>{@link #scan} 非 0 —— 按 MSC_SCAN（HID usage）匹配。语言切换键走这条：
 *       keylayout 里是 {@code key usage 0x0c0390 LANGUAGE_SWITCH}，
 *       它的 evdev 码是无意义的 KEY_UNKNOWN，真身只在 MSC_SCAN 里</li>
 * </ul>
 */
public class Mapping {

    /** 源键 evdev 码（有序；scan 规则下为空数组） */
    public int[] from;
    /** 目标键 evdev 码 */
    public int[] to;
    /** 命中后是否吞掉源键（不转发给系统） */
    public boolean consume;
    /** 非 0 时按 MSC_SCAN（HID usage）匹配，而不是 evdev 码 */
    public int scan = 0;

    public Mapping(int[] from, int[] to, boolean consume) {
        this.from = from;
        this.to = to;
        this.consume = consume;
    }

    /** evdev 码 → 可读名 */
    private static String nm(int ev) {
        int ac = EvdevMap.toAndroid(ev);
        return ac > 0 ? KeyNames.name(ac) : ("evdev " + ev);
    }

    /** 源键的可读描述（界面显示用） */
    public String fromText() {
        if (scan != 0) return "HID usage 0x" + Integer.toHexString(scan) + "（语言切换键）";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < from.length; i++) {
            if (i > 0) sb.append(" + ");
            sb.append(nm(from[i]));
        }
        return sb.toString();
    }

    /** 目标键的可读描述（界面显示用） */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < to.length; i++) {
            if (i > 0) sb.append(" + ");
            sb.append(nm(to[i]));
        }
        return sb.toString();
    }

    // ---------- 序列化：f1,f2|t1,t2|consume|scan ----------

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < from.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(from[i]);
        }
        sb.append('|');
        for (int i = 0; i < to.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(to[i]);
        }
        sb.append('|').append(consume ? 1 : 0).append('|').append(scan);
        return sb.toString();
    }

    /** 解析失败返回 null（旧格式/脏数据直接跳过，不炸） */
    public static Mapping parse(String s) {
        try {
            String[] p = s.split("\\|");
            Mapping m = new Mapping(parseArr(p[0]), parseArr(p[1]), "1".equals(p[2]));
            if (p.length > 3) m.scan = Integer.parseInt(p[3].trim());
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    private static int[] parseArr(String s) {
        if (s == null || s.trim().isEmpty()) return new int[0];
        String[] p = s.split(",");
        int[] a = new int[p.length];
        for (int i = 0; i < p.length; i++) a[i] = Integer.parseInt(p[i].trim());
        return a;
    }

    /** evdev 码列表的可读描述（界面显示用） */
    public static String comboText(List<Integer> evdev) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < evdev.size(); i++) {
            if (i > 0) sb.append(" + ");
            sb.append(nm(evdev.get(i)));
        }
        return sb.toString();
    }

    /** List<Integer> → int[]（免装箱的转换点） */
    public static int[] toArr(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }
}
