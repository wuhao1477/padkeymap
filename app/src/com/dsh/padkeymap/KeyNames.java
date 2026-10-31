package com.dsh.padkeymap;

import android.view.KeyEvent;
import java.util.LinkedHashMap;
import java.util.Map;

/** 常用键的 keycode ↔ 中文名 对照 */
public class KeyNames {
    public static final LinkedHashMap<Integer, String> KEYS = new LinkedHashMap<>();

    static {
        // 修饰键
        KEYS.put(KeyEvent.KEYCODE_CTRL_LEFT,   "Ctrl 左");
        KEYS.put(KeyEvent.KEYCODE_CTRL_RIGHT,  "Ctrl 右");
        KEYS.put(KeyEvent.KEYCODE_ALT_LEFT,    "Alt 左");
        KEYS.put(KeyEvent.KEYCODE_ALT_RIGHT,   "Alt 右");
        KEYS.put(KeyEvent.KEYCODE_SHIFT_LEFT,  "Shift 左");
        KEYS.put(KeyEvent.KEYCODE_SHIFT_RIGHT, "Shift 右");
        KEYS.put(KeyEvent.KEYCODE_META_LEFT,   "Win/⌘ 左 (Meta)");
        KEYS.put(KeyEvent.KEYCODE_META_RIGHT,  "Win/⌘ 右 (Meta)");
        KEYS.put(KeyEvent.KEYCODE_CAPS_LOCK,   "CapsLock");
        KEYS.put(KeyEvent.KEYCODE_FUNCTION,    "Fn");
        KEYS.put(KeyEvent.KEYCODE_SYM,         "Sym");
        // 功能键
        KEYS.put(KeyEvent.KEYCODE_ESCAPE,      "Esc");
        KEYS.put(KeyEvent.KEYCODE_TAB,         "Tab");
        KEYS.put(KeyEvent.KEYCODE_ENTER,       "Enter");
        KEYS.put(KeyEvent.KEYCODE_DEL,         "Backspace");
        KEYS.put(KeyEvent.KEYCODE_FORWARD_DEL, "Delete");
        KEYS.put(KeyEvent.KEYCODE_SPACE,       "Space");
        KEYS.put(KeyEvent.KEYCODE_MENU,        "Menu");
        KEYS.put(KeyEvent.KEYCODE_HOME,        "Home");
        KEYS.put(KeyEvent.KEYCODE_BACK,        "Back");
        KEYS.put(KeyEvent.KEYCODE_APP_SWITCH,  "AppSwitch");
        KEYS.put(KeyEvent.KEYCODE_PAGE_UP,     "PageUp");
        KEYS.put(KeyEvent.KEYCODE_PAGE_DOWN,   "PageDown");
        KEYS.put(KeyEvent.KEYCODE_MOVE_HOME,   "MoveHome");
        KEYS.put(KeyEvent.KEYCODE_MOVE_END,    "MoveEnd");
        KEYS.put(KeyEvent.KEYCODE_INSERT,      "Insert");
        KEYS.put(KeyEvent.KEYCODE_DPAD_UP,     "↑");
        KEYS.put(KeyEvent.KEYCODE_DPAD_DOWN,   "↓");
        KEYS.put(KeyEvent.KEYCODE_DPAD_LEFT,   "←");
        KEYS.put(KeyEvent.KEYCODE_DPAD_RIGHT,  "→");
        for (int i = 0; i <= 12; i++) KEYS.put(KeyEvent.KEYCODE_F1 + i, "F" + (i + 1));
        // 字母数字
        for (int i = 0; i < 26; i++) KEYS.put(KeyEvent.KEYCODE_A + i, String.valueOf((char) ('A' + i)));
        for (int i = 0; i <= 9; i++) KEYS.put(KeyEvent.KEYCODE_0 + i, String.valueOf(i));
        KEYS.put(KeyEvent.KEYCODE_MINUS,       "-");
        KEYS.put(KeyEvent.KEYCODE_EQUALS,      "=");
        KEYS.put(KeyEvent.KEYCODE_LEFT_BRACKET,  "[");
        KEYS.put(KeyEvent.KEYCODE_RIGHT_BRACKET, "]");
        KEYS.put(KeyEvent.KEYCODE_BACKSLASH,   "\\");
        KEYS.put(KeyEvent.KEYCODE_SEMICOLON,   ";");
        KEYS.put(KeyEvent.KEYCODE_APOSTROPHE,  "'");
        KEYS.put(KeyEvent.KEYCODE_GRAVE,       "`");
        KEYS.put(KeyEvent.KEYCODE_COMMA,       ",");
        KEYS.put(KeyEvent.KEYCODE_PERIOD,      ".");
        KEYS.put(KeyEvent.KEYCODE_SLASH,       "/");
        // 系统键
        KEYS.put(KeyEvent.KEYCODE_VOLUME_UP,   "音量+");
        KEYS.put(KeyEvent.KEYCODE_VOLUME_DOWN, "音量-");
        KEYS.put(KeyEvent.KEYCODE_VOLUME_MUTE, "静音");
        KEYS.put(KeyEvent.KEYCODE_POWER,       "电源");
        KEYS.put(KeyEvent.KEYCODE_BRIGHTNESS_UP,   "亮度+");
        KEYS.put(KeyEvent.KEYCODE_BRIGHTNESS_DOWN, "亮度-");
        KEYS.put(KeyEvent.KEYCODE_LANGUAGE_SWITCH, "语言切换/⊞ 键 (204)");
        KEYS.put(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "播放/暂停");
        KEYS.put(KeyEvent.KEYCODE_MEDIA_NEXT,  "下一曲");
        KEYS.put(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "上一曲");
        KEYS.put(KeyEvent.KEYCODE_SYSRQ,       "SysRq/截屏");
        KEYS.put(KeyEvent.KEYCODE_NOTIFICATION, "通知");
    }

    public static String name(int code) {
        String n = KEYS.get(code);
        return n != null ? n : ("键码 " + code);
    }

    /** 反向查找：名称 -> keycode */
    public static int codeOf(String name) {
        for (Map.Entry<Integer, String> e : KEYS.entrySet()) {
            if (e.getValue().equals(name)) return e.getKey();
        }
        return -1;
    }
}
