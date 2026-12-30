/*
 * qfbridge: a drop-in replacement for masinaclient on the QuadroFleet SSC30KQ camera.
 *
 * Same interface as masinaclient (QuadroFleet Masina, 2025-04-24), so the station needs no changes:
 *   - control frames from the station: UDP, from `host`, port CONTROL_PORT (2223), 26-byte CRSF RC frames
 *   - to the FC: /dev/ttyS2, 420000 baud 8N1 (CRSF)
 *   - FC telemetry: read from the UART, sent to host:CONTROL_PORT (complete CRSF frames per datagram)
 *   - "INIT\0" to host:CONTROL_PORT at start
 *   - every 0.5 s to host:CAM_INFO_PORT (2224): "Temp: N C, R: N KB/s, T: N KB/s, RSSI: 0, SNR: 0\n",
 *     then the output of `at_command` (the modem's +QENG line) as a second datagram
 *   - settings from /root/config.txt (host, CONTROL_PORT, CAM_INFO_PORT; plus HOLD_MS, see below)
 *
 * What is different (the reason it exists):
 *   - It never makes up frames. Before the station's first frame it sends nothing; when the station's frames
 *     stop it repeats the last one for HOLD_MS (default 300 ms) and then goes SILENT, so the flight controller
 *     sees a real receiver loss and runs its own failsafe.
 *     (masinaclient sent ARM on + throttle 1500 from boot and after 250 ms of loss, and AUX4 high later.)
 *     The hold matters for DISARM: INAV wants the switch off for switch_disarm_delay (250 ms) with a live
 *     signal (a frame every 100 ms), so without repeats one disarm frame before a stall would not disarm.
 *   - After EARN_GAP (1 s, by then INAV has declared the link lost) without a frame, or after the UART was
 *     closed, a frame is passed on once but not repeated until HOLD_EARN arrivals in a row, so one late frame
 *     can't buy another HOLD_MS. Shorter gaps are normal on LTE and keep the hold, for the disarm case above.
 *   - Frames that arrive together (after an LTE stall) are cut down to the newest one.
 *   - All timing uses CLOCK_MONOTONIC, so the camera's clock stepping (NTP at boot, ~600 days) can't
 *     trigger anything.
 *   - Control frames must be valid CRSF RC frames (address 0xC8, type 0x16, CRC8 ok) and come from `host`
 *     (ANY_SOURCE=1 in config.txt turns the address check off); others are dropped.
 *   - A frame is written to the FC as soon as it arrives (masinaclient polled every ~24 ms).
 *   - The control process does nothing but sockets and the UART. Temperature, link rates, at_command, the
 *     status file and the log run in a second process that it never waits for.
 *   - If the UART can't be set up as raw 420000 8N1 it stays closed (retried every second).
 *   - Only one can run: the control port is bound without SO_REUSEADDR.
 *   - No `gpio clear` (the 2.5"'s camera board has nothing on GPIO 0).
 *   - /tmp/qfbridge.status shows what it's doing (cat it over SSH).
 *
 * Build (static, ARM hard-float, musl): see build.sh.  License: same as the QuadroFleet station project.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <asm/ioctls.h>
#include <asm/termbits.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define VERSION "qfbridge 1.3"

static const char *CONFIG = "/root/config.txt";
static const char *UART_DEV = "/dev/ttyS2";
static const char *TEMP_FILE = "/sys/devices/virtual/mstar/msys/TEMP_R";
static const char *STATUS_FILE = "/tmp/qfbridge.status";

#define FRAME_LEN 26              /* station RC frame: C8 18 16 <22 bytes> CRC */
#define REPEAT_NS 20000000LL      /* while holding, repeat the last frame every 20 ms ... */
#define LATE_NS 30000000LL        /* ... once the next one is late (station sends every 20 ms) */
#define STATUS_NS 500000000LL
#define AT_LIMIT_NS 2000000000LL
#define HOLD_EARN 3               /* arrivals in a row before the last frame may be repeated ... */
#define EARN_GAP_NS 1000000000LL  /* ... counted again from zero after this long without one */
#define RETRY_LIMIT_NS 100000000LL /* a frame the UART didn't take is tried again for this long */
#define MAX_DRAIN 512             /* datagrams looked at per wake-up */
#define UART_GAP_NS 5000000LL     /* quiet time after a cut-off write, so the FC's parser starts over (it needs 1.1 ms) */
#define UART_RETRY_NS 1000000000LL
#define TEL_GAP_NS 50000000LL     /* a telemetry frame that stops half way for this long is dropped */

static char host[128] = "10.10.0.8";
static int control_port = 2223, info_port = 2224;
static long hold_ms = 300;
static int any_source;
static volatile sig_atomic_t stop;

/* What the control process shows the status process (shared memory, for display only) */
enum { S_START, S_RESOLVE, S_PORT, S_WAITING, S_PILOT, S_HOLDING, S_SILENT };
static const char *const STATE[] = {
    "STARTING",
    "NO ADDRESS (host can't be resolved, retrying)",
    "NO PORT (can't bind the control port, retrying)",
    "WAITING (no station frame yet, sending nothing)",
    "PILOT (forwarding station frames)",
    "HOLDING last station frame",
    "SILENT (station frames stopped: the FC's own failsafe decides)",
};
struct shared {
    volatile int state, uart_open, uart_err, uart_baud;
    volatile int64_t last_rx;
    volatile uint32_t from, refused_from;
    volatile unsigned in, bad, refused, merged, out, short_writes, telemetry;
};
static struct shared *sh;

static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void say(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stdout, fmt, ap);
    va_end(ap);
    fputc('\n', stdout);
    fflush(stdout);
}

static uint8_t crc8(const uint8_t *p, int n) {
    uint8_t c = 0;
    while (n--) {
        c ^= *p++;
        for (int i = 0; i < 8; i++) c = (c & 0x80) ? (uint8_t)((c << 1) ^ 0xD5) : (uint8_t)(c << 1);
    }
    return c;
}

static void read_config(void) {
    FILE *f = fopen(CONFIG, "r");
    if (!f) {
        say("no %s, using defaults", CONFIG);
        return;
    }
    char line[256];
    while (fgets(line, sizeof line, f)) {
        char *eq = strchr(line, '=');
        if (!eq) continue;
        *eq = 0;
        char *k = line, *v = eq + 1;
        v[strcspn(v, "\r\n")] = 0;
        while (*v == ' ') v++;
        if (!strcmp(k, "host")) snprintf(host, sizeof host, "%s", v);
        else if (!strcmp(k, "CONTROL_PORT")) control_port = atoi(v);
        else if (!strcmp(k, "CAM_INFO_PORT")) info_port = atoi(v);
        else if (!strcmp(k, "HOLD_MS")) hold_ms = atol(v);
        else if (!strcmp(k, "ANY_SOURCE")) any_source = atoi(v);
        /* STABILIZE_TIMEOUT, FAILSAFE_TIMEOUT, LOCAL_TIMEOUT, ELRS_SWITCH_PIN, HOVER_VALUE: not used */
    }
    fclose(f);
    if (hold_ms < 0) hold_ms = 0;
    if (hold_ms > 2000) hold_ms = 2000;  /* never hold the pilot's last frame for long */
}

/* host may be a name (/etc/hosts, e.g. "operator") or an address; retried until it resolves */
static int resolve(struct sockaddr_in *a, int port) {
    struct addrinfo hints = {0}, *r = NULL;
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_DGRAM;
    if (getaddrinfo(host, NULL, &hints, &r) != 0 || !r) return -1;
    *a = *(struct sockaddr_in *)r->ai_addr;
    a->sin_port = htons(port);
    freeaddrinfo(r);
    return 0;
}

/* Raw 420000 8N1 or nothing: a port left with echo or line editing on would send the FC bytes of its own. */
static int open_uart(void) {
    int fd = open(UART_DEV, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct termios2 t;
    if (ioctl(fd, TCGETS2, &t) != 0) goto fail;
    t.c_cflag &= ~(CBAUD | (CBAUD << IBSHIFT) | CSIZE | PARENB | CSTOPB | CRTSCTS);
    t.c_cflag |= BOTHER | CS8 | CREAD | CLOCAL;
    t.c_iflag = 0;
    t.c_oflag = 0;
    t.c_lflag = 0;
    t.c_ispeed = t.c_ospeed = 420000;
    t.c_cc[VMIN] = 0;
    t.c_cc[VTIME] = 0;
    if (ioctl(fd, TCSETS2, &t) != 0 || ioctl(fd, TCGETS2, &t) != 0) goto fail;
    if (t.c_iflag || (t.c_oflag & OPOST) || (t.c_lflag & (ECHO | ICANON | ISIG)) ||
        (t.c_cflag & (CSIZE | PARENB | CSTOPB | CRTSCTS)) != CS8) {
        errno = EINVAL;
        goto fail;
    }
    sh->uart_baud = (int)t.c_ospeed;                /* what the driver says it got; shown in the status */
    if (t.c_ospeed < 420000 * 0.97 || t.c_ospeed > 420000 * 1.03) {
        errno = ERANGE;
        goto fail;
    }
    if (ioctl(fd, TCFLSH, TCIOFLUSH) != 0) goto fail;
    return fd;
fail:;
    int e = errno;
    close(fd);
    errno = e;
    return -1;
}

static int uart = -1;
static int64_t uart_retry, uart_quiet_until;

/* ---- FC telemetry: forward complete CRSF frames ---- */
static uint8_t tbuf[512];
static int tlen;
static int64_t tel_last;

static void close_uart(int64_t now, int err) {
    ioctl(uart, TCFLSH, TCIOFLUSH);                 /* or close() waits for unsent bytes */
    close(uart);
    uart = -1;
    uart_retry = now + UART_RETRY_NS;
    tlen = 0;
    sh->uart_open = 0;
    sh->uart_err = err;
}

/* 1: the UART took the whole frame */
static int write_frame(const uint8_t *f) {
    if (uart < 0 || now_ns() < uart_quiet_until) return 0;
    ssize_t n = write(uart, f, FRAME_LEN);
    if (n == FRAME_LEN) {
        sh->out++;
        return 1;
    }
    if (n < 0 && errno == EINTR) return 0;
    sh->short_writes++;
    if (n < 0 && errno != EAGAIN) {
        close_uart(now_ns(), errno);
        return 0;
    }
    /* The driver's buffer (4 KB, 0.1 s) is full: everything in it is old. Drop it, leave a gap, try again. */
    if (ioctl(uart, TCFLSH, TCOFLUSH) != 0) close_uart(now_ns(), errno);
    uart_quiet_until = now_ns() + UART_GAP_NS;
    return 0;
}

static void forward_telemetry(int sock, const struct sockaddr_in *dst) {
    uint8_t out[512];
    int olen = 0, i = 0;
    while (tlen - i >= 4) {
        int len = tbuf[i + 1];                       /* type + payload + crc */
        if (len < 2 || len > 62) { i++; continue; }  /* not a frame start: resync */
        if (tlen - i < len + 2) break;               /* incomplete: wait for more */
        if (crc8(tbuf + i + 2, len - 1) != tbuf[i + len + 1]) { i++; continue; }
        memcpy(out + olen, tbuf + i, len + 2);
        olen += len + 2;
        i += len + 2;
    }
    memmove(tbuf, tbuf + i, tlen - i);
    tlen -= i;
    if (tlen > 400) tlen = 0;                       /* garbage: start over */
    if (olen > 0 && sendto(sock, out, olen, MSG_DONTWAIT, (const struct sockaddr *)dst, sizeof *dst) > 0) sh->telemetry++;
}

/* ---- status process: temperature, link rates, modem line, status file. Anything here may hang. ---- */
static int read_temp(void) {
    FILE *f = fopen(TEMP_FILE, "r");
    int t = 0;
    if (f) {
        char s[128] = "";
        if (fgets(s, sizeof s, f)) {
            char *p = strstr(s, "Temperature");
            t = atoi(p ? p + 11 : s);
        }
        fclose(f);
    }
    return t;
}

/* bytes received / sent over all interfaces except lo */
static void net_bytes(unsigned long long *rx, unsigned long long *tx) {
    *rx = *tx = 0;
    FILE *f = fopen("/proc/net/dev", "r");
    if (!f) return;
    char line[512];
    while (fgets(line, sizeof line, f)) {
        char *c = strchr(line, ':');
        if (!c) continue;
        *c = 0;
        char *name = line;
        while (*name == ' ') name++;
        if (!strcmp(name, "lo")) continue;
        unsigned long long v[16] = {0};
        if (sscanf(c + 1, "%llu %llu %llu %llu %llu %llu %llu %llu %llu", &v[0], &v[1], &v[2], &v[3], &v[4],
                   &v[5], &v[6], &v[7], &v[8]) == 9) {
            *rx += v[0];
            *tx += v[8];
        }
    }
    fclose(f);
}

static pid_t at_pid = -1;       /* the running at_command */
static pid_t at_done = -1;      /* a finished or killed one, not reaped yet */
static int at_fd = -1;
static int64_t at_started;
static char at_out[512];
static int at_len;

/* 1 when the child is gone, 0 while it is still there */
static int reaped(pid_t pid) {
    pid_t r = waitpid(pid, NULL, WNOHANG);
    return r == pid || (r < 0 && errno == ECHILD);
}

static void start_at_command(void) {
    int p[2];
    /* one at a time: a child stuck in the modem driver can't be killed, so don't pile more up behind it */
    if (at_done > 0 && reaped(at_done)) at_done = -1;
    if (at_pid > 0 || at_done > 0 || pipe(p) != 0) return;
    pid_t me = getpid(), pid = fork();
    if (pid == 0) {
        setpgid(0, 0);                              /* own group, so its helpers can be killed with it */
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() != me) _exit(0);
        signal(SIGPIPE, SIG_DFL);
        dup2(p[1], 1);
        for (int fd = 3; fd < 64; fd++) close(fd);
        execlp("at_command", "at_command", (char *)NULL);
        _exit(127);
    }
    close(p[1]);
    if (pid < 0) {
        close(p[0]);
        return;
    }
    setpgid(pid, pid);
    fcntl(p[0], F_SETFL, O_NONBLOCK);
    at_pid = pid;
    at_fd = p[0];
    at_started = now_ns();
    at_len = 0;
}

static void finish_at_command(int sock, const struct sockaddr_in *info, int killed) {
    if (at_fd >= 0) close(at_fd);
    at_fd = -1;
    if (at_pid > 0) {
        kill(-at_pid, SIGKILL);                     /* its output is complete, or it ran out of time */
        kill(at_pid, SIGKILL);
        at_done = reaped(at_pid) ? -1 : at_pid;
    }
    at_pid = -1;
    if (!killed) sendto(sock, at_out, at_len, 0, (const struct sockaddr *)info, sizeof *info);
}

static void write_status_file(void) {
    FILE *f = fopen(STATUS_FILE, "w");
    if (!f) return;
    int64_t now = now_ns();
    char lastf[96] = "never", refused[96] = "";
    struct in_addr a;
    if (sh->last_rx) {
        a.s_addr = sh->from;
        snprintf(lastf, sizeof lastf, "%.1f s ago from %s", (now - sh->last_rx) / 1e9, inet_ntoa(a));
    }
    if (sh->refused) {
        a.s_addr = sh->refused_from;
        snprintf(refused, sizeof refused, " (last from %s, only %s may fly)", inet_ntoa(a), host);
    }
    fprintf(f, "%s\nstate: %s\nlast station frame: %s\n", VERSION, STATE[sh->state], lastf);
    fprintf(f, "frames in %u, merged %u, bad %u, wrong sender %u%s\n", sh->in, sh->merged, sh->bad, sh->refused, refused);
    fprintf(f, "written to FC %u, cut off %u, telemetry datagrams %u\n", sh->out, sh->short_writes, sh->telemetry);
    if (sh->uart_open) fprintf(f, "uart %s: open, %d baud\n", UART_DEV, sh->uart_baud);
    else if (sh->uart_err == ERANGE) fprintf(f, "uart %s: NOT OPEN, asked for 420000 baud and got %d\n", UART_DEV, sh->uart_baud);
    else fprintf(f, "uart %s: NOT OPEN%s%s\n", UART_DEV, sh->uart_err ? ", " : "", sh->uart_err ? strerror(sh->uart_err) : "");
    fprintf(f, "station %s (control %d, info %d), hold %ld ms, written at uptime %.0f s\n", host, control_port, info_port,
            hold_ms, now / 1e9);
    fclose(f);
}

static void status_process(pid_t parent) {
    prctl(PR_SET_PDEATHSIG, SIGKILL);               /* never outlives the control process */
    if (getppid() != parent) _exit(0);
    signal(SIGTERM, SIG_DFL);
    signal(SIGINT, SIG_DFL);
    int sock = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    struct sockaddr_in info;
    int known = 0, last_state = -1;
    unsigned long long rx0, tx0;
    net_bytes(&rx0, &tx0);
    int64_t t0 = now_ns(), next = t0 + STATUS_NS;
    for (;;) {
        int64_t now = now_ns();
        int wait = (int)((next - now) / 1000000LL);
        struct pollfd p = {at_fd, POLLIN, 0};
        poll(&p, 1, wait < 0 ? 0 : wait > 100 ? 100 : wait);
        now = now_ns();
        if (at_fd >= 0 && (p.revents & (POLLIN | POLLHUP))) {
            ssize_t n = read(at_fd, at_out + at_len, sizeof at_out - at_len);
            if (n > 0) at_len += n;
            if (n == 0 || at_len >= (int)sizeof at_out) finish_at_command(sock, &info, !known);
        }
        if (at_pid > 0 && now - at_started > AT_LIMIT_NS) finish_at_command(sock, &info, 1);
        if (now < next) continue;
        next = now + STATUS_NS;

        if (sh->state != last_state) say("%s", STATE[last_state = sh->state]);
        write_status_file();
        if (!known && resolve(&info, info_port) == 0) known = 1;
        unsigned long long rx, tx;
        net_bytes(&rx, &tx);
        double dt = (now - t0) / 1e9;
        /* the totals drop when an interface goes away (modem unplugged) */
        int rkb = rx >= rx0 && dt > 0 ? (int)((rx - rx0) / 1024.0 / dt + 0.5) : 0;
        int tkb = tx >= tx0 && dt > 0 ? (int)((tx - tx0) / 1024.0 / dt + 0.5) : 0;
        rx0 = rx;
        tx0 = tx;
        t0 = now;
        char line[128];
        int len = snprintf(line, sizeof line, "Temp: %d C, R: %d KB/s, T: %d KB/s, RSSI: 0, SNR: 0\n", read_temp(), rkb, tkb);
        if (known) sendto(sock, line, len, 0, (struct sockaddr *)&info, sizeof info);
        start_at_command();
    }
}

static void on_signal(int s) {
    (void)s;
    stop = 1;
}

/* Ends the status process and gives it a moment to go. It may be stuck, so never longer than that. */
static void end_status_process(pid_t p) {
    if (p <= 0) return;
    kill(p, SIGKILL);
    for (int i = 0; i < 20 && kill(p, 0) == 0; i++) usleep(5000);
}

int main(void) {
    struct sigaction sa = {0};
    sa.sa_handler = on_signal;                      /* no SA_RESTART: a signal ends poll() and sleep() */
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
    read_config();
    say("%s: host %s, control port %d, info port %d, hold %ld ms then silent", VERSION, host, control_port,
         info_port, hold_ms);

    sh = mmap(NULL, sizeof *sh, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (sh == MAP_FAILED) {
        say("no memory");
        return 1;
    }
    /* the status process starts first, so it has none of the control process's sockets or the UART */
    pid_t me_pid = getpid();
    pid_t sp = fork();
    if (sp == 0) status_process(me_pid);
    if (sp < 0) say("no status process: %s", strerror(errno));
    signal(SIGCHLD, SIG_IGN);                       /* if it dies only the status lines stop */

    struct sockaddr_in tel;
    while (!stop && resolve(&tel, control_port) != 0) {
        sh->state = S_RESOLVE;
        sleep(1);
    }
    if (stop) return 0;
    int tx = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    int rx = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (tx < 0 || rx < 0) {
        say("no socket: %s", strerror(errno));
        return 1;
    }
    struct sockaddr_in me = {0};
    me.sin_family = AF_INET;
    me.sin_port = htons(control_port);
    me.sin_addr.s_addr = htonl(INADDR_ANY);
    while (!stop && bind(rx, (struct sockaddr *)&me, sizeof me) != 0) {
        if (errno == EADDRINUSE) {                  /* never wait to take over from another one */
            say("port %d in use: masinaclient or another qfbridge is running", control_port);
            end_status_process(sp);
            return 1;
        }
        sh->state = S_PORT;
        sleep(1);
    }
    if (stop) return 0;
    sendto(tx, "INIT", 5, 0, (struct sockaddr *)&tel, sizeof tel);   /* 'I','N','I','T',0 as masinaclient */
    sh->state = S_WAITING;

    uint8_t last[FRAME_LEN];
    int run = 0;                                    /* arrivals in a row, see HOLD_EARN */
    int pending = 0;                                /* the UART hasn't taken the newest frame yet */
    int64_t last_rx = 0, last_try = 0;              /* last_rx 0: no frame yet */
    const int64_t hold_ns = hold_ms * 1000000LL;

    while (!stop) {
        int64_t now = now_ns();
        if (uart < 0 && now >= uart_retry) {
            uart = open_uart();
            sh->uart_open = uart >= 0;
            sh->uart_err = uart >= 0 ? 0 : errno;
            uart_retry = now_ns() + UART_RETRY_NS;
        }
        if (uart < 0) run = pending = 0;            /* what arrives while it is closed is never sent later */

        /* when to wake up next */
        int64_t wake = now + 100000000LL;
        if (pending && now + UART_GAP_NS < wake) wake = now + UART_GAP_NS;
        if (run >= HOLD_EARN && now - last_rx < hold_ns) {
            int64_t r = last_try + REPEAT_NS;
            if (r < last_rx + LATE_NS) r = last_rx + LATE_NS;
            if (r < wake) wake = r;
        }
        int timeout = wake <= now ? 0 : (int)((wake - now + 999999LL) / 1000000LL);
        struct pollfd p[2] = {{rx, POLLIN, 0}, {uart, POLLIN, 0}};
        int ready = poll(p, 2, timeout);
        if (stop) break;
        if (ready < 0) continue;
        now = now_ns();

        /* station frames: take everything that is waiting, keep the newest good one */
        int got = 0;
        for (int i = 0; i < MAX_DRAIN && (p[0].revents & POLLIN); i++) {
            uint8_t b[256];
            struct sockaddr_in from;
            socklen_t fl = sizeof from;
            ssize_t n = recvfrom(rx, b, sizeof b, MSG_DONTWAIT, (struct sockaddr *)&from, &fl);
            if (n < 0) break;
            if (!any_source && from.sin_addr.s_addr != tel.sin_addr.s_addr) {
                sh->refused++;
                sh->refused_from = from.sin_addr.s_addr;
            } else if (n == FRAME_LEN && b[0] == 0xC8 && b[1] == FRAME_LEN - 2 && b[2] == 0x16 &&
                       crc8(b + 2, FRAME_LEN - 3) == b[FRAME_LEN - 1]) {
                memcpy(last, b, FRAME_LEN);
                sh->in++;
                sh->from = from.sin_addr.s_addr;
                if (got++) sh->merged++;
            } else {
                sh->bad++;
            }
        }
        if (stop) break;
        if (got) {
            if (!last_rx || now - last_rx >= EARN_GAP_NS) run = 0;
            if (run < HOLD_EARN) run++;
            sh->last_rx = last_rx = last_try = now;
            pending = !write_frame(last);
        }

        /* hold: repeat the last frame through a short gap, then go silent */
        if (last_rx) {
            now = now_ns();
            int64_t since = now - last_rx;
            int holding = uart >= 0 && run >= HOLD_EARN && since >= LATE_NS && since < hold_ns;
            if (since >= RETRY_LIMIT_NS) pending = 0;
            if ((holding && now - last_try >= REPEAT_NS) || (pending && !got && now >= uart_quiet_until)) {
                last_try = now;
                pending = !write_frame(last);
            }
            sh->state = since <= 2 * REPEAT_NS ? S_PILOT : holding ? S_HOLDING : S_SILENT;
        }

        if (uart >= 0 && (p[1].revents & POLLIN)) {
            if (tlen && now - tel_last > TEL_GAP_NS) tlen = 0;
            ssize_t n = read(uart, tbuf + tlen, sizeof tbuf - tlen);
            if (n > 0) {
                tlen += n;
                tel_last = now;
                forward_telemetry(tx, &tel);
            } else if (n == 0 || (errno != EAGAIN && errno != EINTR)) {
                close_uart(now, n == 0 ? EIO : errno);
            }
        }
        if (uart >= 0 && (p[1].revents & (POLLERR | POLLHUP | POLLNVAL))) close_uart(now, EIO);
    }
    if (uart >= 0) close_uart(now_ns(), 0);         /* drops anything unsent; the FC sees a lost link */
    end_status_process(sp);
    say("stopping");
    return 0;
}
