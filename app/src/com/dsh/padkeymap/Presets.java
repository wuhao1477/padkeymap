package com.dsh.padkeymap;

import java.util.ArrayList;
import java.util.List;

/** 内置 Windows / macOS 适配方案（evdev 码） */
public class Presets {

    public static final int MODE_MACOS   = 0;
    public static final int MODE_WINDOWS = 1;
    public static final int MODE_CUSTOM  = 2;
    /** 数据版本，升级时自动重刷预设 */
    public static final int SCHEMA = 10;

    /** 语言切换键的 HID 消费页 usage（keylayout: key usage 0x0c0390 LANGUAGE_SWITCH） */
    public static final int SCAN_LANGUAGE = 0x000c0390;

    /* 常用 evdev 码 */
    public static final int EV_LEFTCTRL = 29, EV_RIGHTCTRL = 97;
    public static final int EV_LEFTALT = 56, EV_RIGHTALT = 100;
    public static final int EV_LEFTMETA = 125, EV_RIGHTMETA = 126;
    public static final int EV_LEFTSHIFT = 42, EV_RIGHTSHIFT = 54;

    public static String modeName(int mode) {
        switch (mode) {
            case MODE_MACOS:   return "macOS 方案";
            case MODE_WINDOWS: return "Windows 方案";
            default:           return "自定义";
        }
    }

    /** macOS：只把「语言切换键」映射成 Win/⌘；Ctrl / Alt / Shift 一律保持原样 */
    public static List<Mapping> macOS() {
        List<Mapping> l = new ArrayList<>();
        // 语言切换键 → Win/⌘（靠 MSC_SCAN 匹配，它的 evdev 码是 KEY_UNKNOWN）
        Mapping lang = new Mapping(new int[]{0}, new int[]{EV_LEFTMETA}, true);
        lang.scan = SCAN_LANGUAGE;
        l.add(lang);
        // 外接键盘上真实的 Win 键：系统会吞掉，必须走桥接/直投通道才能到 App
        l.add(new Mapping(new int[]{EV_LEFTMETA},  new int[]{EV_LEFTMETA},  true));
        l.add(new Mapping(new int[]{EV_RIGHTMETA}, new int[]{EV_RIGHTMETA}, true));
        return l;
    }

    /** Windows：只把「语言切换键」映射成 Win；Ctrl / Alt 保持原样 */
    public static List<Mapping> windows() {
        List<Mapping> l = new ArrayList<>();
        Mapping lang = new Mapping(new int[]{0}, new int[]{EV_LEFTMETA}, true);
        lang.scan = SCAN_LANGUAGE;
        l.add(lang);
        l.add(new Mapping(new int[]{EV_LEFTMETA},  new int[]{EV_LEFTMETA},  true));
        l.add(new Mapping(new int[]{EV_RIGHTMETA}, new int[]{EV_RIGHTMETA}, true));
        return l;
    }

    public static List<Mapping> forMode(int mode) {
        if (mode == MODE_MACOS)   return macOS();
        if (mode == MODE_WINDOWS) return windows();
        return new ArrayList<>();
    }
}
