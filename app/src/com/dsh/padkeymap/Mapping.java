package com.dsh.padkeymap;

import java.util.ArrayList;
import java.util.List;

/** 一条映射规则：源键组合 → 目标键组合（全部以 Linux evdev 码存储） */
public class Mapping {
    public int[] from;      // evdev 码（有序，最后一个视为触发键）
    public int[] to;        // evdev 码
    public boolean consume;
    /** 非 0 时表示这条规则按 MSC_SCAN（HID usage）匹配，而不是 evdev 码 */
    public int scan = 0;

    public Mapping(int[] from, int[] to, boolean consume) {
        this.from = from; this.to = to; this.consume = consume;
    }

    private static String nm(int ev) {
        int ac = EvdevMap.toAndroid(ev);
        return ac > 0 ? KeyNames.name(ac) : ("evdev " + ev);
    }

    public String fromText() {
        if (scan != 0) return "HID usage 0x" + Integer.toHexString(scan) + "（语言切换键）";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < from.length; i++) { if (i > 0) sb.append(" + "); sb.append(nm(from[i])); }
        return sb.toString();
    }
    public String toText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < to.length; i++) { if (i > 0) sb.append(" + "); sb.append(nm(to[i])); }
        return sb.toString();
    }

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < from.length; i++) { if (i > 0) sb.append(','); sb.append(from[i]); }
        sb.append('|');
        for (int i = 0; i < to.length; i++) { if (i > 0) sb.append(','); sb.append(to[i]); }
        sb.append('|').append(consume ? 1 : 0).append('|').append(scan);
        return sb.toString();
    }

    public static Mapping parse(String s) {
        try {
            String[] p = s.split("\\|");
            Mapping m = new Mapping(parseArr(p[0]), parseArr(p[1]), "1".equals(p[2]));
            if (p.length > 3) m.scan = Integer.parseInt(p[3].trim());
            return m;
        } catch (Exception e) { return null; }
    }
    private static int[] parseArr(String s) {
        String[] p = s.split(",");
        int[] a = new int[p.length];
        for (int i = 0; i < p.length; i++) a[i] = Integer.parseInt(p[i].trim());
        return a;
    }

    public boolean containsFrom(int ev) {
        for (int c : from) if (c == ev) return true;
        return false;
    }
    public boolean matches(List<Integer> held) {
        if (held.size() != from.length) return false;
        for (int c : from) if (!held.contains(c)) return false;
        return true;
    }
    public boolean isPrefixOf(List<Integer> held) {
        if (held.size() >= from.length) return false;
        for (int c : held) if (!containsFrom(c)) return false;
        return true;
    }

    public static String comboText(List<Integer> evdev) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < evdev.size(); i++) { if (i > 0) sb.append(" + "); sb.append(nm(evdev.get(i))); }
        return sb.toString();
    }
    public static int[] toArr(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }
}
