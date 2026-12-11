# PadKeyMap —— 磁吸键盘修饰键重映射

把联想磁吸键盘的**语言切换键**映射成 **Win / ⌘**，且**不 root**。

> 目标场景：UU远程 / 网页键盘检测 / 任何前台 App，按下语言切换键 = 按下 Win 键。

---

## 一、快速开始

```bash
bash build.sh                    # 编译 native 引擎并打包 PadKeyMap.apk
bash setup.sh                    # 完整部署：装 APK + 授 WRITE_SECURE_SETTINGS + 拉起引擎 + 自检
bash setup.sh check              # 只自检，不改动任何东西
bash setup.sh fix                # 只修复掉线的部分
bash setup.sh --wifi             # 扫描局域网无线调试设备（adb mdns）并自动连接部署
bash setup.sh -s <serial> check  # 多设备时指定目标序列号（也支持 ADB_SERIAL 环境变量）
```

**所有 adb 命令必须在平板所连接的机器上执行**（本项目里是 Linux 服务器），不是被控端 Mac。

自检全绿时应该看到：

```
════════ PadKeyMap 健康检查 ════════
  ✓ Shizuku server 运行中
  ✓ padkeymapd 引擎运行中
  ✓ 键盘已独占（主键盘 + 功能键行）
  ✓ 虚拟键盘无 DPAD（外部 App 才能收到按键）
  ✓ 输入法 = PadKeyMapIme（IME 桥接前提）
  ✓ 本 App 无障碍服务已启用
  ✓ UU远程「键盘外设」无障碍服务已启用
  全部正常（7 项）—— 语言切换键 → Win 可用
```

---

## 二、为什么这么复杂 —— 平台限制

Android 的 `PhoneWindowManager.interceptKeyBeforeDispatching()` 会**吞掉 `KEYCODE_META_LEFT/RIGHT`**。
实测证据：

```
注入 Meta (evdev 125，不吞) → 页面收到: LAST_KEY=(空)  KEY_CODE=-     ← 被系统吃了
注入 A    (evdev 30)        → 页面收到: LAST_KEY=a     KEY_CODE=65    ✓
```

所以**任何第三方 App 都收不到 Meta 键**。只有两条路能绕过：

| 通道 | 原理 | 前提 |
|---|---|---|
| **WebView 直投** | 直接调 `WebView.dispatchKeyEvent()`，不经过系统输入栈 | 必须是我们自己的 WebView |
| **IME 桥接** | `InputConnection.sendKeyEvent()` 绕过 InputDispatcher | 前台必须有可编辑焦点 |
| **无障碍层** | 无障碍在系统吞键**之前**拿事件 | App 需用无障碍抓键（如 UU远程） |

第三条是**给 UU远程 这类远控 App 用的关键**：它们自带无障碍服务抓键，所以能收到我们经 uinput 注入的 Meta。

---

## 三、整体架构

```
┌─────────────────────────────────────────────────────────────┐
│  联想磁吸键盘（三个独立输入节点）                              │
│    event4  主键盘      （146 个键）                          │
│    event5  功能键行    （11 个键，语言切换键在这里）★         │
│    event6  触摸板      （正确跳过）                          │
└──────────────────────┬──────────────────────────────────────┘
                       │  EVIOCGRAB 独占（系统 InputReader 收不到）
                       ▼
┌─────────────────────────────────────────────────────────────┐
│  padkeymapd（shell 身份运行，evdev 层做映射与分流）           │
└──────────────────────┬──────────────────────────────────────┘
                       │  按目标分流
        ┌──────────────┼──────────────┬────────────────────┐
        ▼              ▼              ▼                    ▼
   普通键          方向键 ×4      语言切换键            其他
        │              │              │
        │              │              ├─ ① 内置浏览器前台 → WebView 直投 → Win
        │              │              ├─ ② 有可编辑焦点   → IME 桥接   → Win
        │              │              └─ ③ 其他（UU远程）→ uinput 注入 Meta
        │              │                                   （无障碍层可见）★
        │              │
        │              └─ 内置浏览器：WebView 直投
        │                 其他 App  ：Shizuku `input keyevent`
        │
        └─ 内置浏览器：WebView 直投
           其他 App  ：uinput 虚拟键盘（已去掉 DPAD）
```

---

## 四、关键设计点（都是踩坑换来的）

### 1. 语言切换键靠 **MSC_SCAN** 匹配，不是 evdev 码

```
键事件 evdev=240  scancode=0xc0390  android=-1
        ↑                  ↑
   KEY_UNKNOWN      真正的身份在这里
```

keylayout 里是 `key usage 0x0c0390 LANGUAGE_SWITCH` —— HID 消费页 usage 匹配。
所以引擎支持按 `MSC_SCAN` 吞键（daemon 命令 `S`）。

### 2. 磁吸键盘有 **三个**输入节点，必须都抓

只抓主键盘 → 语言切换键在 `event5` 上，永远收不到。

抓取规则：`完整字母键盘` **或** `功能键行节点（≥8 个 KEY 且含 BACK/HOMEPAGE 等）`，并排除内置设备（`qwerty` / `gpio-keys` / `uinput` …）。

### 3. 虚拟键盘**不能**凑齐 `DPAD` 五件套（必须排除 `DPAD_CENTER`）

Android `EventHub` 在检测到单个输入设备同时具备 `DPAD_UP + DPAD_DOWN + DPAD_LEFT + DPAD_RIGHT + DPAD_CENTER` 时，才会给它加上 `AINPUT_SOURCE_DPAD`（`Sources 0x301`），导致 Chrome / UU远程 拒收整个设备的事件。

```
含 KEY_SELECT(353=DPAD_CENTER) + 四方向键 → Sources 0x301（带 DPAD）→ 全部拒收 ✗
排除 352/353/232/BTN_DPAD_* + 保留四方向键 → Sources 0x101（纯键盘）→ 原生直通 ✓
```

因此 `padkeymapd` 在保留完整四个方向键的同时精准排除 `DPAD_CENTER`（`353` 等），实现 0ms 原生直通、长按连发与 `Shift/Ctrl/Alt + 方向键` 组合键；内置浏览器前台仍走 WebView 全键直投，App 侧亦保留 Shizuku Binder `IInputManager.injectInputEvent` 注入能力。

### 4. 兜底注入必须**直写 uinput**，否则死循环

```
兜底注入 Meta → 引擎又读到 → 命中映射规则 → 再兜底 → 无限循环
```

daemon 新增 `I <evdev> <0|1>` 命令：直写 uinput，绕过映射逻辑。

### 5. 系统会周期性重置**输入法**和**无障碍服务**

- 首次运行会自动尝试授予 `WRITE_SECURE_SETTINGS`（重启永久保留），之后直接原生写 `Settings.Secure` 做**增量合并**（绝不覆盖设备上用户已开启的其他无障碍服务），零子进程开销。
- 后台守护统一收敛到 `KeepAliveService` 单看门狗（串行线程 + Shizuku Binder 事件监听即时恢复），并严格尊重总开关状态（关闭总开关即停引擎、不再重拉）。
- 支持权限后端策略切换（**自动优先 Shizuku / 仅 Shizuku / 仅 Root**），并在「高级」区提供一键复制结构化诊断报告（含 `padkeymapd` 原始 stderr 日志与虚拟键盘状态）。

---

## 五、daemon 命令参考

| 命令 | 作用 |
|---|---|
| `A` | 自动发现并独占所有外接键盘 |
| `G` | 报告独占状态 |
| `M <规则>` | 下发映射表 |
| `X <evdev,…>` | 按 evdev 码吞键（交给 App 桥接/直投） |
| `S <hex,…>` | 按 MSC_SCAN 吞键（语言切换键用这个） |
| `K <evdev,…>` | 常驻吞键（方向键） |
| `B <0\|1>` | 全键吞模式（WebView 前台时开） |
| `I <evdev> <0\|1>` | **直写 uinput**（绕过映射，兜底注入用） |
| `P <evdev>` / `L <evdev>` | 测试：按下 / 抬起（走完整链路） |
| `Z <evdev> <hexscan>` | 测试：带扫描码按一下 |
| `R <delay> <period>` | 调整长按自动连发参数（默认 `400 45` ms，`0 0` 关闭） |
| `D` | 打印发现的设备 |
| `U` / `C` / `Q` | 取消独占 / 查看 / 退出 |

---

## 六、适配方案

**核心问题：键盘习惯是跟着人走的，不是跟着系统走的。**
Windows 习惯的人按 `Ctrl+C/V` 复制粘贴，Mac 习惯的人按 `⌘+C/V`。
所以同一个物理键在不同被控系统上该产出不同的键。

| 方案 | Ctrl（最左） | Win 键位 | Alt（第3） | 适合谁 |
|---|---|---|---|---|
| **Windows** | Ctrl | Win | Alt | 远程控 Windows |
| **macOS** | Ctrl | ⌘ | ⌥ Option | 本来就用 Mac 的人 |
| **macOS（Windows 键位习惯）** | **⌘ Command** | **^ Control** | ⌥ Option | **用 Windows 肌肉记忆远程控 Mac** |

「Win 键位」= 外接键盘上真实的 Win 键，以及扮演 Win 的**语言切换键**（两者同目标）。

第三个方案就是 macOS「系统设置 → 键盘 → 修饰键」那页的
*Control 键 → ⌘ Command 键* / *Command 键 → ^ Control 键* 互换，
只不过做在平板侧 —— **不用改被控端**，也不受 macOS「按设备分别设置」的限制
（UU远程 的虚拟键盘在被控端是另一个设备，那边的设置管不到它）。

它把 Windows 的修饰键布局原样搬到 Mac 上：

| Windows 键盘 | Mac 键盘 | 产出 |
|---|---|---|
| `Ctrl`（最左） | `control` | **⌘ Command** |
| `Win`（第 2） | `command` | **^ Control** |
| `Alt`（第 3） | `option` | ⌥ Option（不变） |

于是按 Windows 肌肉记忆的 `Ctrl+C/V`，在被控 Mac 上就是 `⌘+C/V`。
Alt 不用动 —— 在 macOS 上 Option 本来就是 Alt 键，位置也对得上。

Alt / Shift 一律保持原样。

### 切换方案

```bash
adb shell 'am broadcast -a com.dsh.padkeymap.SET_MODE --ei mode 0 -f 0x01000000'   # macOS
adb shell 'am broadcast -a com.dsh.padkeymap.SET_MODE --ei mode 1 -f 0x01000000'   # Windows
adb shell 'am broadcast -a com.dsh.padkeymap.SET_MODE --ei mode 2 -f 0x01000000'   # macOS(Windows 键位)
```

也可以直接在 App 的「④ 适配方案」里点选。

### 实测（内置浏览器 JS 探针读出的原始事件）

```
Windows 方案:            左Ctrl → key=Control code=ControlLeft
                        Win键 → key=Meta    code=MetaLeft
macOS 方案:              左Ctrl → key=Control code=ControlLeft
macOS(Windows 键位):     左Ctrl → key=Meta    code=MetaLeft   ← Ctrl 变 ⌘
                        Win键 → key=Control code=ControlLeft ← ⌘ 变 Ctrl
```


## 七、验证方法

### 站点级（内置浏览器）

```bash
adb shell 'am start -a android.intent.action.VIEW -d "pkweb://open?url=https%3A%2F%2Fwww.keyboardtest.cn%2F"'
# 按语言切换键 → 站点虚拟键盘上的 Win 键点亮
```

### 页面 JS 探针（最权威）

```bash
adb shell 'am broadcast -a com.dsh.padkeymap.WV_PROBE -f 0x01000000'   # 装探针
adb shell 'am broadcast -a com.dsh.padkeymap.WV_READ  -f 0x01000000'   # 读结果
adb logcat -d -s PadKeyMap | grep "probe read"
```

期望输出：
```
keydown key=Meta code=MetaLeft keyCode=91 ...
```

### 引擎日志（看真机按键）

```bash
adb logcat -s PadKeyMap:I | grep -E "键事件|注入回读"
```

```
键事件 evdev=240 value=1 scancode=0xc0390 android=-1
↩ 注入回读: Win/⌘ 左 (Meta)  (Android keycode=117)     ← 无障碍层确认收到
```

---

## 八、UU远程 专项说明

**UU远程 的 Win 键能生效，靠的是它自带的「UU远程键盘外设」无障碍服务。**

链路：
```
语言切换键 → 引擎捕获 → 映射成 Meta → uinput 注入
                                          ↓
                          无障碍层（系统吞键之前）→ UU远程「键盘外设」→ Mac 收到 ⌘
```

**必须保证**：`com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService` 在启用列表里。

```bash
adb shell settings get secure enabled_accessibility_services
```

如果缺失：
```bash
adb shell settings put secure enabled_accessibility_services "com.lenovo.penservice/.service.ViewEventService:com.lenovo.styluspen/.services.EventService:com.dsh.padkeymap/com.dsh.padkeymap.RemapService:com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService"
adb shell settings put secure accessibility_enabled 1
```

或直接 `bash setup.sh fix`。

---

## 八点五、Meta 通道切换（排查用）

语言切换键 → Meta 有两条通道，可强制指定，用来 A/B 定位问题：

```bash
adb shell 'am broadcast -a com.dsh.padkeymap.SET_CHANNEL --ei ch 0 -f 0x01000000'   # 自动（IME 可用就 IME，否则 uinput）
adb shell 'am broadcast -a com.dsh.padkeymap.SET_CHANNEL --ei ch 1 -f 0x01000000'   # 只用 IME 桥接
adb shell 'am broadcast -a com.dsh.padkeymap.SET_CHANNEL --ei ch 2 -f 0x01000000'   # 只用 uinput 注入
adb shell 'am broadcast -a com.dsh.padkeymap.SET_CHANNEL --ei ch 3 -f 0x01000000'   # 两条都发（默认）
```

| 通道 | 原理 | 谁收得到 |
|---|---|---|
| IME 桥接 | `InputConnection.sendKeyEvent()`，绕过 InputDispatcher | 有输入框的 App；远控 App 的窗口 |
| uinput 注入 | 直接写虚拟键盘，经过系统输入管道 | **无障碍层**（系统吞键之前）→ 用无障碍抓键的 App |

**验证当前通道：**
```bash
adb logcat -c; adb shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "Z 240 c0390" -f 0x01000000'
sleep 3; adb logcat -d -s PadKeyMap | grep -E "IME 桥接发送|uinput 注入|注入回读"
```

期望输出：
```
IME 桥接发送 evdev=240 down=true ok=true
uinput 注入 evdev=240 down=true
↩ 注入回读: Win/⌘ 左 (Meta)  (Android keycode=117)     ← 无障碍层确认收到
```

---

## 八点六、UU远程 按键转发的完整条件链（反编译得出）

UU远程 转发按键必须**同时**满足 4 个条件，缺一个就静默丢弃：

| # | 位置 | 条件 | 说明 |
|---|---|---|---|
| 1 | `UURemoteAccessibilityService.onKeyEvent` | `g.f8384b == true` | 由 `ActivityLifecycleCallbacks` 维护：UU远程 有 Activity 在前台才为 true |
| 2 | `M5.e.d(KeyEvent)` | `(flags & 64) == 0` | 不能是 `FLAG_VIRTUAL_HARD_KEY` |
| | | `isFromSource(257)` | 必须是 `SOURCE_KEYBOARD` |
| | | `getDevice() != null` | 必须有真实 InputDevice |
| | | `getKeyboardType() == 2` 或 `f.D(dev)` | 必须是字母键盘（或声明了 A/右Shift/空格/回车） |
| 3 | `GVDeviceInputView.keyEventFromAccessibility` | `isShown() && hasFocus() && hasWindowFocus()` | 远控画面那个 View 必须有焦点（点一下画面） |
| 4 | `M5.e.a()` | `k0().getValue() == false` | **不能是「观看模式」** —— 观看模式下直接 `f7.remove(keyCode)` 丢弃 |

**验证第 2 条（App 会打印）：**
```bash
adb logcat -c; adb shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "Z 240 c0390" -f 0x01000000'
sleep 3; adb logcat -d -s PadKeyMap | grep "UU远程准入"
```
期望：
```
↩ 注入回读: Win/⌘ 左 (Meta)  keycode=117  flags=0x8  src=0x101
   dev=PadKeyMap Virtual Keyboard type=2 ext=true src=0x101
   → UU远程准入: 通过 ✓
```

**如果第 2 条通过但电脑上没反应，依次检查：**
1. UU远程 远控画面**点一下**（给 `GVDeviceInputView` 焦点）
2. UU远程 是否处于**「观看模式」** → 切到**「控制模式」**

---

## 八点七、实测记录：UU远程 → 电脑 → 网页键盘检测

**测试环境**：平板 → UU远程 → 远控 Windows（DESKTOP-LPLESK1）→ Chrome 打开 keyboardtest.cn

**全程 adb 操作，结论：语言切换键被网页键盘检测识别为 Win 键 ✓**

| # | 测试项 | 结果 |
|---|---|---|
| 1 | 语言切换键 → Windows **开始菜单弹出** | ✓ 截图确认 |
| 2 | **Win+R** → 运行对话框弹出 | ✓ 截图确认 |
| 3 | 输入 `www.keyboardtest.cn` | ✓ 一字不差 |
| 4 | 网页计数器 **0/104 → 1/104**（重载后只按语言键） | ✓ |
| 5 | 重复按语言键 → 计数**仍是** 1/104（同一键） | ✓ |
| 6 | 对照：A → 2/104，S → 3/104 | ✓ 不同键各自计数 |

**关键操作要点（远控端）**：
- 用 **`屏幕触控`** 模式（不是 `鼠标指针`），否则 `adb input tap` 的点击传不到远控电脑
- UU远程 面板位置：右上角 ☰ 按钮（平板坐标约 2530,70）
- 被控端版本过低的机器会降级输入，建议先更新被控端

**辅助脚本**（把按键序列发到远控端）：
```bash
key() {  # 发送一个 evdev 键（按下+抬起）
  adb shell "am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd \"T $1\" -f 0x01000000"
  sleep 0.2
}
# 例：输入 www.keyboardtest.cn
for ev in 17 17 17 52 37 18 21 48 24 30 19 32 20 18 31 20 52 46 49; do key $ev; done
```

---

## 八点八、已知现象：开始菜单弹了，但浏览器检测不到 Win

**症状**：远控电脑上，按语言切换键 → Windows 开始菜单弹出，但网页键盘检测收不到 Win。
而**实体 Win 键两条都能触发**。Mac 被控端没这个问题。

**已经查清的**

| 事实 | 证据 |
|---|---|
| Win 键确实到了电脑 | 开始菜单弹出 |
| 我们的注入事件通过 UU远程 全部准入判据 | `flags=0x8 src=0x101 dev=type2` |
| UU远程 只把 **keycode** 转发给被控端 | 反编译：`Ba.a.d(keyCode, down)`，`getScanCode()` 只用在手柄分支 |
| uinput 侧现在与真机一致 | `EV_MSC MSC_SCAN 000700e3` + `EV_KEY KEY_LEFTMETA` |

**推测（未验证）**：Windows 的开始菜单由 shell 的 **VK 码**驱动，而浏览器的
`event.code` 依赖 **SCAN CODE**。UU远程 的 Windows 被控端注入 Win 键时可能没带
正确的扫描码，于是 shell 认得出、浏览器认不出。这属于**被控端行为**，本 App 改不了。

**可以试的**

```bash
# 切成「右 Win」—— 左/右 Win 在 Windows 侧处理路径不同
adb shell 'am broadcast -a com.dsh.padkeymap.SET_WINKEY --ei right 1 -f 0x01000000'
# 切回「左 Win」
adb shell 'am broadcast -a com.dsh.padkeymap.SET_WINKEY --ei right 0 -f 0x01000000'
```

另外可尝试：**更新 Windows 被控端**（旧版被控端已知会降级输入处理）。

---

## 九、常见故障排查

| 症状 | 原因 | 处理 |
|---|---|---|
| 语言切换键完全没反应 | 引擎没跑 / 键盘没独占 | `bash setup.sh check` |
| 语言切换键变成**右 Alt** | 输入法被切回 LatinIME，且不在内置浏览器里 | `bash setup.sh fix` |
| **外部浏览器**收不到按键 | 虚拟键盘带了 DPAD | 重装 APK |
| 内置浏览器方向键失效 | 没走 WebView 直投 | 重装 APK |
| **UU远程**收不到 Win | 「键盘外设」无障碍服务没启用 | `bash setup.sh fix` ★ |
| 重启平板后全失效 | Shizuku 没自启 | `bash setup.sh fix` |
| 按键日志刷屏（同一毫秒多次） | 兜底死循环 | 重装 APK（含 `I` 命令） |
| 旋转后布局没换 | 系统没重建 Activity | 已在 `onConfigurationChanged` 自己重挂界面，不会出现 |
| 改完代码行为没变 | `build.sh` 的 javac 失败被吞掉，打的是旧 classes | 已修：javac 退出码现在是构建的硬门槛 |

### 构建的一个坑（已修）

`build.sh` 原来的写法是：

```bash
javac ... 2>&1 | grep -v "^Note:" || true
if [ ! -d "$OUT/classes/com" ]; then echo "javac 失败"; exit 1; fi
```

`|| true` 把 javac 的退出码吃掉了，而 `classes/com` 目录在**部分编译**时也会被建出来 ——
于是编译失败被当成成功，继续拿残缺的 classes 打出 APK。
表现就是「改了半天代码，装上去毫无变化」，很难往构建上想。

现在直接接住 javac 的退出码：

```bash
set +e; javac ... ; JC=${PIPESTATUS[0]}; set -e
if [ "$JC" -ne 0 ]; then echo "✗ javac 失败（退出码 $JC），已中止构建"; exit 1; fi
```

---

## 十、文件清单

| 文件 | 作用 |
|---|---|
| `setup.sh` | **一键部署 / 自检 / 修复** |
| `PadKeyMap.apk` | 成品 APK（可直接安装） |
| `build.sh` | 编译脚本（aapt2 + javac + d8 + zipalign + apksigner，无需 Gradle） |
| `app/jni/padkeymapd.c` | evdev 引擎（C，静态链接 aarch64） |
| `app/assets/padkeymapd` | 编译好的引擎二进制 |
| `app/src/…/WebViewActivity.java` | **内置浏览器**：WebView 直投 + JS 探针调试桥 |
| `app/src/…/UinputInjector.java` | 引擎客户端 + 通道分流 + 自动配置 |
| `app/src/…/Presets.java` | 内置方案（语言切换键 → Win） |
| `app/src/…/EvdevMap.java` | Android ↔ evdev 双向转换 |
| `app/src/…/PadKeyMapIme.java` | 桥接输入法 |
| `app/src/…/RemapService.java` | 无障碍服务（监视 + 注入回读） |
| `app/src/…/MainActivity.java` | 主界面（只负责填数据 + 接交互，界面结构全在 XML） |
| `app/src/…/ui/Ui.java` | 界面小零件工厂（键帽 / 分隔 / 动画） |
| `app/src/…/ui/KeyPicker.java` | 可搜索的按键选择器（替代 Spinner） |
| `app/res/values/styles.xml` | 样式系统（AppTheme / T.* / Card / Btn.*） |
| `app/res/values{,-night}/colors.xml` | 设计令牌，深浅两套 |
| `app/res/layout/` | 卡片 include + **横屏双列** `activity_main.xml` |
| `app/res/layout-port/` | **竖屏单列** `activity_main.xml` |
| `tools/check_layouts.py` | **布局/样式静态校验**（构建时自动跑，见第十三章） |

---

## 十一、界面设计

### 布局：横屏双列，竖屏单列

这块平板是 1280×800dp 的横屏。单列布局会把内容拉成一条又长又窄的带子，
右边半屏全浪费 —— 所以横屏拆成两列，各带独立滚动：

| 列 | 内容 | 为什么 |
|---|---|---|
| 左（42%） | 运行状态 · 适配方案 | **配置**：低频、看完就走 |
| 右（58%） | 实时按键 · 映射规则 · 添加映射 · 高级 | **运行**：高频、要盯着看 |

竖屏（`layout-port/`）摊平成单列，顺序不变。

六张卡片全部走 `<include>`（`inc_*.xml`），横竖屏共用一套，改一处两边都变。

### 视觉语言：键帽

映射关系一律用**键帽**表达，用户能直接和键盘上的实体键对上：

```
[Ctrl 左]  →  [Win/⌘ 左 (Meta)]
 灰键帽          主色键帽
```

方案卡片底部还有一排小对照表：`[Ctrl]→[Ctrl]  [Win]→[⌘]  [Alt]→[⌥]`，
光看名字不知道选哪个方案，把「物理键 → 产出键」摆出来，选择成本降到零。

### 交互上的几个决定

| 设计 | 理由 |
|---|---|
| **状态行整行可点** | 右侧写「当前状态」，点一下直接去修（开设置 / 授权 / 重启 / 重新独占），不用去别处找按钮 |
| **全绿时藏掉「一键修复」** | 没东西可修就别摆个按钮占地方 |
| **覆盖自定义规则前先问一句** | 套用预设会丢规则，不可逆 |
| **删除规则可撤销** | 顶部出撤销条，6 秒内能救回来 |
| **捕捉是个有状态的过程** | 按钮变警示色「监听中…」，卡片里实时冒出抓到的键帽，而不是弹个 Toast 就没了 |
| **同一源键再添加 = 覆盖** | 列表里不会出现两条同样的源键 |
| **按键选择器可搜索** | 90 多个键名塞进 Spinner 是灾难；输 `ctrl` / `win` / `语言` / `117` 都能命中 |
| **日志增量渲染** | 靠 `KeyLog.Entry.seq` 只追加新行，不整块重建；往上翻看历史时不会被拽回底部 |
| **自绘胶囊开关** | 平台 `Switch` 的 track 带固有透明度，tint 上去发白，和品牌蓝对不上 |

### 深浅色

`AppTheme` 继承 `Theme.DeviceDefault.DayNight`，配色全在
`values/colors.xml` 与 `values-night/colors.xml` 两套令牌里，键名一一对应。

---

## 十二、布局/样式静态校验

```bash
python3 tools/check_layouts.py        # 构建时自动跑，有问题直接中止
```

拦三类坑，都是 **aapt2 编译期完全不管、只有运行时才炸或静默失效**的：

| 坑 | 后果 | 例子 |
|---|---|---|
| View 缺 `layout_width`/`layout_height` | inflate 时抛 `InflateException`，报的行号还常指向父元素 | `<TextView style="@style/T.Display">` 而 `T` 没提供布局参数 |
| 点号样式意外继承**交互属性** | 纯展示的子控件把点击吞掉，表现为「点了没反应」且**零报错** | `Field.Value` 隐式继承 `Field` 的 `clickable="true"` |
| 同一 id 在不同布局里**控件类型不同** | 旋转/换布局时按 id 恢复视图状态，抛 `ClassCastException` 直接崩 | `contentRoot` 横屏是 `LinearLayout`、竖屏是 `ScrollView` |

三类坑在开发过程中**都真实踩到过**，所以做成了构建前置检查。

---

## 十三、测试用广播

全部需要 `-f 0x01000000`（绕过后台执行限制）。

```bash
# 切换方案（0=macOS 1=Windows）
adb shell 'am broadcast -a com.dsh.padkeymap.SET_MODE --ei mode 0 -f 0x01000000'

# 模拟真机按键（走完整链路）
adb shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "P 29" -f 0x01000000'   # 按下 Ctrl
adb shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "L 29" -f 0x01000000'   # 抬起
adb shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "Z 240 c0390" -f 0x01000000'  # 语言切换键

# 打开内置浏览器
adb shell 'am start -a android.intent.action.VIEW -d "pkweb://open?url=https%3A%2F%2Fwww.keyboardtest.cn%2F"'

# JS 探针
adb shell 'am broadcast -a com.dsh.padkeymap.WV_PROBE -f 0x01000000'
adb shell 'am broadcast -a com.dsh.padkeymap.WV_READ  -f 0x01000000'
adb shell 'am broadcast -a com.dsh.padkeymap.WV_EVAL --es js "document.title" -f 0x01000000'
```

---

## 十四、设备与环境

| 项 | 值 |
|---|---|
| 平板 | Lenovo TB-J716F（小新 Pad Pro 2021），Android 13，SN `HA1HZNC3` |
| 键盘 | Lenovo Keyboard Pack for Tab P11 Pro，VID `0x17ef` PID `0x610b` |
| 提权 | Shizuku 13.6.0（shell uid 2000），**非 root** |
| 屏幕 | 1600×2560 @320dpi |
