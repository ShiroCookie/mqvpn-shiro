// Lab probe: Android engine loop, Kotlin-style vs native (reactor_run).
// Runs the client like the app with the native TUN path (Android reactor
// reads a real TUN, tun_output writes it), so ping/iperf through mq0 measure
// what the phone's loop would do. LOOP=kotlin mimics MqvpnPoller (tick,
// interest in ms, reactor_wait(ms), zero-wait streak of 8 then 1 ms);
// LOOP=native calls mqvpn_android_reactor_run(100 ms) (µs waits).
//
//   engine_loop_probe <server-ip> <port> <key> <iface> [iface2 ...]
// Then in the same netns: ping -I mq0 45.10.0.10 / iperf3 -c 45.10.0.10.
// Prints loop rounds/s and the process CPU every 5 s with STATS=1.

#include "reactor.h"
#include "libmqvpn.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static mqvpn_client_t *g_client;
static mqvpn_android_reactor_t *g_r;
static int g_tun = -1;

static void
log_fn(mqvpn_log_level_t level, const char *msg, void *ctx)
{
    (void)ctx;
    if (getenv("DBG") || (level >= MQVPN_LOG_INFO && !strstr(msg, "[xquic]")))
        printf("  lib: %s\n", msg);
}

static void
tun_out(const uint8_t *p, size_t l, void *c)
{
    (void)c;
    ssize_t n = write(g_tun, p, l);
    (void)n;
}

static void
cfg_ready(const mqvpn_tunnel_info_t *i, void *c)
{
    (void)c;
    char cmd[256], ip[32];
    inet_ntop(AF_INET, i->assigned_ip, ip, sizeof(ip));
    snprintf(cmd, sizeof(cmd),
             "ip addr add %s/%d dev mq0 && ip link set mq0 mtu %d up && "
             "ip route replace 45.10.0.0/24 dev mq0",
             ip, i->assigned_prefix, i->mtu);
    if (system(cmd) != 0) fprintf(stderr, "tun setup failed: %s\n", cmd);
    mqvpn_client_set_tun_active(g_client, 1, g_tun);
    mqvpn_android_reactor_set_tun(g_r, g_tun);
    printf("tunnel up: %s mtu %d\n", ip, i->mtu);
    fflush(stdout);
}

static int
bound_socket(const char *iface)
{
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, iface, strlen(iface) + 1) != 0) {
        perror("socket/SO_BINDTODEVICE");
        exit(2);
    }
    struct sockaddr_in a = {.sin_family = AF_INET};
    if (bind(fd, (struct sockaddr *)&a, sizeof(a)) != 0) { perror("bind"); exit(2); }
    return fd;
}

static double
cpu_s(void)
{
    struct rusage u;
    getrusage(RUSAGE_SELF, &u);
    return u.ru_utime.tv_sec + u.ru_stime.tv_sec + (u.ru_utime.tv_usec + u.ru_stime.tv_usec) / 1e6;
}

int
main(int argc, char **argv)
{
    if (argc < 5) {
        fprintf(stderr, "usage: %s server-ip port key iface [iface...]\n", argv[0]);
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    const char *loop = getenv("LOOP") ? getenv("LOOP") : "kotlin";
    int native = strcmp(loop, "native") == 0;

    g_tun = open("/dev/net/tun", O_RDWR | O_CLOEXEC);
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = IFF_TUN | IFF_NO_PI;
    snprintf(ifr.ifr_name, sizeof(ifr.ifr_name), "mq0");
    if (g_tun < 0 || ioctl(g_tun, TUNSETIFF, &ifr) < 0) { perror("tun"); return 2; }

    mqvpn_config_t *cfg = mqvpn_config_new();
    mqvpn_config_set_server(cfg, argv[1], atoi(argv[2]));
    mqvpn_config_set_auth_key(cfg, argv[3]);
    mqvpn_config_set_insecure(cfg, 1);
    mqvpn_config_set_multipath(cfg, 1);
    mqvpn_config_set_scheduler(cfg, getenv("SCHED") && !strcmp(getenv("SCHED"), "minrtt") ? MQVPN_SCHED_MINRTT : MQVPN_SCHED_WLB);
    mqvpn_config_set_hybrid_enabled(cfg, 1);
    mqvpn_config_set_log_level(cfg, getenv("DBG") ? MQVPN_LOG_DEBUG : MQVPN_LOG_WARN);

    mqvpn_client_callbacks_t cbs = MQVPN_CLIENT_CALLBACKS_INIT;
    cbs.tun_output = tun_out;
    cbs.tunnel_config_ready = cfg_ready;
    cbs.log = log_fn;
    mqvpn_client_t *c = mqvpn_client_new(cfg, &cbs, NULL);
    g_client = c;
    mqvpn_config_free(cfg);
    g_r = mqvpn_android_reactor_new();
    for (int i = 4; i < argc; i++) mqvpn_android_reactor_add_path(g_r, c, bound_socket(argv[i]), argv[i], 1, 1, 0);

    struct sockaddr_in sa = {.sin_family = AF_INET, .sin_port = htons(atoi(argv[2]))};
    inet_pton(AF_INET, argv[1], &sa.sin_addr);
    mqvpn_client_set_server_addr(c, (struct sockaddr *)&sa, sizeof(sa));
    mqvpn_client_connect(c);
    printf("loop=%s\n", loop);
    fflush(stdout);

    long rounds = 0, returns = 0;
    int streak = 0;
    time_t last = time(NULL);
    double cpu0 = cpu_s();
    for (;;) {
        mqvpn_client_tick(c);
        rounds++;
        if (native) {
            int n = mqvpn_android_reactor_run(g_r, c, 100);
            if (n > 0) rounds += n;
            returns++;
        } else {
            /* MqvpnPoller with minWaitMs = 0 (native TUN path) */
            mqvpn_interest_t in;
            memset(&in, 0, sizeof(in));
            in.struct_size = sizeof(in);
            mqvpn_client_get_interest(c, &in);
            int ms;
            if (in.is_idle) { streak = 0; ms = in.next_timer_ms < 1 ? 1 : (in.next_timer_ms > 100 ? 100 : in.next_timer_ms); }
            else if (in.next_timer_ms > 0) { streak = 0; ms = in.next_timer_ms; }
            else if (streak < 8) { streak++; ms = 0; }
            else { streak = 0; ms = 1; }
            mqvpn_android_reactor_wait(g_r, c, ms);
        }
        if (getenv("STATS") && time(NULL) - last >= 5) {
            double now = cpu_s();
            printf("rounds/s=%ld returns/s=%ld cpu=%.0f%%\n", rounds / 5, returns / 5,
                   (now - cpu0) * 100.0 / (time(NULL) - last));
            fflush(stdout);
            rounds = returns = 0;
            cpu0 = now;
            last = time(NULL);
        }
    }
}
