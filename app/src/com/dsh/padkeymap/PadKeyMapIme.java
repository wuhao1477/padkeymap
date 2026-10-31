package com.dsh.padkeymap;

import android.inputmethodservice.InputMethodService;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;

/**
 * 极简输入法 —— 唯一用途：通过 InputConnection 直接把按键"喂"给前台 App。
 *
 * 为什么需要它：Android 的 PhoneWindowManager 会在 interceptKeyBeforeDispatching
 * 阶段把 KEYCODE_META_LEFT/RIGHT 消费掉，任何走 InputDispatcher 的注入
 * （uinput / InputManager.injectInputEvent / adb input）都到不了 App。
 *
 * 而 IME 的 InputConnection.sendKeyEvent() 走的是
 *   BaseInputConnection → InputMethodManager → WindowManagerService
 *   → ViewRootImpl.dispatchKeyFromIme() → View.dispatchKeyEvent()
 * 完全绕开 InputDispatcher 和 PhoneWindowManager。
 */
public class PadKeyMapIme extends InputMethodService {
    public static final String TAG = "PadKeyMap";
    private static PadKeyMapIme sInstance;
    public static PadKeyMapIme get() { return sInstance; }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        Log.i(TAG, "IME created");
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        super.onDestroy();
    }

    /** 不显示软键盘，保持 App 的输入焦点 */
    @Override
    public boolean onEvaluateInputViewShown() {
        return false;
    }

    public boolean isConnected() {
        try { return getCurrentInputConnection() != null; }
        catch (Throwable t) { return false; }
    }

    /** 分开的按下 / 抬起（修饰键可以保持） */
    public boolean sendKeyRaw(int keyCode, boolean down) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        long t = SystemClock.uptimeMillis();
        int action = down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        KeyEvent ev = new KeyEvent(t, t, action, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE);
        return ic.sendKeyEvent(ev);
    }

    /** 按下 + 抬起 */
    public boolean sendKey(int keyCode) {
        boolean a = sendKeyRaw(keyCode, true);
        boolean b = sendKeyRaw(keyCode, false);
        return a || b;
    }

    /** 组合键：先把修饰键按下，再打主键，最后抬起 */
    public boolean sendCombo(int[] modifiers, int mainKey) {
        for (int m : modifiers) sendKeyRaw(m, true);
        boolean r = sendKey(mainKey);
        for (int i = modifiers.length - 1; i >= 0; i--) sendKeyRaw(modifiers[i], false);
        return r;
    }
}
