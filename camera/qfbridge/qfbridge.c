/*
 * qfbridge: a drop-in replacement for masinaclient on the QuadroFleet SSC30KQ camera.
 *
 * Same interface as masinaclient (QuadroFleet Masina, 2025-04-24), so the station needs no changes:
 *   - control frames from the station: UDP, any address, port CONTROL_PORT (2223), 26-byte CRSF RC frames
 *   - to the FC: /dev/ttyS2, 420000 baud 8N1 (CRSF)
 *   - FC telemetry: read from the UART, sent to host:CONTROL_PORT (complete CRSF frames per datagram)
 *   - "INIT\0" to host:CONTROL_PORT at start
 *   - every 0.5 s to host:CAM_INFO_PORT (2224): "Temp: N C, R: N KB/s, T: N KB/s, RSSI: 0, SNR: 0\n",
 *     then the output of `at_command` (the modem's +QENG line) as a second datagram
 *   - settings from /root/config.txt (host, CONTROL_PORT, CAM_INFO_PORT; plus HOLD_MS, see below)
 *
 * What is different (the reason it exists):
 *   - It never makes up frames. Before the station's first frame it sends nothing; when the station's frames
 *     stop it repeats the last one for HOLD_MS (default 300 ms, to ride through short gaps) and then goes
 *     SILENT, so the flight controller sees a real receiver loss and runs its own failsafe.
 *     (masinaclient sent ARM on + throttle 1500 from boot and after 250 ms of loss, and AUX4 high later.)
 *   - All timing uses CLOCK_MONOTONIC, so the camera's clock stepping (NTP at boot, ~600 days) can't
 *     trigger anything.
 *   - Control frames must be valid CRSF RC frames (address 0xC8, type 0x16, CRC8 ok); others are dropped.
 *   - A frame is written to the FC as soon as it arrives (masinaclient polled every ~24 ms).
 *   - at_command runs in a child with a 2 s limit and is never waited for, so a hung modem can't hold up
 *     the control frames or the status reports.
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
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define VERSION "qfbridge 1.1"

static const char *CONFIG = "/root/config.txt";
static const char *UART_DEV = "/dev/ttyS2";
static const char *TEMP_FILE = "/sys/devices/virtual/mstar/msys/TEMP_R";
static const char *STATUS_FILE = "/tmp/qfbridge.status";

#define FRAME_LEN 26              /* station RC frame: C8 18 16 <22 bytes> CRC */
#define REPEAT_NS 20000000LL      /* while holding, repeat the last frame every 20 ms ... */
#define LATE_NS 30000000LL        /* ... once the next one is late (station sends every 20 ms) */
#define STATUS_NS 500000000LL
#define AT_LIMIT_NS 2000000000LL

static char host[128] = "10.10.0.8";
static int control_port = 2223, info_port = 2224;
static long hold_ms = 300;
static volatile sig_atomic_t stop;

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

static int open_uart(void) {
    int fd = open(UART_DEV, O_RDWR | O_NOCTTY | O_NONBLOCK);
    if (fd < 0) return -1;
    struct termios2 t;
    if (ioctl(fd, TCGETS2, &t) == 0) {
        t.c_cflag &= ~(CBAUD | CSIZE | PARENB | CSTOPB | CRTSCTS);
        t.c_cflag |= BOTHER | CS8 | CREAD | CLOCAL;
        t.c_iflag = 0;
        t.c_oflag = 0;
        t.c_lflag = 0;
        t.c_ispeed = t.c_ospeed = 420000;
        t.c_cc[VMIN] = 0;
        t.c_cc[VTIME] = 0;
        if (ioctl(fd, TCSETS2, &t) != 0) say("warning: could not set 420000 baud on %s: %s", UART_DEV, strerror(errno));
    }
    return fd;
}

/* ---- FC telemetry: forward complete CRSF frames ---- */
static uint8_t tbuf[512];
static int tlen;

static void forward_telemetry(int sock, const struct sockaddr_in *dst, long *sent) {
    uint8_t out[512];
    int olen = 0, i = 0;
    while (tlen - i >= 4) {
        int len = tbuf[i + 1];                       /* type + payload + crc */
        if (len < 2 || len > 62) { i++; continue; }  /* not a frame start: resync */
        if (tlen - i < len + 2) break;               /* incomplete: wait for more */
        if (crc8(tbuf + i + 2, len - 1) != tbuf[i + len + 1]) { i++; continue; }
        if (olen + len + 2 > (int)sizeof out) break;
        memcpy(out + olen, tbuf + i, len + 2);
        olen += len + 2;
        i += len + 2;
    }
    memmove(tbuf, tbuf + i, tlen - i);
    tlen -= i;
    if (tlen > 400) tlen = 0;                       /* garbage: start over */
    if (olen > 0 && sendto(sock, out, olen, 0, (const struct sockaddr *)dst, sizeof *dst) > 0) (*sent)++;
}

/* ---- status: temperature, link rates, modem line ---- */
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

static void start_at_command(void) {
    int p[2];
    /* one at a time: a child stuck in the modem driver can't be killed, so don't pile more up behind it */
    if (at_done > 0 && waitpid(at_done, NULL, WNOHANG) != 0) at_done = -1;
    if (at_pid > 0 || at_done > 0 || pipe(p) != 0) return;
    pid_t pid = fork();
    if (pid == 0) {
        setpgid(0, 0);                              /* own group, so its helpers can be killed with it */
        signal(SIGPIPE, SIG_DFL);
        dup2(p[1], 1);
        for (int fd = 3; fd < 64; fd++) close(fd);  /* not the UART or the sockets */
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
        /* never block here: this loop also carries the control frames */
        at_done = waitpid(at_pid, NULL, WNOHANG) == 0 ? at_pid : -1;
    }
    at_pid = -1;
    if (!killed) sendto(sock, at_out, at_len, 0, (const struct sockaddr *)info, sizeof *info);
}

static void on_signal(int s) {
    (void)s;
    stop = 1;
}

int main(void) {
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);
    read_config();
    say("%s: host %s, control port %d, info port %d, hold %ld ms then silent", VERSION, host, control_port,
         info_port, hold_ms);

    int rx = socket(AF_INET, SOCK_DGRAM, 0);
    int tx = socket(AF_INET, SOCK_DGRAM, 0);
    int on = 1;
    fcntl(rx, F_SETFL, O_NONBLOCK);                 /* no socket call may hold up the control frames */
    fcntl(tx, F_SETFL, O_NONBLOCK);
    setsockopt(rx, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
    struct sockaddr_in me = {0};
    me.sin_family = AF_INET;
    me.sin_port = htons(control_port);
    me.sin_addr.s_addr = htonl(INADDR_ANY);
    while (bind(rx, (struct sockaddr *)&me, sizeof me) != 0 && !stop) {
        say("bind :%d failed (%s), retrying", control_port, strerror(errno));
        sleep(1);
    }

    struct sockaddr_in tel, info;
    while (!stop && (resolve(&tel, control_port) != 0 || resolve(&info, info_port) != 0)) {
        say("cannot resolve host '%s', retrying", host);
        sleep(1);
    }
    sendto(tx, "INIT", 5, 0, (struct sockaddr *)&tel, sizeof tel);   /* 'I','N','I','T',0 as masinaclient */

    int uart = -1;
    int64_t uart_retry = 0;
    uint8_t last[FRAME_LEN];
    int have_frame = 0;
    int64_t last_rx = 0, last_write = 0, next_status = now_ns() + STATUS_NS, next_file = 0;
    long frames_in = 0, frames_bad = 0, frames_out = 0, tel_sent = 0;
    char source[64] = "-";
    unsigned long long nrx0, ntx0;
    net_bytes(&nrx0, &ntx0);
    int64_t net_t0 = now_ns();
    const char *state = "WAITING (no station frame yet, sending nothing)";

    while (!stop) {
        int64_t now = now_ns();
        if (uart < 0 && now >= uart_retry) {
            uart = open_uart();
            if (uart < 0) {
                say("cannot open %s (%s), retrying", UART_DEV, strerror(errno));
                uart_retry = now + 1000000000LL;
            }
        }

        /* when to wake up next */
        int64_t wake = next_status;
        if (have_frame && now - last_rx <= hold_ms * 1000000LL) {
            int64_t r = last_write + REPEAT_NS;
            if (r < last_rx + LATE_NS) r = last_rx + LATE_NS;
            if (r < wake) wake = r;
        }
        if (at_pid > 0 && at_started + AT_LIMIT_NS < wake) wake = at_started + AT_LIMIT_NS;
        int timeout = (int)((wake - now) / 1000000LL);
        if (timeout < 0) timeout = 0;
        if (timeout > 100) timeout = 100;

        struct pollfd p[3] = {{rx, POLLIN, 0}, {uart, POLLIN, 0}, {at_fd, POLLIN, 0}};
        poll(p, 3, timeout);
        now = now_ns();

        if (p[0].revents & POLLIN) {
            uint8_t b[256];
            struct sockaddr_in from;
            socklen_t fl = sizeof from;
            ssize_t n = recvfrom(rx, b, sizeof b, 0, (struct sockaddr *)&from, &fl);
            if (n == FRAME_LEN && b[0] == 0xC8 && b[1] == FRAME_LEN - 2 && b[2] == 0x16 &&
                crc8(b + 2, FRAME_LEN - 3) == b[FRAME_LEN - 1]) {
                memcpy(last, b, FRAME_LEN);
                have_frame = 1;
                last_rx = now;
                frames_in++;
                snprintf(source, sizeof source, "%s:%d", inet_ntoa(from.sin_addr), ntohs(from.sin_port));
                if (uart >= 0 && write(uart, last, FRAME_LEN) == FRAME_LEN) frames_out++;
                last_write = now;
            } else if (n > 0) {
                frames_bad++;
            }
        }

        /* hold: repeat the last frame through short gaps, then go silent */
        if (have_frame) {
            int64_t since = now - last_rx;
            if (since <= hold_ms * 1000000LL) {
                state = since > 2 * REPEAT_NS ? "HOLDING last station frame" : "PILOT (forwarding station frames)";
                if (since >= LATE_NS && now - last_write >= REPEAT_NS) {
                    if (uart >= 0 && write(uart, last, FRAME_LEN) == FRAME_LEN) frames_out++;
                    last_write = now;
                }
            } else {
                state = "SILENT (station frames stopped: the FC's own failsafe decides)";
            }
        }

        if (uart >= 0 && (p[1].revents & POLLIN)) {
            ssize_t n = read(uart, tbuf + tlen, sizeof tbuf - tlen);
            if (n > 0) {
                tlen += n;
                forward_telemetry(tx, &tel, &tel_sent);
            } else if (n == 0 || (n < 0 && errno != EAGAIN)) {
                close(uart);
                uart = -1;
                uart_retry = now + 1000000000LL;
            }
        }
        if (uart >= 0 && (p[1].revents & (POLLERR | POLLHUP))) {
            close(uart);
            uart = -1;
            uart_retry = now + 1000000000LL;
        }

        if (at_fd >= 0 && (p[2].revents & (POLLIN | POLLHUP))) {
            ssize_t n = read(at_fd, at_out + at_len, sizeof at_out - at_len);
            if (n > 0) at_len += n;
            if (n == 0 || at_len >= (int)sizeof at_out) finish_at_command(tx, &info, 0);
        }
        if (at_pid > 0 && now - at_started > AT_LIMIT_NS) finish_at_command(tx, &info, 1);

        if (now >= next_status) {
            next_status += STATUS_NS;
            if (next_status < now) next_status = now + STATUS_NS;
            unsigned long long nrx, ntx;
            net_bytes(&nrx, &ntx);
            double dt = (now - net_t0) / 1e9;
            int rkb = dt > 0 ? (int)((nrx - nrx0) / 1024.0 / dt + 0.5) : 0;
            int tkb = dt > 0 ? (int)((ntx - ntx0) / 1024.0 / dt + 0.5) : 0;
            nrx0 = nrx;
            ntx0 = ntx;
            net_t0 = now;
            char line[128];
            int len = snprintf(line, sizeof line, "Temp: %d C, R: %d KB/s, T: %d KB/s, RSSI: 0, SNR: 0\n",
                               read_temp(), rkb, tkb);
            sendto(tx, line, len, 0, (struct sockaddr *)&info, sizeof info);
            start_at_command();
        }

        if (now >= next_file) {
            next_file = now + 1000000000LL;
            char lastf[96] = "never";
            if (have_frame) snprintf(lastf, sizeof lastf, "%.1f s ago from %s", (now - last_rx) / 1e9, source);
            FILE *f = fopen(STATUS_FILE, "w");
            if (f) {
                fprintf(f, "%s\nstate: %s\nlast station frame: %s\nframes in %ld, rejected %ld, written to FC %ld, "
                           "telemetry datagrams %ld\nstation: %s (control %d, info %d), uart %s, hold %ld ms\n",
                        VERSION, state, lastf, frames_in, frames_bad, frames_out, tel_sent, host, control_port,
                        info_port, uart >= 0 ? "open" : "NOT OPEN", hold_ms);
                fclose(f);
            }
        }
    }
    say("stopping");
    return 0;
}
