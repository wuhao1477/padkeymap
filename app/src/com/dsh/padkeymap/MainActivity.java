package com.dsh.padkeymap;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 主界面 —— 状态显示、按键监视、按键捕捉、预设切换。
 *
 * <p>界面分五块：
 * <ol>
 *   <li>状态与开关 —— Shizuku / 无障碍 / 引擎 / 输入法 四项自检 + 三个开关按钮</li>
 *   <li>方案选择 —— Windows / macOS / macOS(Windows 键位习惯) / 自定义</li>
 *   <li>实时按键监视 —— 引擎上报的每个按键（含「注入回读」验证行）</li>
 *   <li>映射规则列表 —— 当前生效的规则，可删除</li>
 *   <li>捕捉与手动添加 —— 抓源键/目标键，或从下拉框手选</li>
 * </ol>
 *
 * <p>这里还跑一个看门狗（每 8 秒），因为系统会周期性重置输入法和无障碍服务列表；
 * 常驻前台服务 {@link KeepAliveService} 里也有一份，两边互为保险。
 */
public class MainActivity extends Activity implements UinputInjector.Listener {

    private LinearLayout root, listBox, monitorBox;
    private TextView statusView, srcView, dstView;
    private ScrollView monitorScroll;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Spinner manualFrom, manualTo, selSrc, selDst;
    private CheckBox consumeBox;

    private final List<Integer> capturedSrc = new ArrayList<>();
    private final List<Integer> capturedDst = new ArrayList<>();
    private final List<String> keyNames = new ArrayList<>(KeyNames.KEYS.values());

    private boolean monitorRunning = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView sv = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        root.setPadding(p, p, p, p);
        sv.addView(root);
        setContentView(sv);

        title("PadKeyMap · 磁吸键盘按键映射");
        statusView = new TextView(this);
        statusView.setTextSize(13);
        root.addView(statusView, lp());

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        Button btnA11y = new Button(this);
        btnA11y.setText("① 开启无障碍");
        btnA11y.setOnClickListener(v -> { try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); } catch (Exception e) { toast("打不开"); } });
        Button btnShizuku = new Button(this);
        btnShizuku.setText("② 授权 Shizuku");
        btnShizuku.setOnClickListener(v -> {
            UinputInjector inj = UinputInjector.get(this);
            if (!inj.shizukuAlive()) { toast("Shizuku 未运行，请先在平板上启动 Shizuku"); return; }
            inj.requestShizukuPermission();
            ui.postDelayed(this::restartInjector, 1500);
        });
        row1.addView(btnA11y, lpW()); row1.addView(btnShizuku, lpW());
        root.addView(row1, lp());

        Switch sw = new Switch(this);
        sw.setText("启用映射");
        sw.setChecked(Prefs.enabled(this));
        sw.setOnCheckedChangeListener((v, c) -> { Prefs.setEnabled(this, c); refreshStatus(); });
        root.addView(sw, lp());

        // ================= 实时按键监视 =================
        title("① 实时按键监视（按键盘就能看到）");
        LinearLayout mrow = new LinearLayout(this);
        mrow.setOrientation(LinearLayout.HORIZONTAL);
        Button clrLog = new Button(this);
        clrLog.setText("清空日志");
        clrLog.setOnClickListener(v -> { KeyLog.clear(); renderMonitor(); });
        Button toggle = new Button(this);
        toggle.setText("暂停/继续");
        toggle.setOnClickListener(v -> { monitorRunning = !monitorRunning; if (monitorRunning) pollMonitor(); });
        mrow.addView(clrLog, lpW()); mrow.addView(toggle, lpW());
        root.addView(mrow, lp());

        monitorScroll = new ScrollView(this);
        monitorBox = new LinearLayout(this);
        monitorBox.setOrientation(LinearLayout.VERTICAL);
        monitorBox.setBackgroundColor(Color.rgb(20, 24, 30));
        int mp = dp(8);
        monitorBox.setPadding(mp, mp, mp, mp);
        monitorScroll.addView(monitorBox);
        root.addView(monitorScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)));

        // ================= 捕捉 + 添加映射 =================
        title("② 自动捕捉按键 → 新建映射（支持组合键）");
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        Button capSrc = new Button(this);
        capSrc.setText("捕捉源键");
        capSrc.setOnClickListener(v -> startCapture(false));
        Button capDst = new Button(this);
        capDst.setText("捕捉目标键");
        capDst.setOnClickListener(v -> startCapture(true));
        r2.addView(capSrc, lpW()); r2.addView(capDst, lpW());
        root.addView(r2, lp());

        srcView = new TextView(this); srcView.setTextSize(15); srcView.setText("源键： （未捕捉）");
        dstView = new TextView(this); dstView.setTextSize(15); dstView.setText("目标键：（未捕捉）");
        root.addView(srcView, lp()); root.addView(dstView, lp());

        // 下拉兜底：像 Win/⌘ 这种键盘上根本没有的键，只能选不能按
        LinearLayout rSel = new LinearLayout(this);
        rSel.setOrientation(LinearLayout.HORIZONTAL);
        selSrc = new Spinner(this); selDst = new Spinner(this);
        selSrc.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, keyNames));
        selDst.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, keyNames));
        selSrc.setSelection(idx("语言切换/⊞ 键 (204)"));
        selDst.setSelection(idx("Win/⌘ 左 (Meta)"));
        rSel.addView(labelled("源键下拉（捕捉失败时用这个）", selSrc), lpW());
        rSel.addView(labelled("目标键下拉（Win 这类键只能选）", selDst), lpW());
        root.addView(rSel, lp());

        LinearLayout r3 = new LinearLayout(this);
        r3.setOrientation(LinearLayout.HORIZONTAL);
        Button addCap = new Button(this);
        addCap.setText("＋ 按捕捉结果添加");
        addCap.setOnClickListener(v -> addFromCapture());
        Button resetCap = new Button(this);
        resetCap.setText("重置捕捉");
        resetCap.setOnClickListener(v -> { capturedSrc.clear(); capturedDst.clear(); updateCaptureViews(); });
        r3.addView(addCap, lpW()); r3.addView(resetCap, lpW());
        root.addView(r3, lp());

        consumeBox = new CheckBox(this);
        consumeBox.setText("吞掉原始键（推荐）");
        consumeBox.setChecked(true);
        root.addView(consumeBox, lp());

        // ================= 手动添加 =================
        title("③ 手动添加映射");
        LinearLayout r4 = new LinearLayout(this);
        r4.setOrientation(LinearLayout.HORIZONTAL);
        manualFrom = new Spinner(this); manualTo = new Spinner(this);
        manualFrom.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, keyNames));
        manualTo.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, keyNames));
        manualFrom.setSelection(idx("Ctrl 左")); manualTo.setSelection(idx("Win/⌘ 左 (Meta)"));
        r4.addView(labelled("源键", manualFrom), lpW());
        r4.addView(labelled("目标键", manualTo), lpW());
        root.addView(r4, lp());
        Button addManual = new Button(this);
        addManual.setText("＋ 添加");
        addManual.setOnClickListener(v -> {
            int f = EvdevMap.toEvdev(KeyNames.codeOf((String) manualFrom.getSelectedItem()));
            int t = EvdevMap.toEvdev(KeyNames.codeOf((String) manualTo.getSelectedItem()));
            if (f < 0 || t < 0) { toast("键码无法转换"); return; }
            List<Mapping> list = Prefs.maps(this);
            for (Mapping m : list) { if (m.from.length == 1 && m.from[0] == f) { toast("该源键已有规则"); return; } }
            list.add(new Mapping(new int[]{f}, new int[]{t}, consumeBox.isChecked()));
            Prefs.setMode(this, Presets.MODE_CUSTOM);
            Prefs.save(this, list);
            rebuildList(); reloadService(); toast("已添加");
        });
        root.addView(addManual, lp());

        // ================= 预设 =================
        title("④ 适配方案");
        RadioGroup rg = new RadioGroup(this);
        for (int i = 0; i < Presets.MODE_LABELS.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(1000 + i);
            rb.setText(Presets.MODE_LABELS[i]);
            rg.addView(rb);
        }
        rg.check(1000 + Prefs.mode(this));
        rg.setOnCheckedChangeListener((g, id) -> {
            int mode = id - 1000;
            Prefs.applyPreset(this, mode);
            rebuildList(); reloadService();
            toast("已套用：" + Presets.modeName(mode));
        });
        root.addView(rg, lp());

        title("⑤ 当前映射规则");
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox, lp());
        rebuildList();

        title("⑥ IME 桥接（绕过系统吞 Meta 的唯一通道）");
        TextView imeInfo = new TextView(this);
        imeInfo.setTextSize(13);
        imeInfo.setText("原理：IME 的 InputConnection.sendKeyEvent 直接投递给前台 App，绕过 PhoneWindowManager。\n需要：把本 App 设为当前输入法 + 前台有可编辑焦点。");
        root.addView(imeInfo, lp());
        LinearLayout rIme = new LinearLayout(this);
        rIme.setOrientation(LinearLayout.HORIZONTAL);
        Button bImeSet = new Button(this);
        bImeSet.setText("设为输入法");
        bImeSet.setOnClickListener(v -> {
            try { startActivity(new Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS)); }
            catch (Exception e) { toast("打不开输入法设置"); }
        });
        Button bImeMeta = new Button(this);
        bImeMeta.setText("测试：发 Win 键");
        bImeMeta.setOnClickListener(v -> {
            PadKeyMapIme ime = PadKeyMapIme.get();
            if (ime == null) { toast("IME 未启动：先把 PadKeyMap 桥接输入法设为当前输入法"); return; }
            if (!ime.isConnected()) { toast("IME 没有输入连接：请先点一下网页里的输入框"); return; }
            ime.sendKey(android.view.KeyEvent.KEYCODE_META_LEFT);
            KeyLog.add("★ IME 已发送 KEYCODE_META_LEFT");
            toast("已通过 IME 发送 Win 键");
        });
        Button bImeA = new Button(this);
        bImeA.setText("测试：发 Meta+A");
        bImeA.setOnClickListener(v -> {
            PadKeyMapIme ime = PadKeyMapIme.get();
            if (ime == null || !ime.isConnected()) { toast("IME 未就绪或没有输入连接"); return; }
            ime.sendCombo(new int[]{android.view.KeyEvent.KEYCODE_META_LEFT}, android.view.KeyEvent.KEYCODE_A);
            KeyLog.add("★ IME 已发送 Meta+A");
            toast("已通过 IME 发送 Meta+A");
        });
        rIme.addView(bImeSet, lpW()); rIme.addView(bImeMeta, lpW()); rIme.addView(bImeA, lpW());
        root.addView(rIme, lp());

        Button restart = new Button(this);
        restart.setText("重启注入器");
        restart.setOnClickListener(v -> restartInjector());
        root.addView(restart, lp());

        monitorRunning = true;
        pollMonitor();
        ui.postDelayed(this::restartInjector, 600);
    }

    // ---------- 监视 ----------
    private void pollMonitor() {
        if (!monitorRunning) return;
        renderMonitor();
        ui.postDelayed(this::pollMonitor, 350);
        ui.postDelayed(this::watchdog, 3000);
        // 启动常驻前台服务：防止后台被冻结、Activity 被回收后引擎停摆
        KeepAliveService.start(this);
    }

    private void renderMonitor() {
        List<KeyLog.Entry> all = KeyLog.snapshot();
        int from = Math.max(0, all.size() - 40);
        monitorBox.removeAllViews();
        for (int i = from; i < all.size(); i++) {
            KeyLog.Entry e = all.get(i);
            TextView tv = new TextView(this);
            tv.setText(e.time + "  " + e.text);
            tv.setTextSize(11);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextColor(e.text.startsWith("✔") ? Color.rgb(120, 230, 140)
                           : e.text.startsWith("★") ? Color.rgb(255, 200, 80)
                           : e.text.startsWith("↓") ? Color.rgb(200, 220, 255)
                           : Color.rgb(170, 180, 190));
            monitorBox.addView(tv);
        }
        monitorScroll.post(() -> monitorScroll.fullScroll(View.FOCUS_DOWN));
    }

    // ---------- 捕捉 ----------
    private void startCapture(boolean target) {
        if (target) capturedDst.clear(); else capturedSrc.clear();
        KeyLog.capturing = true;
        KeyLog.captureTarget = target;
        toast(target ? "请按【目标键/组合】，然后点「按捕捉结果添加」" : "请按【源键/组合】，然后点「按捕捉结果添加」");
        KeyLog.add("★ 进入捕捉模式（" + (target ? "目标键" : "源键") + "）—— 请按键盘");
    }

    private void updateCaptureViews() {
        srcView.setText("源键： " + (capturedSrc.isEmpty() ? "（未捕捉）" : Mapping.comboText(capturedSrc)));
        dstView.setText("目标键：" + (capturedDst.isEmpty() ? "（未捕捉）" : Mapping.comboText(capturedDst)));
    }

    /** 下拉里的 Android keycode → evdev */
    private List<Integer> fromSpinner(Spinner sp) {
        int ac = KeyNames.codeOf((String) sp.getSelectedItem());
        int ev = EvdevMap.toEvdev(ac);
        List<Integer> l = new ArrayList<>();
        if (ev > 0) l.add(ev);
        return l;
    }

    private void addFromCapture() {
        KeyLog.capturing = false;
        updateCaptureViews();

        // 源键：捕捉优先（真实 evdev 码），否则用下拉
        List<Integer> srcUse;
        if (!capturedSrc.isEmpty()) srcUse = new ArrayList<>(capturedSrc);
        else srcUse = fromSpinner(selSrc);

        // 目标键：捕捉优先，否则用下拉（Win/⌘ 这类键键盘上没有，只能选）
        List<Integer> dstUse;
        if (!capturedDst.isEmpty()) dstUse = new ArrayList<>(capturedDst);
        else dstUse = fromSpinner(selDst);

        if (srcUse.isEmpty()) { toast("请先捕捉或选择源键"); return; }
        if (dstUse.isEmpty()) { toast("请先捕捉或选择目标键"); return; }

        List<Mapping> list = Prefs.maps(this);
        list.add(new Mapping(Mapping.toArr(srcUse), Mapping.toArr(dstUse), consumeBox.isChecked()));
        Prefs.setMode(this, Presets.MODE_CUSTOM);
        Prefs.save(this, list);
        rebuildList(); reloadService();
        KeyLog.add("★ 已添加映射：" + Mapping.comboText(srcUse) + " → " + Mapping.comboText(dstUse));
        capturedSrc.clear(); capturedDst.clear(); updateCaptureViews();
        toast("已添加");
    }

    // ---------- 状态 ----------
    private static volatile boolean sStarting = false;

    /** 看门狗：系统会周期性把「输入法」和「无障碍服务」重置回去，定时重放 */
    private void watchdog() {
        try {
            UinputInjector inj = UinputInjector.get(this);
            if (inj != null && inj.isReady()) inj.autoConfigure();
        } catch (Throwable ignored) { }
        ui.postDelayed(this::watchdog, 8000);
    }

    private void restartInjector() {
        if (sStarting) return;
        sStarting = true;
        new Thread(() -> {
            UinputInjector inj = UinputInjector.get(this);
            boolean ok = inj.start();
            if (ok) {
                inj.setListener(this);
                inj.grabAuto();
                try { Thread.sleep(400); } catch (InterruptedException ignored) { }
                inj.setMaps(Prefs.maps(this));
            }
            ui.post(() -> { sStarting = false; refreshStatus(); toast(ok ? "引擎已启动 ✓" : "引擎失败：" + inj.lastError()); });
        }).start();
    }

    /** 重放映射表（改预设/改通道后调用） */
    private void reloadService() {
        UinputInjector inj = UinputInjector.get(this);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(this));
    }

    private void rebuildList() {
        if (listBox == null) return;
        listBox.removeAllViews();
        List<Mapping> list = Prefs.maps(this);
        if (list.isEmpty()) { TextView tv = new TextView(this); tv.setText("（暂无规则）"); listBox.addView(tv); return; }
        for (Mapping m : list) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            TextView tv = new TextView(this);
            tv.setText("• " + m.fromText() + "  →  " + m.toText() + (m.consume ? "  [吞原键]" : ""));
            tv.setTextSize(14);
            r.addView(tv, lpW());
            Button del = new Button(this);
            del.setText("删");
            del.setOnClickListener(v -> {
                List<Mapping> l = Prefs.maps(this);
                List<Mapping> out = new ArrayList<>();
                for (Mapping x : l) if (x != m) out.add(x);
                Prefs.setMode(this, Presets.MODE_CUSTOM);
                Prefs.save(this, out);
                rebuildList(); reloadService();
            });
            r.addView(del);
            listBox.addView(r, lp());
        }
    }

    private void refreshStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("无障碍服务：").append(a11yOn() ? "已开启 ✓" : "未开启 ✗").append('\n');
        UinputInjector inj = UinputInjector.get(this);
        if (inj == null) { statusView.setText(sb); return; }
        sb.append("Shizuku：").append(inj.shizukuAlive() ? (inj.hasShizukuPermission() ? "已授权 ✓" : "运行中，未授权") : "未运行 ✗").append('\n');
        sb.append("evdev 引擎：").append(inj.isReady() ? "就绪 ✓" : ("未就绪" + (inj.lastError().isEmpty() ? "" : "（" + inj.lastError() + "）"))).append('\n');
        sb.append("键盘独占：").append(inj.isGrabbed() ? "已独占 ✓（系统看不到原始按键）" : "未独占 ✗");
        statusView.setText(sb.toString());
        statusView.setTextColor(inj.isReady() && a11yOn() ? Color.rgb(0, 130, 60) : Color.rgb(180, 60, 0));
    }

    private boolean a11yOn() {
        try {
            String s = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return !TextUtils.isEmpty(s) && s.contains(getPackageName()) && s.contains("RemapService");
        } catch (Throwable t) { return false; }
    }

    /** 应用层到底能不能收到注入的键 —— 直接在这里验证 */
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (event.getAction() == android.view.KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            String m = "【APP收到】" + KeyNames.name(event.getKeyCode())
                     + "  Android keycode=" + event.getKeyCode()
                     + "  deviceId=" + event.getDeviceId();
            android.util.Log.i("PadKeyMap", m);
            KeyLog.add(m);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        rebuildList();
        ui.postDelayed(this::refreshStatus, 1500);
    }

    // ---------- UinputInjector.Listener ----------
    @Override
    public void onKey(int evdev, int value, boolean mapped) {
        int ac = EvdevMap.toAndroid(evdev);
        String nm = ac > 0 ? KeyNames.name(ac) : ("evdev " + evdev);
        String act = value == 0 ? "↓" : value == 1 ? "↑" : "↻";
        KeyLog.add((mapped ? "✔ " : act + " ") + nm + "  [evdev " + evdev + "]"
                   + (mapped ? "  已映射/已拦截" : "  直通"));
        // 捕捉模式：记录真实 evdev 码（这是唯一能拿到语言键真实码的途径）
        if (KeyLog.capturing && value == 1) {
            List<Integer> target = KeyLog.captureTarget ? capturedDst : capturedSrc;
            synchronized (target) { if (!target.contains(evdev)) target.add(evdev); }
            KeyLog.add("★ 捕捉到 evdev " + evdev + "  (" + nm + ")");
            ui.post(this::updateCaptureViews);
        }
    }

    @Override
    public void onInfo(String msg) {
        KeyLog.add("【daemon】" + msg);
    }

    private void title(String t) {
        TextView tv = new TextView(this);
        tv.setText(t); tv.setTextSize(15); tv.setPadding(0, dp(14), 0, dp(6));
        tv.setTextColor(Color.rgb(40, 80, 160));
        root.addView(tv);
    }
    private LinearLayout labelled(String label, View v) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(this); tv.setText(label); tv.setTextSize(12);
        l.addView(tv); l.addView(v);
        return l;
    }
    private LinearLayout.LayoutParams lp() { return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); }
    private LinearLayout.LayoutParams lpW() { return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); }
    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    private int idx(String name) { int i = keyNames.indexOf(name); return i < 0 ? 0 : i; }
}
