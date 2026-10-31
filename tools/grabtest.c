#include <linux/input.h>
#include <fcntl.h>
#include <stdio.h>
#include <unistd.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/select.h>
#include <string.h>
#include <errno.h>

int main(int argc, char** argv) {
    const char* dev = argv[1];
    int fd = open(dev, O_RDONLY);
    if (fd < 0) { printf("open %s 失败: %s\n", dev, strerror(errno)); return 1; }
    int r = ioctl(fd, EVIOCGRAB, 1);
    printf("EVIOCGRAB(%s) = %d  %s\n", dev, r, r < 0 ? strerror(errno) : "成功独占 ✓");
    if (r < 0) { close(fd); return 2; }
    printf("独占中，读 8 秒事件（按键盘试试）...\n");
    struct input_event ev;
    int n = 0;
    for (int i = 0; i < 80; i++) {
        fd_set f; FD_ZERO(&f); FD_SET(fd, &f);
        struct timeval tv = {0, 100000};
        if (select(fd + 1, &f, NULL, NULL, &tv) > 0) {
            if (read(fd, &ev, sizeof(ev)) == sizeof(ev)) {
                if (ev.type == EV_KEY) { printf("  EV_KEY code=%d value=%d\n", ev.code, ev.value); n++; }
            }
        }
    }
    ioctl(fd, EVIOCGRAB, 0);
    printf("已释放，共读到 %d 个按键事件\n", n);
    close(fd);
    return 0;
}
