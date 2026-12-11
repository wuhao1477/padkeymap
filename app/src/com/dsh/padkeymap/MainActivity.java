package com.dsh.padkeymap;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.dsh.padkeymap.ui.KeyPicker;
import com.dsh.padkeymap.ui.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 主界面。
 *
 * <p>界面结构全部来自 XML（{@code activity_main.xml} 横屏双列 / {@code layout-port} 竖屏单列），
 * 这里只负责「把数据填进去」和「接上交互」。
 *
 * <h3>交互设计上的几个决定</h3>
 * <ul>
 *   <li><b>状态行整行可点</b> —— 每项自检右侧写「当前状态」，点一下直接去执行修复
 *       （开设置 / 授权 / 重启 / 重新独占），不用去别处找按钮。</li>
 *   <li><b>方案卡片自带键位对照</b> —— 光看名字不知道选哪个，直接把
 *       「物理键 → 产出键」摆出来，选择成本降到零。</li>
 *   <li><b>覆盖自定义规则前先问一句</b> —— 套用预设会丢规则，这是不可逆操作。</li>
 *   <li><b>删除规则可撤销</b> —— 删完顶部出现撤销条，6 秒内能救回来。</li>
 *   <li><b>捕捉是个有状态的过程</b> —— 按钮进入警示色「监听中」，卡片里实时冒出
 *       抓到的键帽，而不是只弹个 Toast 就没了。</li>
 *   <li><b>日志增量渲染</b> —— 靠 {@link KeyLog.Entry#seq} 只追加新行，不整块重建，
 *       既不闪也不卡；用户往上翻看历史时不会被强行拽回底部。</li>
 * </ul>
 */
public class MainActivity extends Activity implements UinputInjector.Listener, PrivilegeManager.StateListener {

    /* ==================== 视图 ==================== */
    private View swEnable, toggleDot, bannerBox, contentRoot, captureBox, capDot, logBody, advBody;
    private TextView bannerTitle, bannerDesc, tvHealth, tvEnableLabel;
    private TextView tvRuleCount, tvUndoText, tvFrom, tvTo;
    private TextView tvLogToggle, tvLogCount, tvLogState, tvCapState, tvAdvToggle;
    private TextView tvCurrentMode;
    private ImageView ivLogChevron, ivAdvChevron;
    private LinearLayout statusBox, modeBox, listBox, monitorBox, capRows, undoBox;
    private ScrollView monitorScroll;
    private View fldFrom, fldTo, btnCapSrc, btnCapDst, btnResetRules;
    private Button btnAdd, btnFixAll, btnUndo, btnBackend, btnDiag;
    private CheckBox cbConsume;

    /* ==================== 运行状态 ==================== */
    private static final int ST_OK = 2, ST_WARN = 1, ST_OFF = 0;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<StatusRow> statusRows = new ArrayList<>();
    private final List<ModeCard> modeCards = new ArrayList<>();

    private final List<Integer> capSrc = new ArrayList<>();
    private final List<Integer> capDst = new ArrayList<>();

    private int pickFrom = KeyEvent.KEYCODE_CTRL_LEFT;
    private int pickTo = KeyEvent.KEYCODE_META_LEFT;

    private boolean capturing = false;
    private boolean captureTarget = false;
    private boolean logPaused = false;
    private boolean logExpanded = true;
    private boolean advExpanded = false;

    private long logSeq = 0;
    private int pollTick = 0;

    private List<Mapping> undoSnapshot;
    private int undoMode;
    private Runnable hideUndo;

    private ObjectAnimator pulse;
    private Runnable bannerAction;

    /* ==================== 生命周期 ==================== */

    /**
     * 上一次「按哪套布局渲染」的状态。
     *
     * <p>横竖屏是两套布局（{@code layout/} 双列 / {@code layout-port/} 单列），
     * 深色模式是两套配色（{@code values/} 与 {@code values-night/}）。
     * 这两件事都只在 {@code setContentView} 时生效，所以必须在配置变化时重挂一次界面。
     */
    private boolean lastLandscape;
    private int lastUiMode = -1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        android.content.res.Configuration cfg = getResources().getConfiguration();
        lastLandscape = isLandscape(cfg);
        lastUiMode = cfg.uiMode;

        if (b != null) {
            restoreUiState(b);      // 进程被杀后重建，界面状态从 Bundle 恢复
        } else {
            // 全新进程：捕捉状态是静态的，必须清掉，否则会和刚建的实例对不上
            KeyLog.capturing = false;
            logExpanded = true;
            advExpanded = false;
        }

        attachUi();

        UinputInjector.get(this).setListener(this);
        PrivilegeManager.get(this).addStateListener(this);
        KeepAliveService.start(this);
        ui.post(this::poll);
    }

    /**
     * 自己接管配置变化，而不是让系统重建 Activity。
     *
     * <p>这台平板的 ROM 有个坑：竖屏转回横屏时**不会**重建 Activity
     * （实测 onCreate 完全不触发），于是布局就一直停在竖屏那一套。
     * 与其跟 ROM 的行为较劲，不如把 orientation / uiMode 声明成「自己处理」，
     * 在这里显式重挂界面 —— 顺带还避开了重建带来的两个副作用：
     * 引擎被重复拉起抢锁、以及进行中的按键捕捉被丢掉。
     */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean land = isLandscape(newConfig);
        int ui = newConfig.uiMode;
        android.util.Log.i("PadKeyMap", "onConfigurationChanged 横=" + land
                + " 上次横=" + lastLandscape + " ui=" + Integer.toHexString(ui)
                + " 宽=" + newConfig.screenWidthDp + " 高=" + newConfig.screenHeightDp);
        if (land == lastLandscape && ui == lastUiMode) return;
        lastLandscape = land;
        lastUiMode = ui;
        attachUi();
    }

    private static boolean isLandscape(android.content.res.Configuration c) {
        return c.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    /** 挂界面：inflate → 绑定 → 把动态内容全部重画一遍。可以重复调用。 */
    private void attachUi() {
        setPulse(false);                 // 动画持有旧视图引用，先停掉
        setContentView(R.layout.activity_main);
        bind();
        setupListeners();

        buildStatusRows();
        buildModeCards();
        rebuildList();
        refreshStatus();
        refreshModeSelection();
        setLogExpanded(logExpanded);
        setAdvExpanded(advExpanded);
        syncCaptureButtons();
        refreshCaptureUi();
        updateEnabledUi();

        // 日志窗口是全新的空容器，重画一遍已有的记录
        monitorBox.removeAllViews();
        logSeq = 0;
        boolean wasPaused = logPaused;
        logPaused = false;
        renderMonitor();
        logPaused = wasPaused;
        tvLogState.setText(logPaused ? "已暂停" : "");
        ((Button) findViewById(R.id.btnLogPause)).setText(logPaused ? "继续" : "暂停");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("capturing", capturing);
        out.putBoolean("capTarget", captureTarget);
        synchronized (capSrc) { out.putIntArray("capSrc", Mapping.toArr(capSrc)); }
        synchronized (capDst) { out.putIntArray("capDst", Mapping.toArr(capDst)); }
        out.putInt("pickFrom", pickFrom);
        out.putInt("pickTo", pickTo);
        out.putBoolean("logExpanded", logExpanded);
        out.putBoolean("advExpanded", advExpanded);
    }

    /** 只恢复字段，不碰视图 —— 视图由紧接着的 {@link #attachUi()} 按恢复好的值渲染 */
    private void restoreUiState(Bundle b) {
        capturing = b.getBoolean("capturing", false);
        captureTarget = b.getBoolean("capTarget", false);
        capSrc.clear();
        capDst.clear();
        int[] s = b.getIntArray("capSrc");
        if (s != null) for (int v : s) capSrc.add(v);
        int[] d = b.getIntArray("capDst");
        if (d != null) for (int v : d) capDst.add(v);
        pickFrom = b.getInt("pickFrom", KeyEvent.KEYCODE_CTRL_LEFT);
        pickTo = b.getInt("pickTo", KeyEvent.KEYCODE_META_LEFT);
        logExpanded = b.getBoolean("logExpanded", true);
        advExpanded = b.getBoolean("advExpanded", false);
        // 静态的捕捉标志要跟着恢复，否则引擎侧还在等按键、界面侧已经不认了
        KeyLog.capturing = capturing;
        KeyLog.captureTarget = captureTarget;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        rebuildList();
        refreshModeSelection();
        updateEnabledUi();
    }

    @Override
    protected void onDestroy() {
        PrivilegeManager.get(this).removeStateListener(this);
        ui.removeCallbacksAndMessages(null);
        setPulse(false);
        super.onDestroy();
    }

    @Override
    public void onPrivilegeStateChanged() {
        ui.post(this::refreshStatus);
    }

    private void bind() {
        swEnable = findViewById(R.id.swEnable);
        toggleDot = findViewById(R.id.toggleDot);
        tvEnableLabel = findViewById(R.id.tvEnableLabel);
        contentRoot = findViewById(R.id.contentRoot);
        bannerBox = findViewById(R.id.bannerBox);
        bannerTitle = findViewById(R.id.bannerTitle);
        bannerDesc = findViewById(R.id.bannerDesc);

        statusBox = findViewById(R.id.statusBox);
        tvHealth = findViewById(R.id.tvHealth);
        btnFixAll = findViewById(R.id.btnFixAll);

        modeBox = findViewById(R.id.modeBox);
        tvCurrentMode = findViewById(R.id.tvCurrentMode);

        logBody = findViewById(R.id.logBody);
        monitorScroll = findViewById(R.id.monitorScroll);
        monitorBox = findViewById(R.id.monitorBox);
        tvLogCount = findViewById(R.id.tvLogCount);
        tvLogState = findViewById(R.id.tvLogState);
        tvLogToggle = findViewById(R.id.tvLogToggle);
        ivLogChevron = findViewById(R.id.ivLogChevron);

        tvRuleCount = findViewById(R.id.tvRuleCount);
        listBox = findViewById(R.id.listBox);
        undoBox = findViewById(R.id.undoBox);
        tvUndoText = findViewById(R.id.tvUndoText);
        btnUndo = findViewById(R.id.btnUndo);

        captureBox = findViewById(R.id.captureBox);
        capDot = findViewById(R.id.capDot);
        tvCapState = findViewById(R.id.tvCapState);
        capRows = findViewById(R.id.capRows);
        btnCapSrc = findViewById(R.id.btnCapSrc);
        btnCapDst = findViewById(R.id.btnCapDst);
        fldFrom = findViewById(R.id.fldFrom);
        fldTo = findViewById(R.id.fldTo);
        tvFrom = findViewById(R.id.tvFrom);
        tvTo = findViewById(R.id.tvTo);
        cbConsume = findViewById(R.id.cbConsume);
        btnAdd = findViewById(R.id.btnAdd);

        advBody = findViewById(R.id.advBody);
        tvAdvToggle = findViewById(R.id.tvAdvToggle);
        ivAdvChevron = findViewById(R.id.ivAdvChevron);
        btnBackend = findViewById(R.id.btnBackend);
        btnDiag = findViewById(R.id.btnDiag);
    }

    private void setupListeners() {
        // 主开关
        swEnable.setOnClickListener(v -> {
            Ui.pop(v);
            setEnabled(!Prefs.enabled(this));
        });

        // 横幅：点一下执行当前最该做的事
        bannerBox.setOnClickListener(v -> {
            if (bannerAction != null) bannerAction.run();
        });

        btnFixAll.setOnClickListener(v -> fixAll());

        // 日志折叠
        findViewById(R.id.logHeader).setOnClickListener(v -> setLogExpanded(!logExpanded));
        findViewById(R.id.btnLogPause).setOnClickListener(v -> {
            logPaused = !logPaused;
            ((Button) v).setText(logPaused ? "继续" : "暂停");
            tvLogState.setText(logPaused ? "已暂停" : "");
            toast(logPaused ? "日志已暂停（按键仍在记录，只是不刷新）" : "日志已继续");
        });
        findViewById(R.id.btnLogCopy).setOnClickListener(v -> copyLog());
        findViewById(R.id.btnLogClear).setOnClickListener(v -> {
            KeyLog.clear();
            logSeq = KeyLog.lastSeq();
            monitorBox.removeAllViews();
            tvLogCount.setText("0");
        });
        // 长按日志区也能复制，不用先去找按钮
        monitorScroll.setOnLongClickListener(v -> {
            copyLog();
            return true;
        });

        // 规则
        btnResetRules = findViewById(R.id.btnResetRules);
        btnResetRules.setOnClickListener(v -> confirmApplyPreset(Prefs.mode(this), true));
        btnUndo.setOnClickListener(v -> undoDelete());

        // 捕捉
        btnCapSrc.setOnClickListener(v -> toggleCapture(false));
        btnCapDst.setOnClickListener(v -> toggleCapture(true));

        // 手选字段
        fldFrom.setOnClickListener(v -> KeyPicker.show(this, pickFrom, code -> {
            pickFrom = code;
            tvFrom.setText(KeyNames.name(code));
            Ui.pop(fldFrom);
        }));
        fldTo.setOnClickListener(v -> KeyPicker.show(this, pickTo, code -> {
            pickTo = code;
            tvTo.setText(KeyNames.name(code));
            Ui.pop(fldTo);
        }));

        btnAdd.setOnClickListener(v -> addRule());

        // 高级
        findViewById(R.id.advHeader).setOnClickListener(v -> setAdvExpanded(!advExpanded));
        findViewById(R.id.btnImeTest).setOnClickListener(v -> imeSendMeta(false));
        findViewById(R.id.btnImeCombo).setOnClickListener(v -> imeSendMeta(true));
        findViewById(R.id.btnImeSet).setOnClickListener(v -> openSettings(Settings.ACTION_INPUT_METHOD_SETTINGS, "打不开输入法设置"));
        btnBackend.setOnClickListener(v -> showBackendPicker());
        btnDiag.setOnClickListener(v -> copyDiagnostics());
        findViewById(R.id.btnWebView).setOnClickListener(v ->
                startActivity(new Intent(this, WebViewActivity.class)));
        findViewById(R.id.btnRestart).setOnClickListener(v -> {
            Ui.pop(v);
            restartInjector();
        });

        updateBackendButton();
        tvFrom.setText(KeyNames.name(pickFrom));
        tvTo.setText(KeyNames.name(pickTo));
    }

    /* ==================== 状态卡 ==================== */

    /** 一项自检的视图 + 它的修复动作 */
    private static class StatusRow {
        View dot;
        TextView pill, detail;
        Runnable action;
    }

    private void buildStatusRows() {
        statusBox.removeAllViews();
        statusRows.clear();

        addStatusRow("无障碍服务", "收不到按键事件，也看不到注入回读",
                () -> openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, "打不开无障碍设置"));
        addStatusRow("特权后端 (Shizuku / Root)", "用于启动 evdev 引擎（支持免 Root Shizuku 或可选 Root）",
                this::askPrivilege);
        addStatusRow("evdev 注入引擎", "在系统之前拿到按键，是映射的核心",
                this::restartInjector);
        addStatusRow("键盘独占", "独占后系统看不到原始按键，避免双触发",
                this::regrab);
        addStatusRow("桥接输入法", "Win/⌘ 被系统吞掉，只能靠它送进去",
                () -> openSettings(Settings.ACTION_INPUT_METHOD_SETTINGS, "打不开输入法设置"));
    }

    private void addStatusRow(String name, String detailText, Runnable action) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_status, statusBox, false);
        ((TextView) row.findViewById(R.id.name)).setText(name);
        StatusRow sr = new StatusRow();
        sr.dot = row.findViewById(R.id.dot);
        sr.pill = row.findViewById(R.id.pill);
        sr.detail = row.findViewById(R.id.detail);
        sr.action = action;
        // 先填上说明，第一次 refreshStatus 之前这行也不是空的
        sr.detail.setText(detailText);
        sr.detail.setVisibility(View.VISIBLE);
        row.setOnClickListener(v -> {
            Ui.pop(v);
            if (sr.action != null) sr.action.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (statusBox.getChildCount() > 0) lp.topMargin = Ui.dp(this, 6);
        statusBox.addView(row, lp);
        statusRows.add(sr);
    }

    private void refreshStatus() {
        UinputInjector inj = UinputInjector.get(this);
        PrivilegeManager priv = PrivilegeManager.get(this);

        boolean a11y = a11yOn();
        boolean shAlive = priv.shizukuAlive();
        boolean shPerm = priv.hasShizukuPermission();
        int prefBackend = Prefs.backend(this);
        int activeBackend = priv.activeBackend();
        boolean engine = inj != null && inj.isReady();
        boolean grabbed = inj != null && inj.isGrabbed();
        boolean ime = imeOn();

        okCount = 0;

        setRow(0, a11y ? ST_OK : ST_OFF,
                a11y ? "已开启" : "未开启",
                a11y ? null : "点这一行去开启");

        if (activeBackend == PrivilegeManager.ACTIVE_SHIZUKU) {
            setRow(1, ST_OK, "Shizuku 已授权",
                    priv.hasWriteSecureSettings() ? null : "点击授权自动配置（已可运行）");
        } else if (activeBackend == PrivilegeManager.ACTIVE_ROOT) {
            setRow(1, ST_OK, "Root 已就绪", null);
        } else if (prefBackend == Prefs.BACKEND_ROOT) {
            setRow(1, ST_OFF, "Root 不可用", "未检测到 su 权限，点此重新检测或切换后端");
        } else if (shAlive && !shPerm) {
            setRow(1, ST_WARN, "待授权", "点这一行申请 Shizuku 权限");
        } else {
            setRow(1, ST_OFF, "未就绪", "先打开 Shizuku App 启动服务（或在高级中切 Root）");
        }

        setRow(2, engine ? ST_OK : ST_OFF,
                engine ? "就绪" : "未就绪",
                engine ? null : (inj == null || inj.lastError().isEmpty()
                        ? "点这一行重启引擎" : inj.lastError()));

        setRow(3, grabbed ? ST_OK : ST_WARN,
                grabbed ? "已独占" : "未独占",
                grabbed ? null : "点这一行重新独占");

        setRow(4, ime ? ST_OK : ST_WARN,
                ime ? "已启用" : "未启用",
                ime ? null : "点这一行去切换输入法");

        updateBackendButton();

        int total = statusRows.size();
        tvHealth.setText(okCount + "/" + total + " 就绪");
        stylePill(tvHealth, okCount == total ? ST_OK : (okCount >= total - 2 ? ST_WARN : ST_OFF));

        // 全绿时不需要「修复」这个按钮，藏掉
        btnFixAll.setVisibility(okCount == total ? View.GONE : View.VISIBLE);

        refreshBanner(okCount, total);
    }

    private int okCount = 0;

    private void setRow(int i, int state, String pill, String detail) {
        if (i >= statusRows.size()) return;
        StatusRow r = statusRows.get(i);
        if (state == ST_OK) okCount++;

        r.dot.setBackgroundResource(state == ST_OK ? R.drawable.dot_ok
                : state == ST_WARN ? R.drawable.dot_warn : R.drawable.dot_off);
        r.pill.setText(pill);
        stylePill(r.pill, state);

        if (TextUtils.isEmpty(detail)) {
            r.detail.setVisibility(View.GONE);
        } else {
            r.detail.setVisibility(View.VISIBLE);
            r.detail.setText(detail);
        }
    }

    private void stylePill(TextView tv, int state) {
        tv.setBackgroundResource(state == ST_OK ? R.drawable.pill_ok
                : state == ST_WARN ? R.drawable.pill_warn : R.drawable.pill_off);
        tv.setTextColor(Ui.col(this, state == ST_OK ? R.color.success_text
                : state == ST_WARN ? R.color.warning_text : R.color.text_tertiary));
    }

    /** 顶部横幅：停用 / 还有几项没配好 / 全部就绪时隐藏 */
    private void refreshBanner(int ok, int total) {
        if (!Prefs.enabled(this)) {
            bannerBox.setVisibility(View.VISIBLE);
            bannerTitle.setText("映射已停用");
            bannerDesc.setText("按键会原样送到被控端。点这里重新启用。");
            bannerAction = () -> setEnabled(true);
            return;
        }
        if (ok < total) {
            bannerBox.setVisibility(View.VISIBLE);
            bannerTitle.setText("还有 " + (total - ok) + " 项待完成");
            bannerDesc.setText("点这里一键修复（重放无障碍 / 输入法 / 引擎 / 独占）");
            bannerAction = this::fixAll;
            return;
        }
        bannerBox.setVisibility(View.GONE);
    }

    /* ==================== 方案卡 ==================== */

    private static class ModeCard {
        View root, check;
        TextView title;
    }

    private void buildModeCards() {
        modeBox.removeAllViews();
        modeCards.clear();
        LayoutInflater inf = LayoutInflater.from(this);

        for (int mode = 0; mode < Presets.MODE_TITLES.length; mode++) {
            View card = inf.inflate(R.layout.item_mode, modeBox, false);
            TextView title = card.findViewById(R.id.title);
            title.setText(Presets.MODE_TITLES[mode]);
            ((TextView) card.findViewById(R.id.subtitle)).setText(Presets.MODE_SUBTITLES[mode]);
            fillModeKeys(card.findViewById(R.id.keyRow), mode);

            ModeCard mc = new ModeCard();
            mc.root = card;
            mc.check = card.findViewById(R.id.check);
            mc.title = title;
            modeCards.add(mc);

            final int m = mode;
            card.setOnClickListener(v -> {
                Ui.pop(v);
                confirmApplyPreset(m, false);
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (modeBox.getChildCount() > 0) lp.topMargin = Ui.dp(this, 8);
            modeBox.addView(card, lp);
        }
        refreshModeSelection();
    }

    /** 卡片底部那排「物理键 → 产出键」键帽 */
    private void fillModeKeys(LinearLayout row, int mode) {
        String[][] pairs = Presets.modeMap(mode);
        if (pairs.length == 0) {
            row.addView(Ui.label(this, "规则完全由你自己定，不受预设影响"));
            return;
        }
        float h = Ui.smallKeyHeight(this);
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) Ui.addGap(this, row, 10);
            Ui.addKeycap(this, row, pairs[i][0], Ui.KEY_MUTE, h);
            Ui.addArrow(this, row);
            Ui.addKeycap(this, row, pairs[i][1], Ui.KEY_ACCENT, h);
        }
    }

    private void refreshModeSelection() {
        int cur = Prefs.mode(this);
        for (int i = 0; i < modeCards.size(); i++) {
            boolean sel = (i == cur);
            ModeCard mc = modeCards.get(i);
            mc.root.setSelected(sel);
            mc.check.setVisibility(sel ? View.VISIBLE : View.GONE);
            mc.title.setTextColor(Ui.col(this, sel ? R.color.primary_text : R.color.text_primary));
        }
        if (tvCurrentMode != null) {
            String name = cur >= 0 && cur < Presets.MODE_TITLES.length
                    ? Presets.MODE_TITLES[cur] : "未知";
            tvCurrentMode.setText("当前：" + name);
            tvCurrentMode.setBackgroundResource(R.drawable.pill_ok);
            tvCurrentMode.setTextColor(Ui.col(this, R.color.primary_text));
        }
        // 「自定义」没有对应的预设，所以不给「恢复预设」这个按钮 —— 要回预设请点方案卡片
        btnResetRules.setVisibility(cur == Presets.MODE_CUSTOM ? View.GONE : View.VISIBLE);
    }

    /**
     * 套用方案。
     *
     * <p>会覆盖规则，所以当前如果是「自定义」且规则非空，先问一句 ——
     * 这是不可逆操作，不该悄悄执行。
     * <p>注意 {@link Presets#MODE_CUSTOM} 不是「预设」，切过去只是停用预设语义，
     * 现有规则原样保留。
     */
    private void confirmApplyPreset(int mode, boolean fromResetButton) {
        if (mode == Presets.MODE_CUSTOM) {
            if (fromResetButton) return;      // 自定义没有预设可恢复，按钮本身也藏起来了
            Prefs.setMode(this, mode);
            refreshModeSelection();
            toast("已切到自定义：现有规则原样保留");
            return;
        }
        if (mode == Prefs.mode(this) && !fromResetButton) return;

        int n = Prefs.maps(this).size();
        if (Prefs.mode(this) == Presets.MODE_CUSTOM && n > 0) {
            new AlertDialog.Builder(this)
                    .setTitle("会覆盖自定义规则")
                    .setMessage("套用「" + Presets.MODE_TITLES[mode] + "」会丢掉现在这 " + n + " 条规则。")
                    .setPositiveButton("套用", (d, w) -> doApplyPreset(mode))
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        doApplyPreset(mode);
    }

    private void doApplyPreset(int mode) {
        Prefs.applyPreset(this, mode);
        Prefs.setEnabled(this, true);
        refreshModeSelection();
        rebuildList();
        reloadService();
        updateEnabledUi();
        if (mode < modeCards.size()) Ui.pop(modeCards.get(mode).root);
        toast("已套用：" + Presets.modeName(mode));
        KeyLog.add("★ 已套用方案：" + Presets.modeName(mode));
    }

    /* ==================== 规则列表 ==================== */

    private void rebuildList() {
        if (listBox == null) return;
        listBox.removeAllViews();

        List<Mapping> list = Prefs.maps(this);
        tvRuleCount.setText(String.valueOf(list.size()));

        if (list.isEmpty()) {
            listBox.addView(emptyRulesView());
            return;
        }

        LayoutInflater inf = LayoutInflater.from(this);
        for (Mapping m : list) {
            View row = inf.inflate(R.layout.item_rule, listBox, false);

            LinearLayout fromBox = row.findViewById(R.id.fromBox);
            LinearLayout toBox = row.findViewById(R.id.toBox);
            if (m.scan != 0) {
                Ui.addKeycap(this, fromBox, "语言切换键", Ui.KEY_NORMAL);
            } else {
                Ui.addCombo(this, fromBox, m.from, false);
            }
            Ui.addCombo(this, toBox, m.to, true);

            row.findViewById(R.id.tag).setVisibility(m.consume ? View.VISIBLE : View.GONE);
            row.findViewById(R.id.btnDelete).setOnClickListener(v -> {
                Ui.pop(v);
                deleteRule(m);
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (listBox.getChildCount() > 0) lp.topMargin = Ui.dp(this, 6);
            listBox.addView(row, lp);
        }
    }

    /** 空状态：别只写「暂无规则」，得告诉人下一步做什么 */
    private View emptyRulesView() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(0, Ui.dp(this, 18), 0, Ui.dp(this, 18));

        ImageView ic = new ImageView(this);
        ic.setImageResource(R.drawable.ic_keyboard);
        ic.setColorFilter(Ui.col(this, R.color.text_tertiary));
        box.addView(ic, new LinearLayout.LayoutParams(Ui.dp(this, 32), Ui.dp(this, 32)));

        TextView tv = new TextView(this);
        tv.setText("还没有规则\n在下面加一条，或点右上角「恢复预设」");
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, getResources().getDimension(R.dimen.fs_label));
        tv.setTextColor(Ui.col(this, R.color.text_tertiary));
        tv.setLineSpacing(0f, 1.4f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        box.addView(tv, lp);
        return box;
    }

    /**
     * 删除一条规则。
     *
     * <p>注意这里用 {@link #sameMapping} 做内容比较，不能用 {@code ==}：
     * {@link Prefs#maps} 每次调用都会重新解析出一批新对象，引用比较永远不等，
     * 删不掉任何东西。
     */
    private void deleteRule(Mapping m) {
        List<Mapping> cur = Prefs.maps(this);
        undoSnapshot = new ArrayList<>(cur);
        undoMode = Prefs.mode(this);

        List<Mapping> out = new ArrayList<>();
        for (Mapping x : cur) if (!sameMapping(x, m)) out.add(x);

        Prefs.setMode(this, Presets.MODE_CUSTOM);
        Prefs.save(this, out);
        rebuildList();
        reloadService();
        refreshModeSelection();

        String desc = m.fromText() + " → " + m.toText();
        showUndo("已删除：" + desc);
        KeyLog.add("★ 已删除规则：" + desc);
    }

    private static boolean sameMapping(Mapping a, Mapping b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.serialize().equals(b.serialize());
    }

    private void showUndo(String text) {
        undoBox.setVisibility(View.VISIBLE);
        tvUndoText.setText(text);
        if (hideUndo != null) ui.removeCallbacks(hideUndo);
        hideUndo = () -> undoBox.setVisibility(View.GONE);
        ui.postDelayed(hideUndo, 6000);
    }

    private void undoDelete() {
        if (undoSnapshot == null) return;
        Prefs.setMode(this, undoMode);
        Prefs.save(this, undoSnapshot);
        undoSnapshot = null;
        undoBox.setVisibility(View.GONE);
        rebuildList();
        reloadService();
        refreshModeSelection();
        toast("已恢复");
    }

    /* ==================== 捕捉 ==================== */

    private void toggleCapture(boolean target) {
        if (capturing && captureTarget == target) {
            endCapture();
            return;
        }
        capturing = true;
        captureTarget = target;
        KeyLog.capturing = true;
        KeyLog.captureTarget = target;

        if (target) {
            synchronized (capDst) { capDst.clear(); }
        } else {
            synchronized (capSrc) { capSrc.clear(); }
        }

        syncCaptureButtons();
        refreshCaptureUi();
        KeyLog.add("★ 进入捕捉模式（" + (target ? "目标键" : "源键") + "）—— 请按键盘");
    }

    private void endCapture() {
        capturing = false;
        KeyLog.capturing = false;
        syncCaptureButtons();
        refreshCaptureUi();
    }

    private void syncCaptureButtons() {
        boolean srcOn = capturing && !captureTarget;
        boolean dstOn = capturing && captureTarget;
        btnCapSrc.setActivated(srcOn);
        btnCapDst.setActivated(dstOn);
        ((Button) btnCapSrc).setText(srcOn ? "监听中…点此取消" : "捕捉源键");
        ((Button) btnCapDst).setText(dstOn ? "监听中…点此取消" : "捕捉目标键");
    }

    private void refreshCaptureUi() {
        boolean any = capturing || !capSrc.isEmpty() || !capDst.isEmpty();
        captureBox.setVisibility(any ? View.VISIBLE : View.GONE);
        if (!any) {
            setPulse(false);
            return;
        }

        if (capturing) {
            tvCapState.setText(captureTarget
                    ? "正在监听目标键… 按一下实体键（再点按钮取消）"
                    : "正在监听源键… 按一下实体键（再点按钮取消）");
            capDot.setBackgroundResource(R.drawable.dot_warn);
        } else {
            tvCapState.setText("已捕捉 —— 点下面「添加规则」让它生效");
            capDot.setBackgroundResource(R.drawable.dot_ok);
        }
        setPulse(capturing);

        capRows.removeAllViews();
        if (!capSrc.isEmpty()) addCapRow("源键", capSrc, false);
        if (!capDst.isEmpty()) addCapRow("目标键", capDst, true);
    }

    private void addCapRow(String label, List<Integer> keys, boolean accent) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.label(this, label),
                new LinearLayout.LayoutParams(Ui.dp(this, 54), ViewGroup.LayoutParams.WRAP_CONTENT));

        synchronized (keys) {
            for (int ev : keys) {
                int ac = EvdevMap.toAndroid(ev);
                Ui.addKeycap(this, row, ac > 0 ? KeyNames.name(ac) : ("evdev " + ev),
                        accent ? Ui.KEY_ACCENT : Ui.KEY_NORMAL);
            }
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (capRows.getChildCount() > 0) lp.topMargin = Ui.dp(this, 6);
        capRows.addView(row, lp);
    }

    private void setPulse(boolean on) {
        if (on) {
            if (pulse == null) {
                pulse = ObjectAnimator.ofFloat(capDot, "alpha", 1f, 0.25f);
                pulse.setDuration(650);
                pulse.setRepeatMode(ValueAnimator.REVERSE);
                pulse.setRepeatCount(ValueAnimator.INFINITE);
                pulse.setInterpolator(new LinearInterpolator());
            }
            if (!pulse.isStarted()) pulse.start();
        } else if (pulse != null && pulse.isStarted()) {
            pulse.cancel();
            capDot.setAlpha(1f);
        }
    }

    private List<Integer> pickToEvdev(int androidCode) {
        List<Integer> l = new ArrayList<>();
        int ev = EvdevMap.toEvdev(androidCode);
        if (ev > 0) l.add(ev);
        return l;
    }

    private void addRule() {
        // 捕捉结果优先（它拿到的是真实 evdev 码，组合键也在这里）
        List<Integer> srcUse;
        List<Integer> dstUse;
        synchronized (capSrc) { srcUse = new ArrayList<>(capSrc); }
        synchronized (capDst) { dstUse = new ArrayList<>(capDst); }
        if (srcUse.isEmpty()) srcUse = pickToEvdev(pickFrom);
        if (dstUse.isEmpty()) dstUse = pickToEvdev(pickTo);

        if (srcUse.isEmpty() || dstUse.isEmpty()) {
            toast("请先选好源键和目标键");
            return;
        }

        endCapture();

        List<Mapping> list = Prefs.maps(this);
        Mapping fresh = new Mapping(Mapping.toArr(srcUse), Mapping.toArr(dstUse), cbConsume.isChecked());

        // 同一个源键只留一条：再添加就是「改」，不是「加」
        List<Mapping> out = new ArrayList<>();
        boolean replaced = false;
        for (Mapping x : list) {
            if (sameSource(x, fresh)) { replaced = true; continue; }
            out.add(x);
        }
        out.add(fresh);

        Prefs.setMode(this, Presets.MODE_CUSTOM);
        Prefs.save(this, out);
        rebuildList();
        reloadService();
        refreshModeSelection();

        String desc = Mapping.comboText(srcUse) + " → " + Mapping.comboText(dstUse);
        KeyLog.add("★ 已添加映射：" + desc);
        synchronized (capSrc) { capSrc.clear(); }
        synchronized (capDst) { capDst.clear(); }
        refreshCaptureUi();
        Ui.pop(btnAdd);
        toast(replaced ? "已更新（同源键的旧规则被替换）" : "已添加");
    }

    /** 两条规则的「源」是不是同一个键 */
    private static boolean sameSource(Mapping a, Mapping b) {
        if (a.scan != 0 || b.scan != 0) return a.scan != 0 && a.scan == b.scan;
        if (a.from.length != b.from.length) return false;
        for (int i = 0; i < a.from.length; i++) if (a.from[i] != b.from[i]) return false;
        return true;
    }

    /* ==================== 实时日志 ==================== */

    private void setLogExpanded(boolean v) {
        logExpanded = v;
        logBody.setVisibility(v ? View.VISIBLE : View.GONE);
        tvLogToggle.setText(v ? "收起" : "展开");
        ivLogChevron.setRotation(v ? 0f : -90f);
        if (v) scrollLogToEnd();
    }

    private void setAdvExpanded(boolean v) {
        advExpanded = v;
        advBody.setVisibility(v ? View.VISIBLE : View.GONE);
        tvAdvToggle.setText(v ? "收起" : "展开");
        ivAdvChevron.setRotation(v ? 90f : 0f);
    }

    private void scrollLogToEnd() {
        monitorScroll.post(() -> monitorScroll.fullScroll(View.FOCUS_DOWN));
    }

    /** 增量渲染：只追加 seq 比上次大的行，不整块重建 */
    private void renderMonitor() {
        if (logPaused) return;

        List<KeyLog.Entry> all = KeyLog.snapshot();
        if (all.isEmpty()) return;

        boolean stick = atLogBottom();
        boolean added = false;
        for (KeyLog.Entry e : all) {
            if (e.seq <= logSeq) continue;
            appendLogLine(e);
            logSeq = e.seq;
            added = true;
        }
        if (!added) return;

        while (monitorBox.getChildCount() > 160) monitorBox.removeViewAt(0);
        tvLogCount.setText(String.valueOf(all.size()));
        if (stick) scrollLogToEnd();
    }

    private boolean atLogBottom() {
        View child = monitorScroll.getChildAt(0);
        if (child == null) return true;
        return monitorScroll.getScrollY() + monitorScroll.getHeight()
                >= child.getHeight() - Ui.dp(this, 24);
    }

    private void appendLogLine(KeyLog.Entry e) {
        TextView tv = new TextView(this);
        tv.setTextAppearance(R.style.T_Mono);
        tv.setTypeface(Typeface.MONOSPACE);

        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(e.time);
        sb.setSpan(new ForegroundColorSpan(Ui.col(this, R.color.log_time)),
                0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("  ");
        int start = sb.length();
        sb.append(e.text);
        sb.setSpan(new ForegroundColorSpan(logColor(e.text)),
                start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        tv.setText(sb);
        tv.setLineSpacing(0f, 1.18f);
        monitorBox.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** 日志分级配色：成功绿、关键黄、按键蓝、其余灰 */
    private int logColor(String t) {
        if (t.startsWith("✔") || t.startsWith("【APP收到】")) return Ui.col(this, R.color.log_ok);
        if (t.startsWith("★")) return Ui.col(this, R.color.log_star);
        if (t.startsWith("↩") || t.startsWith("↓") || t.startsWith("↑")) {
            return Ui.col(this, R.color.log_key);
        }
        return Ui.col(this, R.color.log_normal);
    }

    private void copyLog() {
        List<KeyLog.Entry> all = KeyLog.snapshot();
        int from = Math.max(0, all.size() - 80);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < all.size(); i++) {
            sb.append(all.get(i).time).append("  ").append(all.get(i).text).append('\n');
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("PadKeyMap 日志", sb.toString()));
            toast("已复制 " + (all.size() - from) + " 行");
        } catch (Throwable t) {
            toast("复制失败");
        }
    }

    /* ==================== 轮询（仅刷 UI，后台守护统一由 KeepAliveService 协调） ==================== */

    private void poll() {
        renderMonitor();
        // 状态查询要读 Shizuku binder，没必要每 350ms 来一次
        if (++pollTick % 6 == 0) refreshStatus();
        ui.postDelayed(this::poll, 350);
    }

    /* ==================== 动作 ==================== */

    /** 主开关：写状态 + 更新外观 + 通知唯一后台协调器启停引擎 */
    private void setEnabled(boolean on) {
        Prefs.setEnabled(this, on);
        updateEnabledUi();
        KeepAliveService.syncNow(this);
        ui.postDelayed(this::refreshStatus, 600);
        toast(on ? "映射已启用" : "映射已停用，按键将原样直通");
    }

    private void updateEnabledUi() {
        boolean on = Prefs.enabled(this);
        swEnable.setSelected(on);
        toggleDot.setBackgroundResource(on ? R.drawable.dot_ok : R.drawable.dot_off);
        tvEnableLabel.setText(on ? "映射已启用" : "映射已停用");
        tvEnableLabel.setTextColor(Ui.col(this, on ? R.color.primary_text : R.color.text_tertiary));
        contentRoot.setAlpha(on ? 1f : 0.42f);
        refreshStatus();   // 横幅的三种状态都在 refreshStatus 里统一算
    }

    private void fixAll() {
        toast("正在修复…");
        KeyLog.add("★ 一键修复：增量重放无障碍 / 输入法 / 引擎 / 独占");
        if (!Prefs.enabled(this)) {
            Prefs.setEnabled(this, true);
            updateEnabledUi();
        }
        UinputInjector.get(this).setListener(this);
        KeepAliveService.restartEngine(this);
        ui.postDelayed(() -> {
            refreshStatus();
            UinputInjector inj = UinputInjector.get(this);
            if (inj.isReady()) toast("修复完成，引擎已就绪");
            else toast("修复未完全就绪：" + (inj.lastError().isEmpty() ? "请检查上方状态" : inj.lastError()));
        }, 1800);
    }

    /** 用户主动点的重启：交由 KeepAliveService 串行协调并在完成后提示结果 */
    private void restartInjector() {
        UinputInjector.get(this).setListener(this);
        KeepAliveService.restartEngine(this);
        ui.postDelayed(() -> {
            refreshStatus();
            UinputInjector inj = UinputInjector.get(this);
            if (!inj.isReady() && !inj.lastError().isEmpty()) {
                toast("引擎启动失败：" + inj.lastError());
            }
        }, 1600);
    }

    private void regrab() {
        UinputInjector inj = UinputInjector.get(this);
        if (inj == null) return;
        inj.grabAuto();
        ui.postDelayed(this::refreshStatus, 600);
        toast("已重新尝试独占键盘");
    }

    private void askPrivilege() {
        PrivilegeManager priv = PrivilegeManager.get(this);
        int pref = Prefs.backend(this);
        if (pref == Prefs.BACKEND_ROOT) {
            toast("正在重新检测 Root (su) 权限…");
            priv.probeRootAsync(true);
            KeepAliveService.syncNow(this);
            return;
        }
        if (priv.shizukuAlive() && !priv.hasShizukuPermission()) {
            priv.requestShizukuPermission();
            toast("已请求 Shizuku 权限，弹窗里点「允许」");
            return;
        }
        if (priv.activeBackend() == PrivilegeManager.ACTIVE_NONE) {
            toast("Shizuku 未运行：请先打开 Shizuku App 启动服务（或在高级中切 Root）");
            priv.probeRootAsync(true);
            return;
        }
        KeepAliveService.syncNow(this);
        toast("权限后端已就绪：" + priv.activeBackendName());
    }

    private void updateBackendButton() {
        if (btnBackend == null) return;
        int b = Prefs.backend(this);
        String shortName = b == Prefs.BACKEND_SHIZUKU ? "仅 Shizuku"
                : (b == Prefs.BACKEND_ROOT ? "仅 Root" : "自动");
        btnBackend.setText("权限后端：" + shortName);
    }

    private void showBackendPicker() {
        final String[] items = {
                Prefs.backendLabel(Prefs.BACKEND_AUTO),
                Prefs.backendLabel(Prefs.BACKEND_SHIZUKU),
                Prefs.backendLabel(Prefs.BACKEND_ROOT),
        };
        int cur = Prefs.backend(this);
        new AlertDialog.Builder(this)
                .setTitle("选择权限后端")
                .setSingleChoiceItems(items, cur, (d, which) -> {
                    Prefs.setBackend(this, which);
                    updateBackendButton();
                    d.dismiss();
                    PrivilegeManager.get(this).probeRootAsync(true);
                    KeepAliveService.restartEngine(this);
                    KeyLog.add("★ 权限后端已切换为：" + Prefs.backendLabel(which));
                    toast("已切换：" + Prefs.backendLabel(which));
                    ui.postDelayed(this::refreshStatus, 1000);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void copyDiagnostics() {
        toast("正在采集诊断信息…");
        new Thread(() -> {
            String report = UinputInjector.get(this).buildDiagnosticReport();
            ui.post(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("PadKeyMap 诊断报告", report));
                    KeyLog.add("★ 已复制诊断报告（" + report.length() + " 字符）");
                    toast("已复制诊断报告到剪贴板");
                } catch (Throwable t) {
                    toast("复制诊断信息失败");
                }
            });
        }, "pm-diag").start();
    }

    private void openSettings(String action, String errMsg) {
        try {
            startActivity(new Intent(action));
        } catch (Exception e) {
            toast(errMsg);
        }
    }

    private void imeSendMeta(boolean combo) {
        PadKeyMapIme ime = PadKeyMapIme.get();
        if (ime == null) {
            toast("IME 未启动：先把 PadKeyMap 桥接输入法设为当前输入法");
            return;
        }
        if (!ime.isConnected()) {
            toast("IME 没有输入连接：先点一下网页里的输入框");
            return;
        }
        if (combo) {
            ime.sendCombo(new int[]{KeyEvent.KEYCODE_META_LEFT}, KeyEvent.KEYCODE_A);
            KeyLog.add("★ IME 已发送 Meta+A");
            toast("已通过 IME 发送 Meta+A");
        } else {
            ime.sendKey(KeyEvent.KEYCODE_META_LEFT);
            KeyLog.add("★ IME 已发送 KEYCODE_META_LEFT");
            toast("已通过 IME 发送 Win 键");
        }
    }

    /** 重放映射表（改预设 / 改通道后调用） */
    private void reloadService() {
        UinputInjector inj = UinputInjector.get(this);
        if (inj != null && inj.isReady()) inj.setMaps(Prefs.maps(this));
    }

    /* ==================== 环境查询 ==================== */

    private boolean a11yOn() {
        try {
            String s = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return !TextUtils.isEmpty(s) && s.contains(getPackageName()) && s.contains("RemapService");
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean imeOn() {
        try {
            String cur = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
            return cur != null && cur.startsWith(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /* ==================== UinputInjector.Listener ==================== */

    @Override
    public void onKey(int evdev, int value, boolean mapped) {
        int ac = EvdevMap.toAndroid(evdev);
        String nm = ac > 0 ? KeyNames.name(ac) : ("evdev " + evdev);

        // evdev 约定：1 = 按下，0 = 抬起，2 = 长按重复
        if (value == 2) return;
        String act = value == 1 ? "↓" : "↑";
        KeyLog.add((mapped ? "✔ " : act + " ") + nm + "   [evdev " + evdev + "]"
                + (mapped ? "  已映射/已拦截" : "  直通"));

        if (KeyLog.capturing && value == 1) {
            List<Integer> target = KeyLog.captureTarget ? capDst : capSrc;
            boolean fresh;
            synchronized (target) {
                fresh = !target.contains(evdev);
                if (fresh) target.add(evdev);
            }
            if (fresh) {
                KeyLog.add("★ 捕捉到 " + nm + "   [evdev " + evdev + "]");
                ui.post(this::refreshCaptureUi);
            }
        }
    }

    @Override
    public void onInfo(String msg) {
        KeyLog.add("【daemon】" + msg);
    }

    /** 应用层到底能不能收到注入的键 —— 直接在这里验证 */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            KeyLog.add("【APP收到】" + KeyNames.name(event.getKeyCode())
                    + "  keycode=" + event.getKeyCode()
                    + "  deviceId=" + event.getDeviceId());
        }
        return super.dispatchKeyEvent(event);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
