package com.dsh.padkeymap;

import android.util.Log;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.HashMap;
import java.util.Map;

/**
 * Android keycode → Linux evdev code 转换。
 * uinput 只认 evdev 码，直接喂 Android keycode 会变成完全不同的键
 * （例：Android ALT_LEFT=57，而 evdev 57 = KEY_SPACE）。
 *
 * 实现：解析设备上的 /system/usr/keylayout/Generic.kl（evdev→名字），
 * 再用 KeyEvent.keyCodeToString() 把 Android keycode 转成同名，反查即可。
 * 解析失败时回落到内置表。
 */
public class EvdevMap {
    private static final String TAG = "PadKeyMap";
    private static final Map<Integer, Integer> A2E = new HashMap<>();
    private static boolean loaded = false;

    public static synchronized void init() {
        if (loaded) return;
        loaded = true;

        Map<String, Integer> name2ev = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new FileReader("/system/usr/keylayout/Generic.kl"))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] p = line.split("\\s+");
                if (p.length < 3 || !"key".equals(p[0])) continue;
                try {
                    int ev = Integer.parseInt(p[1]);
                    name2ev.put(p[2], ev);
                } catch (NumberFormatException ignored) { }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取 Generic.kl 失败，用内置表", t);
        }

        for (int code = 0; code <= 320; code++) {
            String n;
            try { n = KeyEvent.keyCodeToString(code); } catch (Throwable t) { continue; }
            if (n == null || !n.startsWith("KEYCODE_")) continue;
            Integer ev = name2ev.get(n.substring(8));
            if (ev != null) A2E.put(code, ev);
        }

        // 内置兜底（Generic.kl 缺失或没覆盖到的）
        // 字母：evdev 是 QWERTY 物理位置，不是字母序，必须硬编码
        int[][] LET = {
            {KeyEvent.KEYCODE_Q,16},{KeyEvent.KEYCODE_W,17},{KeyEvent.KEYCODE_E,18},
            {KeyEvent.KEYCODE_R,19},{KeyEvent.KEYCODE_T,20},{KeyEvent.KEYCODE_Y,21},
            {KeyEvent.KEYCODE_U,22},{KeyEvent.KEYCODE_I,23},{KeyEvent.KEYCODE_O,24},
            {KeyEvent.KEYCODE_P,25},{KeyEvent.KEYCODE_A,30},{KeyEvent.KEYCODE_S,31},
            {KeyEvent.KEYCODE_D,32},{KeyEvent.KEYCODE_F,33},{KeyEvent.KEYCODE_G,34},
            {KeyEvent.KEYCODE_H,35},{KeyEvent.KEYCODE_J,36},{KeyEvent.KEYCODE_K,37},
            {KeyEvent.KEYCODE_L,38},{KeyEvent.KEYCODE_Z,44},{KeyEvent.KEYCODE_X,45},
            {KeyEvent.KEYCODE_C,46},{KeyEvent.KEYCODE_V,47},{KeyEvent.KEYCODE_B,48},
            {KeyEvent.KEYCODE_N,49},{KeyEvent.KEYCODE_M,50},
        };
        for (int[] kv : LET) { fallback(kv[0], kv[1]); E2A.put(kv[1], kv[0]); }
        for (int i = 0; i < 10; i++) fallback(KeyEvent.KEYCODE_0 + i, i == 0 ? 11 : i + 1);
        fallback(KeyEvent.KEYCODE_ESCAPE, 1);
        fallback(KeyEvent.KEYCODE_TAB, 15);
        fallback(KeyEvent.KEYCODE_ENTER, 28);
        fallback(KeyEvent.KEYCODE_DEL, 14);
        fallback(KeyEvent.KEYCODE_FORWARD_DEL, 111);
        fallback(KeyEvent.KEYCODE_SPACE, 57);
        fallback(KeyEvent.KEYCODE_MINUS, 12);
        fallback(KeyEvent.KEYCODE_EQUALS, 13);
        fallback(KeyEvent.KEYCODE_LEFT_BRACKET, 26);
        fallback(KeyEvent.KEYCODE_RIGHT_BRACKET, 27);
        fallback(KeyEvent.KEYCODE_BACKSLASH, 43);
        fallback(KeyEvent.KEYCODE_SEMICOLON, 39);
        fallback(KeyEvent.KEYCODE_APOSTROPHE, 40);
        fallback(KeyEvent.KEYCODE_GRAVE, 41);
        fallback(KeyEvent.KEYCODE_COMMA, 51);
        fallback(KeyEvent.KEYCODE_PERIOD, 52);
        fallback(KeyEvent.KEYCODE_SLASH, 53);
        fallback(KeyEvent.KEYCODE_CTRL_LEFT, 29);
        fallback(KeyEvent.KEYCODE_CTRL_RIGHT, 97);
        fallback(KeyEvent.KEYCODE_SHIFT_LEFT, 42);
        fallback(KeyEvent.KEYCODE_SHIFT_RIGHT, 54);
        fallback(KeyEvent.KEYCODE_ALT_LEFT, 56);
        fallback(KeyEvent.KEYCODE_ALT_RIGHT, 100);
        fallback(KeyEvent.KEYCODE_META_LEFT, 125);
        fallback(KeyEvent.KEYCODE_META_RIGHT, 126);
        fallback(KeyEvent.KEYCODE_CAPS_LOCK, 58);
        fallback(KeyEvent.KEYCODE_FUNCTION, 127);
        fallback(KeyEvent.KEYCODE_DPAD_UP, 103);
        fallback(KeyEvent.KEYCODE_DPAD_DOWN, 108);
        fallback(KeyEvent.KEYCODE_DPAD_LEFT, 105);
        fallback(KeyEvent.KEYCODE_DPAD_RIGHT, 106);
        fallback(KeyEvent.KEYCODE_MOVE_HOME, 102);
        fallback(KeyEvent.KEYCODE_MOVE_END, 107);
        fallback(KeyEvent.KEYCODE_PAGE_UP, 104);
        fallback(KeyEvent.KEYCODE_PAGE_DOWN, 109);
        fallback(KeyEvent.KEYCODE_INSERT, 110);
        fallback(KeyEvent.KEYCODE_SYSRQ, 99);
        fallback(KeyEvent.KEYCODE_VOLUME_UP, 115);
        fallback(KeyEvent.KEYCODE_VOLUME_DOWN, 114);
        fallback(KeyEvent.KEYCODE_VOLUME_MUTE, 113);
        fallback(KeyEvent.KEYCODE_POWER, 116);
        fallback(KeyEvent.KEYCODE_MENU, 139);
        fallback(KeyEvent.KEYCODE_BACK, 158);
        fallback(KeyEvent.KEYCODE_HOME, 172);
        fallback(KeyEvent.KEYCODE_APP_SWITCH, 580);
        fallback(KeyEvent.KEYCODE_LANGUAGE_SWITCH, 208);
        for (int i = 0; i < 12; i++) fallback(KeyEvent.KEYCODE_F1 + i, 59 + i);
        // 反向表：直接用 Generic.kl 里的名字 + KeyEvent.keyCodeFromString 建，避免漏项
        for (Map.Entry<String, Integer> e : name2ev.entrySet()) {
            int ac = 0;
            try { ac = KeyEvent.keyCodeFromString("KEYCODE_" + e.getKey()); } catch (Throwable ignored) { }
            if (ac != 0) E2A.put(e.getValue(), ac);
        }
        // 兜底：A2E 反查（补上 keyCodeFromString 认不出的）
        for (Map.Entry<Integer, Integer> e : A2E.entrySet()) {
            if (!E2A.containsKey(e.getValue())) E2A.put(e.getValue(), e.getKey());
        }
        int[][] MORE = {
            {KeyEvent.KEYCODE_0,11},{KeyEvent.KEYCODE_1,2},{KeyEvent.KEYCODE_2,3},
            {KeyEvent.KEYCODE_3,4},{KeyEvent.KEYCODE_4,5},{KeyEvent.KEYCODE_5,6},
            {KeyEvent.KEYCODE_6,7},{KeyEvent.KEYCODE_7,8},{KeyEvent.KEYCODE_8,9},
            {KeyEvent.KEYCODE_9,10},{KeyEvent.KEYCODE_ESCAPE,1},{KeyEvent.KEYCODE_TAB,15},
            {KeyEvent.KEYCODE_ENTER,28},{KeyEvent.KEYCODE_DEL,14},{KeyEvent.KEYCODE_FORWARD_DEL,111},
            {KeyEvent.KEYCODE_SPACE,57},{KeyEvent.KEYCODE_MINUS,12},{KeyEvent.KEYCODE_EQUALS,13},
            {KeyEvent.KEYCODE_LEFT_BRACKET,26},{KeyEvent.KEYCODE_RIGHT_BRACKET,27},
            {KeyEvent.KEYCODE_BACKSLASH,43},{KeyEvent.KEYCODE_SEMICOLON,39},
            {KeyEvent.KEYCODE_APOSTROPHE,40},{KeyEvent.KEYCODE_GRAVE,41},
            {KeyEvent.KEYCODE_COMMA,51},{KeyEvent.KEYCODE_PERIOD,52},{KeyEvent.KEYCODE_SLASH,53},
            {KeyEvent.KEYCODE_CTRL_LEFT,29},{KeyEvent.KEYCODE_CTRL_RIGHT,97},
            {KeyEvent.KEYCODE_SHIFT_LEFT,42},{KeyEvent.KEYCODE_SHIFT_RIGHT,54},
            {KeyEvent.KEYCODE_ALT_LEFT,56},{KeyEvent.KEYCODE_ALT_RIGHT,100},
            {KeyEvent.KEYCODE_META_LEFT,125},{KeyEvent.KEYCODE_META_RIGHT,126},
            {KeyEvent.KEYCODE_CAPS_LOCK,58},{KeyEvent.KEYCODE_FUNCTION,127},
            {KeyEvent.KEYCODE_DPAD_UP,103},{KeyEvent.KEYCODE_DPAD_DOWN,108},
            {KeyEvent.KEYCODE_DPAD_LEFT,105},{KeyEvent.KEYCODE_DPAD_RIGHT,106},
            {KeyEvent.KEYCODE_MOVE_HOME,102},{KeyEvent.KEYCODE_MOVE_END,107},
            {KeyEvent.KEYCODE_PAGE_UP,104},{KeyEvent.KEYCODE_PAGE_DOWN,109},
            {KeyEvent.KEYCODE_INSERT,110},{KeyEvent.KEYCODE_SYSRQ,99},
            {KeyEvent.KEYCODE_VOLUME_UP,115},{KeyEvent.KEYCODE_VOLUME_DOWN,114},
            {KeyEvent.KEYCODE_VOLUME_MUTE,113},{KeyEvent.KEYCODE_POWER,116},
            {KeyEvent.KEYCODE_MENU,139},{KeyEvent.KEYCODE_BACK,158},{KeyEvent.KEYCODE_HOME,172},
        };
        for (int[] kv : MORE) { fallback(kv[0], kv[1]); E2A.put(kv[1], kv[0]); }
        for (int i = 0; i < 12; i++) { fallback(KeyEvent.KEYCODE_F1 + i, 59 + i); E2A.put(59 + i, KeyEvent.KEYCODE_F1 + i); }

        Log.i(TAG, "EvdevMap 就绪 A2E=" + A2E.size() + " E2A=" + E2A.size()
                + " kl=" + name2ev.size()
                + " | S(31)->" + E2A.get(31) + " D(32)->" + E2A.get(32)
                + " A(30)->" + E2A.get(30) + " META(125)->" + E2A.get(125)
                + " | kl有S=" + name2ev.containsKey("S") + " kl有D=" + name2ev.containsKey("D"));
    }

    private static void fallback(int androidCode, int evdev) {
        if (!A2E.containsKey(androidCode)) A2E.put(androidCode, evdev);
    }

    public static int toEvdev(int androidCode) {
        init();
        Integer v = A2E.get(androidCode);
        return v == null ? -1 : v;
    }

    /** evdev → Android keycode（用于监视区显示） */
    public static int toAndroid(int evdev) {
        init();
        Integer v = E2A.get(evdev);
        return v == null ? -1 : v;
    }

    private static final Map<Integer, Integer> E2A = new HashMap<>();
}
