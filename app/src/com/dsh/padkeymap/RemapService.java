package com.dsh.padkeymap;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍服务 —— 「回读 + 捕捉」角色，不做映射。
 *
 * <p>主力引擎是 {@code padkeymapd}（EVIOCGRAB 独占物理键盘，在 evdev 层完成映射），
 * 所以正常情况下这里收不到物理键盘事件 —— 这正是我们要的（系统看不到原始键）。
 *
 * <h3>两个必须注意的点</h3>
 * <ol>
 *   <li><b>onKeyEvent 一律返回 false</b>：返回 true 会把按键消费掉，
 *       同层的其他无障碍服务（如 UU远程的「键盘外设」）就收不到了。</li>
 *   <li>这里能拿到被系统吞掉的 Meta 键 —— 它跑在 {@code PhoneWindowManager} 之前，
 *       所以「注入回读」日志是验证 Win 键是否真正送达的最佳观测点。</li>
 * </ol>
 */
public class RemapService extends AccessibilityService {
    public static final String TAG = "PadKeyMap";
    private static RemapService sInstance;
    public static RemapService get() { return sInstance; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
        KeyLog.add("【无障碍已连接】");
        Log.i(TAG, "service connected");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() { sInstance = null; super.onDestroy(); }

    private boolean isInjected(int deviceId) {
        if (deviceId < 0) return true;
        try {
            InputDevice d = InputDevice.getDevice(deviceId);
            if (d == null) return true;
            String n = d.getName();
            return n != null && n.contains("PadKeyMap");
        } catch (Throwable t) { return false; }
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        try {
            if (isInjected(event.getDeviceId())) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    // 把 UU远程 准入判断需要的属性全打出来，逐条对照
                    android.view.InputDevice dev = event.getDevice();
                    String devInfo = dev == null ? "null"
                            : (dev.getName() + " type=" + dev.getKeyboardType()
                               + " ext=" + dev.isExternal()
                               + " src=0x" + Integer.toHexString(dev.getSources()));
                    boolean uuPass = (event.getFlags() & 64) == 0
                            && event.isFromSource(257)
                            && dev != null
                            && (dev.getKeyboardType() == 2);
                    String msg = "↩ 注入回读: " + KeyNames.name(event.getKeyCode())
                               + "  keycode=" + event.getKeyCode()
                               + "  scanCode=" + event.getScanCode()
                               + "  flags=0x" + Integer.toHexString(event.getFlags())
                               + "  src=0x" + Integer.toHexString(event.getSource())
                               + "  dev=" + devInfo
                               + "  → UU远程准入: " + (uuPass ? "通过 ✓" : "拒绝 ✗");
                    KeyLog.add(msg);
                    Log.i(TAG, msg);
                }
                return false;
            }
            if (KeyLog.capturing) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    synchronized (KeyLog.captured) {
                        if (!KeyLog.captured.contains(event.getKeyCode())) KeyLog.captured.add(event.getKeyCode());
                    }
                    KeyLog.add("★ 捕捉到: " + KeyNames.name(event.getKeyCode()) + "  (keycode=" + event.getKeyCode() + ")");
                }
                // 注意：必须返回 false，否则会把按键消费掉，同层的其他无障碍服务（如 UU远程键盘外设）就收不到了
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                KeyLog.add("↓ " + KeyNames.name(event.getKeyCode()) + "  (keycode=" + event.getKeyCode() + ")   [无障碍直通]");
            }
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "onKeyEvent", t);
            return false;
        }
    }
}
