/*
 * PadKeyMap 引擎 v2 —— 在 evdev 层独占物理键盘，彻底拦掉系统看不到的键
 * （例如语言切换键 204 会触发 ZUI 语音助手，必须抢在系统 InputReader 之前）
 *
 * stdin 命令：
 *   G <event节点>            独占抓取（EVIOCGRAB）
 *   A                        自动识别物理键盘并独占
 *   M <映射表>               设置映射，格式  f1,f2>t1,t2>c;f1>t1>c  （全部是 evdev 码）
 *   C                        清空映射
 *   U                        释放独占
 *   T <evdev>                测试注入一个键（按下+抬起）
 *   X <evdev,...>            设置"只上报不转发"的键（交给 IME/WebView 发送）
 *   XA                       吞掉所有键（WebView 激活时用，全键直投）
 *   S <hex,...>              按 MSC_SCAN 吞键（HID usage 匹配，如 c0390）
 *   Z <evdev> <hexscan>      测试：带扫描码按一下（走完整链路）
 *   I <evdev> <0|1>          直写 uinput（绕过映射，供 App 兜底注入用，防止死循环）
 *   P <evdev>                测试按下
 *   L <evdev>                测试抬起
 *   R <delayMs> <periodMs>   设置长按连发参数（默认 400 45；0 0 关闭）
 *   Q                        退出
 * stdout 事件：
 *   R                        就绪
 *   K <evdev> <value> <0|1>  按键（0=直通 1=已映射/已拦截）
 *   E <msg>                  错误
 */
#define _GNU_SOURCE
#include <linux/uinput.h>
#include <linux/input.h>
#include <fcntl.h>
#include <unistd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/select.h>
#include <time.h>

#define MAXK 8
#define MAXMAP 128

typedef struct { int from[MAXK]; int fromn; int to[MAXK]; int ton; int consume; } Map;

static int ufd = -1;
static int kfd = -1;
/* 多键盘支持：最多同时独占 MAXKB 个物理键盘 */
#define MAXKB 8
static int kfds[MAXKB];
static int kfdn = 0;
static volatile int running = 1;

static Map maps[MAXMAP];
static int mapn = 0;

static int held[MAXK];  static int heldn = 0;        /* 当前按下的物理键 */
static int supp[MAXK];  static int suppn = 0;        /* 已被吞掉的物理键 */
static int lastScan = 0;                             /* 最近一次 MSC_SCAN（HID usage） */
static int actTo[MAXK]; static int actTon = 0;       /* 当前注入的目标键 */
static int swl[64]; static int swln = 0;             /* IME 桥接/按 evdev 吞键（X 命令） */
static int keepSwl[32]; static int keepSwln = 0;     /* 常驻吞键（K 命令，与 X 独立） */
static int swallowAll = 0;                           /* 1 = 吞掉所有键 */
static int sws[32]; static int swsn = 0;             /* 按 MSC_SCAN 吞的键 */
static int actFrom[MAXK]; static int actFromn = 0;
static int actActive = 0;
static int readerStarted = 0;                        /* 防止重复创建并发 reader 线程 */

/* 长按自动连发状态机：
   Android 13 KeyboardInputMapper 会直接丢弃内核 EV_KEY value==2，且开启
   FLAG_REQUEST_FILTER_KEY_EVENTS 的无障碍过滤层（如 UU远程 / RemapService）会截断
   InputDispatcher 的软件连发。因此在 padkeymapd 侧用「瞬抬再瞬按」精准驱动连发。 */
static pthread_mutex_t stateLock = PTHREAD_MUTEX_INITIALIZER;
static int repSrc = 0;         /* 触发连发的物理源键（用于松手精准取消） */
static int repOut = 0;         /* 实际向 uinput 连发的目标键（排除修饰键） */
static long long repNextMs = 0;
static int repDelayMs = 400;   /* 首次触发延迟（ms），<=0 关闭 */
static int repPeriodMs = 45;   /* 连发间隔（ms，约 22 次/秒） */

static long long nowMs(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int isRepeatable(int code) {
    if (code <= 0) return 0;
    switch (code) {
        case KEY_LEFTCTRL:   case KEY_RIGHTCTRL:
        case KEY_LEFTSHIFT:  case KEY_RIGHTSHIFT:
        case KEY_LEFTALT:    case KEY_RIGHTALT:
        case KEY_LEFTMETA:   case KEY_RIGHTMETA:
        case KEY_CAPSLOCK:   case KEY_NUMLOCK:    case KEY_SCROLLLOCK:
        case KEY_POWER:      case KEY_SLEEP:
        case KEY_SYSRQ:      case KEY_PAUSE:
            return 0;
        default:
            return 1;
    }
}

static void startRepeat(int src, int dst) {
    if (repDelayMs <= 0 || repPeriodMs <= 0 || !isRepeatable(dst)) return;
    repSrc = src;
    repOut = dst;
    repNextMs = nowMs() + repDelayMs;
}

static void stopRepeat(void) {
    repSrc = 0;
    repOut = 0;
    repNextMs = 0;
}

#include <stdarg.h>
static void out(const char* fmt, ...) {
    va_list ap; va_start(ap, fmt);
    vfprintf(stdout, fmt, ap); va_end(ap);
    fputc('\n', stdout); fflush(stdout);
}

static void emit(int type, int code, int value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type; ev.code = code; ev.value = value;
    if (ufd >= 0) { ssize_t w = write(ufd, &ev, sizeof(ev)); (void)w; }
}
/*
 * evdev 码 → HID usage 的对照表。
 *
 * 为什么要它：真实键盘的每个按键事件前面都有一个 EV_MSC/MSC_SCAN，值是
 * (HID_USAGE_PAGE_KEYBOARD << 16) | usage —— 例如左 Meta 是 0x000700e3。
 * Android 把它原样存进 KeyEvent.getScanCode()。
 *
 * 我们的 uinput 虚拟键盘如果不发 MSC_SCAN，注入出来的键 scanCode 就是裸 evdev 码
 * （如 125），跟真机不一致 —— 上层的按键转发/浏览器识别可能因此认不出来。
 */
typedef struct { unsigned short ev; unsigned short usage; } HidMap;
static const HidMap HID_MAP[] = {
    {1,0x29},{2,0x1e},{3,0x1f},{4,0x20},{5,0x21},{6,0x22},{7,0x23},{8,0x24},
    {9,0x25},{10,0x26},{11,0x27},{12,0x2d},{13,0x2e},{14,0x2a},{15,0x2b},
    {16,0x14},{17,0x1a},{18,0x08},{19,0x15},{20,0x17},{21,0x1c},{22,0x18},
    {23,0x0c},{24,0x12},{25,0x13},{26,0x2f},{27,0x30},{28,0x28},{29,0xe0},
    {30,0x04},{31,0x16},{32,0x07},{33,0x09},{34,0x0a},{35,0x0b},{36,0x0d},
    {37,0x0e},{38,0x0f},{39,0x33},{40,0x34},{41,0x35},{42,0xe1},{43,0x31},
    {44,0x1d},{45,0x1b},{46,0x06},{47,0x19},{48,0x05},{49,0x11},{50,0x10},
    {51,0x36},{52,0x37},{53,0x38},{54,0xe5},{55,0x55},{56,0xe2},{57,0x2c},
    {58,0x39},{59,0x3a},{60,0x3b},{61,0x3c},{62,0x3d},{63,0x3e},{64,0x3f},
    {65,0x40},{66,0x41},{67,0x42},{68,0x43},{87,0x44},{88,0x45},
    {96,0x62},{97,0xe4},{98,0x63},{99,0x46},{100,0xe6},{102,0x4a},{103,0x52},
    {104,0x4b},{105,0x50},{106,0x4f},{107,0x4d},{108,0x51},{109,0x4e},
    {110,0x49},{111,0x4c},{113,0x48},{114,0x49},{115,0x80},{116,0x66},
    {119,0x65},{121,0x2c},{125,0xe3},{126,0xe7},{127,0x65},
};

static unsigned int hidUsageOf(int ev) {
    for (unsigned i = 0; i < sizeof(HID_MAP) / sizeof(HID_MAP[0]); i++)
        if (HID_MAP[i].ev == ev) return (0x07u << 16) | HID_MAP[i].usage;
    return 0;
}

/* 发键前先补 MSC_SCAN，让注入出来的键跟真机一样带 HID usage */
static void emitKey(int code, int value) {
    unsigned int usage = hidUsageOf(code);
    if (usage) emit(EV_MSC, MSC_SCAN, (int) usage);
    emit(EV_KEY, code, value);
    emit(EV_SYN, SYN_REPORT, 0);
}

static int has(int* arr, int n, int v) { for (int i = 0; i < n; i++) if (arr[i] == v) return 1; return 0; }
static void add(int* arr, int* n, int v) { if (!has(arr, *n, v) && *n < MAXK) arr[(*n)++] = v; }
static void del(int* arr, int* n, int v) { for (int i = 0; i < *n; i++) if (arr[i] == v) { arr[i] = arr[--(*n)]; return; } }

/* held 与 m->from 完全一致 */
static int matchExact(Map* m) {
    if (heldn != m->fromn) return 0;
    for (int i = 0; i < m->fromn; i++) if (!has(held, heldn, m->from[i])) return 0;
    return 1;
}
/* held 是某个映射的真前缀 */
static int isPrefix(void) {
    for (int i = 0; i < mapn; i++) {
        Map* m = &maps[i];
        if (heldn >= m->fromn) continue;
        int ok = 1;
        for (int j = 0; j < heldn; j++) if (!has(m->from, m->fromn, held[j])) { ok = 0; break; }
        if (ok) return 1;
    }
    return 0;
}

static void releaseActive(void) {
    if (!actActive) return;
    if (repSrc && has(actFrom, actFromn, repSrc)) stopRepeat();
    for (int i = 0; i < actTon; i++) emitKey(actTo[i], 0);
    actActive = 0; actTon = 0; actFromn = 0;
}

static void handleKey(int code, int value) {
    int scan = lastScan;
    lastScan = 0;   /* 扫描码只对紧随其后的那个按键有效，用完即清 */

    /* IME 桥接 / WebView 直投：只上报，不转发（支持按 evdev、常驻 K 或 MSC_SCAN 匹配） */
    if (swallowAll || has(swl, swln, code) || has(keepSwl, keepSwln, code) || (scan && has(sws, swsn, scan))) {
        if (value == 0 && code == repSrc) stopRepeat();
        out("K %d %d 2 %d", code, value, scan);
        return;
    }

    if (value == 1) {                     /* 按下 */
        add(held, &heldn, code);
        Map* m = NULL;
        for (int i = 0; i < mapn; i++) if (matchExact(&maps[i])) { m = &maps[i]; break; }
        if (m && !actActive) {
            actActive = 1; actTon = 0; actFromn = 0;
            for (int i = 0; i < m->ton; i++) { actTo[actTon++] = m->to[i]; emitKey(m->to[i], 1); }
            for (int i = 0; i < m->fromn; i++) actFrom[actFromn++] = m->from[i];
            for (int i = 0; i < m->fromn; i++) add(supp, &suppn, m->from[i]);
            if (m->ton == 1) startRepeat(code, m->to[0]);
            out("K %d 1 1 %d", code, scan);
            return;
        }
        if (isPrefix()) { add(supp, &suppn, code); out("K %d 1 1 %d", code, scan); return; }
        if (actActive && has(actFrom, actFromn, code)) { out("K %d 1 1 %d", code, scan); return; }
        out("K %d 1 0 %d", code, scan);
        emitKey(code, value);
        startRepeat(code, code);
        return;
    }

    if (value == 0) {                     /* 抬起 */
        del(held, &heldn, code);
        if (code == repSrc) stopRepeat();
        if (actActive && has(actFrom, actFromn, code)) {
            int still = 0;
            for (int i = 0; i < actFromn; i++) if (has(held, heldn, actFrom[i])) still = 1;
            if (!still) { releaseActive(); suppn = 0; }   /* 组合结束，清空抑制表 */
            del(supp, &suppn, code);
            out("K %d 0 1 %d", code, scan);
            return;
        }
        if (has(supp, suppn, code)) { del(supp, &suppn, code); out("K %d 0 1 %d", code, scan); return; }
        out("K %d 0 0 %d", code, scan);
        emitKey(code, value);
        return;
    }
    /* value == 2：由 padkeymapd 自己的定时连发状态机统一驱动，忽略物理驱动残留的 value==2 */
}

static void* reader(void* arg) {
    (void) arg;
    struct input_event ev;
    while (running) {
        int maxfd = -1;
        fd_set f; FD_ZERO(&f);
        for (int i = 0; i < kfdn; i++) { FD_SET(kfds[i], &f); if (kfds[i] > maxfd) maxfd = kfds[i]; }
        if (maxfd < 0) { usleep(100000); continue; }

        long long waitMs = 200;
        pthread_mutex_lock(&stateLock);
        if (repOut > 0 && repNextMs > 0) {
            long long remain = repNextMs - nowMs();
            waitMs = remain > 0 ? remain : 0;
            if (waitMs > 50) waitMs = 50;
        }
        pthread_mutex_unlock(&stateLock);

        struct timeval tv;
        tv.tv_sec = waitMs / 1000;
        tv.tv_usec = (waitMs % 1000) * 1000;
        int r = select(maxfd + 1, &f, NULL, NULL, &tv);
        if (r > 0) {
            for (int i = 0; i < kfdn; i++) {
                if (!FD_ISSET(kfds[i], &f)) continue;
                ssize_t n = read(kfds[i], &ev, sizeof(ev));
                if (n != (ssize_t)sizeof(ev)) continue;
                pthread_mutex_lock(&stateLock);
                if (ev.type == EV_MSC && ev.code == MSC_SCAN) { lastScan = ev.value; }
                else if (ev.type == EV_KEY) handleKey(ev.code, ev.value);
                else if (ev.type == EV_SYN) { /* 直通事件在 emitKey 内处理 */ }
                else { emit(ev.type, ev.code, ev.value); }
                pthread_mutex_unlock(&stateLock);
            }
        }

        int fireCode = 0;
        pthread_mutex_lock(&stateLock);
        if (repOut > 0 && repNextMs > 0 && nowMs() >= repNextMs) {
            fireCode = repOut;
            repNextMs = nowMs() + repPeriodMs;
        }
        pthread_mutex_unlock(&stateLock);

        if (fireCode > 0) {
            /* 瞬抬 + 1ms + 瞬按：保证两帧时间戳递增，穿透内核去重、Android 13 忽略
               value==2 以及无障碍过滤层截断连发的问题；且 45ms < Android 400ms 超时，
               不会与系统原生连发叠加成双倍速。 */
            emitKey(fireCode, 0);
            usleep(1000);
            pthread_mutex_lock(&stateLock);
            if (repOut == fireCode) emitKey(fireCode, 1);
            pthread_mutex_unlock(&stateLock);
        }
    }
    return NULL;
}

static void parseMaps(char* s) {
    mapn = 0;
    char* save1 = NULL;
    for (char* tok = strtok_r(s, ";", &save1); tok && mapn < MAXMAP; tok = strtok_r(NULL, ";", &save1)) {
        char* p1 = strchr(tok, '>'); if (!p1) continue; *p1 = 0;
        char* p2 = strchr(p1 + 1, '>'); if (!p2) continue; *p2 = 0;
        Map* m = &maps[mapn];
        m->fromn = 0; m->ton = 0; m->consume = atoi(p2 + 1);
        char* s2 = NULL;
        for (char* t = strtok_r(tok, ",", &s2); t && m->fromn < MAXK; t = strtok_r(NULL, ",", &s2)) m->from[m->fromn++] = atoi(t);
        s2 = NULL;
        for (char* t = strtok_r(p1 + 1, ",", &s2); t && m->ton < MAXK; t = strtok_r(NULL, ",", &s2)) m->to[m->ton++] = atoi(t);
        if (m->fromn && m->ton) mapn++;
    }
    out("E 映射表已更新：%d 条", mapn);
}

static int setupUinput(void) {
    ufd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (ufd < 0) { out("E open /dev/uinput 失败: %s", strerror(errno)); return 0; }
    ioctl(ufd, UI_SET_EVBIT, EV_KEY);
    ioctl(ufd, UI_SET_EVBIT, EV_SYN);
    ioctl(ufd, UI_SET_EVBIT, EV_MSC);
    ioctl(ufd, UI_SET_MSCBIT, MSC_SCAN);
    /* Android EventHub 判定 InputDeviceClass::DPAD (Sources 0x301) 需要同时具备
       DPAD_UP + DPAD_DOWN + DPAD_LEFT + DPAD_RIGHT + DPAD_CENTER 五个键。
       AOSP Generic.kl 里唯一映射到 DPAD_CENTER 的是 KEY_SELECT (0x161=353)。
       因此只需跳过 352(KEY_OK)/353(KEY_SELECT)/232(KEY_REPLY)/BTN_DPAD_*，即可在
       保持纯键盘 Sources 0x101（无 DPAD）的前提下原生支持四个方向键直通与长按连发！ */
    for (int k = 1; k <= 0xFF; k++) {
        if (k == 232) continue;   /* KEY_REPLY：个别老厂商 .kl 会映射为 DPAD_CENTER */
        ioctl(ufd, UI_SET_KEYBIT, k);
    }
    for (int k = 0x160; k <= 0x2FF; k++) {
        if (k == 0x160 || k == 0x161) continue;              /* KEY_OK / KEY_SELECT(DPAD_CENTER) */
        if (k >= 0x220 && k <= 0x223) continue;              /* BTN_DPAD_UP/DOWN/LEFT/RIGHT */
        ioctl(ufd, UI_SET_KEYBIT, k);
    }
    struct uinput_setup us;
    memset(&us, 0, sizeof(us));
    us.id.bustype = BUS_USB;
    us.id.vendor = 0x1234; us.id.product = 0x5678; us.id.version = 2;
    snprintf(us.name, UINPUT_MAX_NAME_SIZE, "PadKeyMap Virtual Keyboard");
    if (ioctl(ufd, UI_DEV_SETUP, &us) < 0) { out("E UI_DEV_SETUP 失败: %s", strerror(errno)); return 0; }
    if (ioctl(ufd, UI_DEV_CREATE) < 0) { out("E UI_DEV_CREATE 失败: %s", strerror(errno)); return 0; }
    return 1;
}

static int hasKeyBit(int fd, int code) {
    unsigned long bits[(KEY_MAX / 8) + 2];
    memset(bits, 0, sizeof(bits));
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(bits)), bits) < 0) return 0;
    /* 位图是字节数组，必须按字节索引（之前按 unsigned long 索引是错的） */
    const unsigned char* b = (const unsigned char*)bits;
    return (b[code / 8] >> (code % 8)) & 1;
}

/* 统计设备声明的 KEY 能力数量 */
static int countKeyBits(int fd) {
    unsigned long bits[(KEY_MAX / 8) + 2];
    memset(bits, 0, sizeof(bits));
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(bits)), bits) < 0) return 0;
    const unsigned char* b = (const unsigned char*)bits;
    int n = 0;
    for (int k = 0; k < KEY_MAX; k++) if ((b[k / 8] >> (k % 8)) & 1) n++;
    return n;
}

/* 扫描 /dev/input/event*，把「带完整字母键、且不是我们自己虚拟键盘」的全部找出来 */
static int findAllKeyboards(char paths[][64], int max) {
    int n = 0;
    for (int i = 0; i < 40 && n < max; i++) {
        char path[64];
        snprintf(path, sizeof(path), "/dev/input/event%d", i);
        int fd = open(path, O_RDONLY);
        if (fd < 0) continue;
        char name[128];
        memset(name, 0, sizeof(name));
        ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);
        /* 抓取条件：① 完整字母键盘  ② 或 功能键行/消费键节点（>=8 个 KEY 且非触摸板）
           磁吸键盘是多接口设备：主键盘在 eventN，功能键（语言切换/BACK/亮度…）在另一个节点 */
        int fullKb = hasKeyBit(fd, KEY_LEFTCTRL) && hasKeyBit(fd, KEY_A) && hasKeyBit(fd, KEY_SPACE);
        int keyCount = countKeyBits(fd);
        int fnRow = (keyCount >= 8) && (hasKeyBit(fd, KEY_BACK) || hasKeyBit(fd, KEY_HOMEPAGE)
                     || hasKeyBit(fd, KEY_APPSELECT) || hasKeyBit(fd, KEY_BRIGHTNESSDOWN));
        /* 排除内置/虚拟/非键盘设备，只抓外接键盘 */
        const char* skip[] = {"PadKeyMap", "qwerty", "gpio-keys", "uinput", "snd-card",
                              "haptics", "goodix", "Button Jack", "Headset Jack"};
        int bad = 0;
        for (unsigned si = 0; si < sizeof(skip) / sizeof(skip[0]); si++)
            if (strstr(name, skip[si])) { bad = 1; break; }
        int ok = (fullKb || fnRow) && !bad;
        close(fd);
        if (ok) {
            snprintf(paths[n], 64, "%s", path);
            out("E 发现键盘 #%d: %s (%s) keys=%d full=%d fn=%d", n + 1, path, name, keyCount, fullKb, fnRow);
            n++;
        }
    }
    return n;
}

static void doGrab(const char* path) {
    for (int attempt = 0; attempt < 5; attempt++) {
        int fd = open(path, O_RDONLY);
        if (fd < 0) { out("E open %s 失败: %s", path, strerror(errno)); return; }
        if (ioctl(fd, EVIOCGRAB, 1) >= 0) {
            if (kfdn < MAXKB) kfds[kfdn++] = fd;
            if (kfd < 0) kfd = fd;   /* 兼容旧字段 */
            out("E 已独占 %s", path);
            return;
        }
        int e = errno;
        close(fd);
        if (e == EBUSY && attempt < 4) {
            out("E %s 被占用，重试 %d/4 …（可能是上一个实例还没退出）", path, attempt + 1);
            usleep(400000);
            continue;
        }
        out("E EVIOCGRAB %s 失败: %s", path, strerror(e));
        return;
    }
}

static void ensureReader(void) {
    if (readerStarted) return;
    readerStarted = 1;
    pthread_t th;
    pthread_create(&th, NULL, reader, NULL);
    pthread_detach(th);
}

int main(void) {
    setvbuf(stdout, NULL, _IOLBF, 0);
    if (!setupUinput()) return 1;
    out("R");

    char line[4096];
    while (fgets(line, sizeof(line), stdin)) {
        size_t L = strlen(line);
        while (L && (line[L-1] == '\n' || line[L-1] == '\r')) line[--L] = 0;
        if (L == 0) continue;
        switch (line[0]) {
            case 'G': {
                doGrab(line + 2);
                ensureReader();
                break;
            }
            case 'D': {
                for (int i = 0; i < 20; i++) {
                    char pth[64];
                    snprintf(pth, sizeof(pth), "/dev/input/event%d", i);
                    int fd = open(pth, O_RDONLY);
                    if (fd < 0) { out("D %s open失败:%s", pth, strerror(errno)); continue; }
                    char nm[128]; memset(nm, 0, sizeof(nm));
                    int rn = ioctl(fd, EVIOCGNAME(sizeof(nm) - 1), nm);
                    unsigned long bits[(KEY_MAX / 8) + 2]; memset(bits, 0, sizeof(bits));
                    int rb = ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(bits)), bits);
                    out("D %s name='%s'(rn=%d) gbit=%d CTRL=%d A=%d SPACE=%d",
                        pth, nm, rn, rb, hasKeyBit(fd, KEY_LEFTCTRL), hasKeyBit(fd, KEY_A), hasKeyBit(fd, KEY_SPACE));
                    close(fd);
                }
                break;
            }
            case 'A': {
                char paths[MAXKB][64];
                int n = findAllKeyboards(paths, MAXKB);
                for (int i = 0; i < n; i++) doGrab(paths[i]);
                if (n > 0) {
                    out("E 共独占 %d 个键盘（实际成功 %d 个）", n, kfdn);
                    if (kfdn == 0) out("E 严重错误：一个键盘都没抓到！按键无法拦截");
                    ensureReader();
                } else {
                    out("E 未找到物理键盘设备");
                }
                break;
            }
            case 'M':
                pthread_mutex_lock(&stateLock);
                stopRepeat();
                parseMaps(line + 2);
                pthread_mutex_unlock(&stateLock);
                break;
            case 'C':
                pthread_mutex_lock(&stateLock);
                stopRepeat();
                mapn = 0;
                pthread_mutex_unlock(&stateLock);
                out("E 映射表已清空");
                break;
            case 'R': {   /* 设置长按连发参数：R <delayMs> <periodMs> */
                int d = 400, p = 45;
                if (sscanf(line + 2, "%d %d", &d, &p) == 2) {
                    pthread_mutex_lock(&stateLock);
                    repDelayMs = d;
                    repPeriodMs = p;
                    if (d <= 0 || p <= 0) stopRepeat();
                    pthread_mutex_unlock(&stateLock);
                    out("E 长按连发参数已更新：delay=%dms period=%dms", repDelayMs, repPeriodMs);
                }
                break;
            }
            case 'B': {   /* XA：吞掉所有键 */
                pthread_mutex_lock(&stateLock);
                swallowAll = atoi(line + 2);
                if (swallowAll) stopRepeat();
                pthread_mutex_unlock(&stateLock);
                out("E 全键直投模式 = %d", swallowAll);
                break;
            }
            case 'I': {
                int ic = 0, iv = 0;
                char* ip = strchr(line + 2, ' ');
                if (ip) { *ip = 0; ic = atoi(line + 2); iv = atoi(ip + 1); }
                /* 走 emitKey 而不是裸写 —— 这样会一并带上 MSC_SCAN，
                   注入出来的键跟真机一致（绕过的是映射逻辑，不是发送逻辑） */
                if (ic > 0) emitKey(ic, iv);
                break;
            }
            case 'Z': {
                int tc = 0, sc = 0;
                char* sp = strchr(line + 2, ' ');
                if (sp) { *sp = 0; tc = atoi(line + 2); sc = (int) strtol(sp + 1, NULL, 16); }
                if (tc > 0) {
                    out("E 测试扫描码 evdev=%d scan=0x%x", tc, sc);
                    lastScan = sc; handleKey(tc, 1);
                    lastScan = sc; handleKey(tc, 0);
                }
                break;
            }
            case 'K': {   /* 常驻吞键：独立于 X，避免被后续 X 命令覆盖 */
                keepSwln = 0;
                char* s4 = NULL;
                for (char* t = strtok_r(line + 2, ",", &s4); t && keepSwln < 32; t = strtok_r(NULL, ",", &s4))
                    keepSwl[keepSwln++] = atoi(t);
                out("E 常驻吞键已设置：%d 个", keepSwln);
                break;
            }
            case 'S': {   /* 按 MSC_SCAN 吞键（hex） */
                swsn = 0;
                char* s3 = NULL;
                for (char* t = strtok_r(line + 2, ",", &s3); t && swsn < 32; t = strtok_r(NULL, ",", &s3))
                    sws[swsn++] = (int) strtol(t, NULL, 16);
                out("E 扫描码吞键已设置：%d 个", swsn);
                break;
            }
            case 'X': {
                swln = 0;
                char* s2 = NULL;
                for (char* t = strtok_r(line + 2, ",", &s2); t && swln < 64; t = strtok_r(NULL, ",", &s2))
                    swl[swln++] = atoi(t);
                out("E IME 桥接键已设置：%d 个", swln);
                break;
            }
            case 'T': {
                /* 走 handleKey —— 与真机按键完全同一条链路（含吞键/映射判断）。
                   之前这里直接 emitKey，绕过了吞键逻辑，诊断结论会失真。 */
                int tc = atoi(line + 2);
                if (tc > 0) { out("E 测试注入 evdev %d（走完整链路）", tc); handleKey(tc, 1); handleKey(tc, 0); }
                break;
            }
            case 'P': {
                int tc = atoi(line + 2);
                if (tc > 0) { out("E 测试按下 evdev %d（走完整链路）", tc); handleKey(tc, 1); }
                break;
            }
            case 'L': {
                int tc = atoi(line + 2);
                if (tc > 0) { out("E 测试抬起 evdev %d（走完整链路）", tc); handleKey(tc, 0); }
                break;
            }
            case 'U':
                pthread_mutex_lock(&stateLock);
                stopRepeat();
                pthread_mutex_unlock(&stateLock);
                for (int i = 0; i < kfdn; i++) { ioctl(kfds[i], EVIOCGRAB, 0); close(kfds[i]); }
                kfdn = 0; kfd = -1;
                out("E 已释放全部独占");
                break;
            case 'Q':
                pthread_mutex_lock(&stateLock);
                stopRepeat();
                pthread_mutex_unlock(&stateLock);
                running = 0;
                goto done;
            default: break;
        }
    }
done:
    running = 0;
    releaseActive();
    for (int i = 0; i < kfdn; i++) { ioctl(kfds[i], EVIOCGRAB, 0); close(kfds[i]); }
    if (ufd >= 0) { ioctl(ufd, UI_DEV_DESTROY); close(ufd); }
    return 0;
}
