package com.dsh.padkeymap;

import java.util.ArrayList;
import java.util.List;

/**
 * 内置适配方案（全部用 Linux evdev 码）。
 *
 * <p>核心问题：<b>键盘习惯是跟着人走的，不是跟着系统走的。</b>
 * <ul>
 *   <li>Windows 习惯的人：复制粘贴按 <b>Ctrl+C/V</b>，开始菜单是 <b>Win</b> 键</li>
 *   <li>macOS 习惯的人：复制粘贴按 <b>⌘+C/V</b>，⌘ 在空格左边</li>
 * </ul>
 * 所以同一个物理键在不同被控系统上该产出不同的键 —— 这就是「方案」的由来。
 *
 * <table border="1">
 *   <tr><th>方案</th><th>Ctrl</th><th>Win/⌘ 键</th><th>语言切换键</th></tr>
 *   <tr><td>{@link #MODE_WINDOWS}</td><td>Ctrl</td><td>Win</td><td>Win</td></tr>
 *   <tr><td>{@link #MODE_MACOS}</td><td>Ctrl</td><td>⌘</td><td>⌘</td></tr>
 *   <tr><td>{@link #MODE_MACOS_WINHABIT}</td><td><b>⌘</b></td><td><b>Ctrl</b></td><td>⌘</td></tr>
 * </table>
 *
 * <p>{@code MODE_MACOS_WINHABIT} 就是 macOS 系统设置「键盘 → 修饰键」那页的
 * <i>Control 键 → ⌘ Command 键</i> / <i>Command 键 → ^ Control 键</i> 互换，
 * 只不过做在平板侧 —— 好处是不用改被控端，也不受 macOS「按设备分别设置」
 * 的限制（UU远程 的虚拟键盘在被控端是另一个设备，那边的设置管不到它）。
 */
public class Presets {

    public static final int MODE_MACOS          = 0;
    public static final int MODE_WINDOWS        = 1;
    public static final int MODE_MACOS_WINHABIT = 2;
    public static final int MODE_CUSTOM         = 3;

    /** 数据结构版本。预设语义一变就 +1，旧数据自动重刷（见 {@link Prefs}） */
    public static final int SCHEMA = 11;

    /** 语言切换键的 HID 消费页 usage（keylayout 里是 {@code key usage 0x0c0390 LANGUAGE_SWITCH}） */
    public static final int SCAN_LANGUAGE = 0x000c0390;

    /* 常用 evdev 码 */
    public static final int EV_LEFTCTRL  = 29, EV_RIGHTCTRL  = 97;
    public static final int EV_LEFTALT   = 56, EV_RIGHTALT   = 100;
    public static final int EV_LEFTMETA  = 125, EV_RIGHTMETA = 126;
    public static final int EV_LEFTSHIFT = 42, EV_RIGHTSHIFT = 54;

    /** 界面单选项的短标题（顺序与 MODE_* 一致） */
    public static final String[] MODE_TITLES = {
        "macOS",
        "Windows",
        "macOS（Windows 键位习惯）",
        "自定义",
    };

    /** 界面单选项的一句话说明 */
    public static final String[] MODE_SUBTITLES = {
        "Ctrl 不动，语言切换键当 ⌘",
        "一切照旧，语言切换键当 Win",
        "Ctrl 变 ⌘、Win 变 Ctrl —— 用 Windows 肌肉记忆控 Mac",
        "你自己配的规则，不受预设影响",
    };

    /**
     * 方案的键位摘要，用来在卡片上画一张小对照表。
     * 每项是 {@code {物理键, 产出}}。
     */
    public static String[][] modeMap(int mode) {
        switch (mode) {
            case MODE_WINDOWS:
                return new String[][]{
                        {"Ctrl", "Ctrl"},
                        {"Win", "Win"},
                        {"Alt", "Alt"}};
            case MODE_MACOS:
                return new String[][]{
                        {"Ctrl", "Ctrl"},
                        {"Win", "⌘"},
                        {"Alt", "⌥"}};
            case MODE_MACOS_WINHABIT:
                return new String[][]{
                        {"Ctrl", "⌘"},
                        {"Win", "Ctrl"},
                        {"Alt", "⌥"}};
            default:
                return new String[0][];
        }
    }

    public static String modeName(int mode) {
        switch (mode) {
            case MODE_MACOS:          return "macOS 方案";
            case MODE_WINDOWS:        return "Windows 方案";
            case MODE_MACOS_WINHABIT: return "macOS 方案（Windows 键位习惯）";
            default:                  return "自定义";
        }
    }

    /** 语言切换键 → 目标键。靠 MSC_SCAN 匹配，它的 evdev 码是无意义的 KEY_UNKNOWN */
    private static Mapping langKey(int target) {
        Mapping m = new Mapping(new int[]{0}, new int[]{target}, true);
        m.scan = SCAN_LANGUAGE;
        return m;
    }

    /**
     * 外接键盘上真实的 Win/⌘ 键 → 目标键。
     * 系统会吞掉 {@code KEYCODE_META_*}，必须 consume=true 走桥接/直投通道才能送到 App。
     */
    private static void addMetaKeys(List<Mapping> l, int target) {
        l.add(new Mapping(new int[]{EV_LEFTMETA},  new int[]{target}, true));
        l.add(new Mapping(new int[]{EV_RIGHTMETA}, new int[]{target}, true));
    }

    /** Windows：一切照旧。Ctrl 是 Ctrl，语言切换键是 Win */
    public static List<Mapping> windows() {
        List<Mapping> l = new ArrayList<>();
        l.add(langKey(EV_LEFTMETA));
        addMetaKeys(l, EV_LEFTMETA);
        return l;
    }

    /**
     * macOS：Ctrl 保持 Ctrl，语言切换键给 ⌘。
     * 适合本来就习惯 Mac 键位的人 —— 语言切换键正好落在 ⌘ 该在的位置。
     */
    public static List<Mapping> macOS() {
        List<Mapping> l = new ArrayList<>();
        l.add(langKey(EV_LEFTMETA));
        addMetaKeys(l, EV_LEFTMETA);
        return l;
    }

    /**
     * macOS + Windows 键位习惯：把 Windows 的修饰键布局原样搬到 Mac 上。
     *
     * <table border="1">
     *   <tr><th>Windows 键盘</th><th>Mac 键盘</th><th>本方案产出</th></tr>
     *   <tr><td>Ctrl（最左）</td><td>control</td><td><b>⌘ Command</b></td></tr>
     *   <tr><td>Win（第 2 个）</td><td>command</td><td><b>^ Control</b></td></tr>
     *   <tr><td>Alt（第 3 个）</td><td>option</td><td>⌥ Option（不变）</td></tr>
     * </table>
     *
     * <p>效果：按 Windows 肌肉记忆的 {@code Ctrl+C / Ctrl+V}，在被控 Mac 上就是
     * {@code ⌘+C / ⌘+V}。而 Windows 里 {@code Win+E}、{@code Win+D} 这类习惯
     * 落到 Mac 上就成了 {@code ^Control+…}，与「Win 键位给 Control」的预期一致。
     *
     * <p>注意「语言切换键」在这套方案里也走 Control —— 它扮演的就是 Win 键位。
     */
    public static List<Mapping> macOSWinHabit() {
        List<Mapping> l = new ArrayList<>();

        // Ctrl（最左）→ ⌘ Command
        l.add(new Mapping(new int[]{EV_LEFTCTRL},  new int[]{EV_LEFTMETA}, true));
        l.add(new Mapping(new int[]{EV_RIGHTCTRL}, new int[]{EV_LEFTMETA}, true));

        // Win 键位 → ^ Control。语言切换键扮演 Win，走同一个目标
        l.add(langKey(EV_LEFTCTRL));
        addMetaKeys(l, EV_LEFTCTRL);

        // Alt / Shift 不动（Alt 在 Mac 上本来就是 Option，位置也对得上）
        return l;
    }

    public static List<Mapping> forMode(int mode) {
        switch (mode) {
            case MODE_MACOS:          return macOS();
            case MODE_WINDOWS:        return windows();
            case MODE_MACOS_WINHABIT: return macOSWinHabit();
            default:                  return new ArrayList<>();
        }
    }
}
