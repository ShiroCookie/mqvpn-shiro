// Lab probe: the Android flow for a network that appears AFTER the tunnel is up.
// One path at connect (like "cellular only"), a brand-new path added once the
// tunnel is established (like Wi-Fi joining later). Uses the Android reactor
// and the same calls as the app (add_path on a socket bound to the interface,
// set_server_addr, connect, tick + reactor_wait). Prints the path states.
//
// Build: see lab/README (late_path_probe). Run inside netns lc:
//   late_path_probe <server-ip> <port> <key> <first-iface> <late-iface> [request_server_sched 0|1]

#include "reactor.h"
#include "libmqvpn.h"

#include <arpa/inet.h>
#include <net/if.h>
#include <sys/ioctl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static int64_t
now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void
log_fn(mqvpn_log_level_t level, const char *msg, void *ctx)
{
    (void)ctx;
    if (getenv("DBG") || (level >= MQVPN_LOG_INFO && !strstr(msg, "[xquic]"))) printf("  lib: %s\n", msg);
}
static void tun_out(const uint8_t *p, size_t l, void *c) { (void)p; (void)l; (void)c; }
static mqvpn_client_t *g_client;
/* like the app: the TUN is up once the tunnel config arrives (a dummy fd here) */
static void cfg_ready(const mqvpn_tunnel_info_t *i, void *c)
{
    (void)i; (void)c;
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, sv) == 0) mqvpn_client_set_tun_active(g_client, 1, sv[0]);
}

/* like Network.bindSocket(): an unconnected UDP socket pinned to the interface */
static int
bound_socket(const char *iface)
{
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, iface, strlen(iface) + 1) != 0) {
        perror("socket/SO_BINDTODEVICE");
        exit(2);
    }
    struct sockaddr_in a = {.sin_family = AF_INET};
    if (getenv("LOCALIP")) { /* like the Linux client: bind to the interface's address */
        struct ifreq ifr;
        memset(&ifr, 0, sizeof(ifr));
        snprintf(ifr.ifr_name, sizeof(ifr.ifr_name), "%s", iface);
        if (ioctl(fd, SIOCGIFADDR, &ifr) == 0)
            a.sin_addr = ((struct sockaddr_in *)&ifr.ifr_addr)->sin_addr;
    }
    if (bind(fd, (struct sockaddr *)&a, sizeof(a)) != 0) { perror("bind"); exit(2); }
    return fd;
}

static void
show(mqvpn_client_t *c, const char *when)
{
    mqvpn_path_info_t p[MQVPN_MAX_PATHS];
    memset(p, 0, sizeof(p));
    for (int i = 0; i < MQVPN_MAX_PATHS; i++) p[i].struct_size = sizeof(p[i]);
    int n = 0;
    mqvpn_client_get_paths(c, p, MQVPN_MAX_PATHS, &n);
    printf("[%s] state=%d", when, (int)mqvpn_client_get_state(c));
    for (int i = 0; i < n; i++)
        printf("  %s=%s(rx=%llu)", p[i].name, mqvpn_path_status_string(p[i].status),
               (unsigned long long)p[i].bytes_rx);
    printf("\n");
}

static void
run_for(mqvpn_mobile_reactor_t *r, mqvpn_client_t *c, int ms)
{
    int64_t end = now_ms() + ms;
    while (now_ms() < end) {
        mqvpn_client_tick(c);
        mqvpn_interest_t in = {.struct_size = sizeof(in)};
        mqvpn_client_get_interest(c, &in);
        int t = in.next_timer_ms;
        if (t < 0 || t > 50) t = 50;
        mqvpn_mobile_reactor_wait(r, c, t);
    }
}

int
main(int argc, char **argv)
{
    if (argc < 6) {
        fprintf(stderr, "usage: %s server-ip port key first-iface late-iface [req_sched]\n", argv[0]);
        return 2;
    }
    int req = argc > 6 ? atoi(argv[6]) : 1;

    mqvpn_config_t *cfg = mqvpn_config_new();
    mqvpn_config_set_server(cfg, argv[1], atoi(argv[2]));
    mqvpn_config_set_auth_key(cfg, argv[3]);
    mqvpn_config_set_insecure(cfg, 1);
    mqvpn_config_set_multipath(cfg, 1);
    mqvpn_config_set_scheduler(cfg, MQVPN_SCHED_WLB);
    mqvpn_config_set_request_server_scheduler(cfg, req);
    mqvpn_config_set_log_level(cfg, getenv("DBG") ? MQVPN_LOG_DEBUG : MQVPN_LOG_INFO);

    mqvpn_client_callbacks_t cbs = MQVPN_CLIENT_CALLBACKS_INIT;
    cbs.tun_output = tun_out;
    cbs.tunnel_config_ready = cfg_ready;
    cbs.log = log_fn;
    mqvpn_client_t *c = mqvpn_client_new(cfg, &cbs, NULL);
    g_client = c;
    mqvpn_config_free(cfg);
    mqvpn_mobile_reactor_t *r = mqvpn_mobile_reactor_new();

    struct sockaddr_in sa = {.sin_family = AF_INET, .sin_port = htons(atoi(argv[2]))};
    inet_pton(AF_INET, argv[1], &sa.sin_addr);

    printf("== start with only %s (request_server_scheduler=%d)\n", argv[4], req);
    mqvpn_mobile_reactor_add_path(r, c, bound_socket(argv[4]), argv[4], 0, 0, 0, NULL);
    if (getenv("BOTH_AT_START")) { /* the case that works on the phone: two paths at connect */
        mqvpn_path_handle_t h = mqvpn_mobile_reactor_add_path(r, c, bound_socket(argv[5]), argv[5], 0, 0, 0, NULL);
        mqvpn_client_set_server_addr(c, (struct sockaddr *)&sa, sizeof(sa));
        mqvpn_client_connect(c);
        run_for(r, c, 5000);
        show(c, "both, after 5 s");
        if (getenv("HOLD")) { /* mqvpn_client_hold_path, as the app's speed test uses it */
            printf("hold %s for 60 s: %d\n", argv[5], mqvpn_client_hold_path(c, h, 60000));
            printf("again: %d\n", mqvpn_client_hold_path(c, h, 60000));
            run_for(r, c, 1500);
            show(c, "+1.5 s");
            run_for(r, c, 6000);
            show(c, "+7.5 s");
            printf("back: %d\n", mqvpn_client_hold_path(c, h, 0));
            run_for(r, c, 1000);
            show(c, "+1 s");
            printf("hold for 4 s: %d\n", mqvpn_client_hold_path(c, h, 4000));
            printf("back at once: %d\n", mqvpn_client_hold_path(c, h, 0));
            run_for(r, c, 1500);
            show(c, "+1.5 s");
            printf("hold for 4 s, no call to end it: %d\n", mqvpn_client_hold_path(c, h, 4000));
            run_for(r, c, 2500);
            show(c, "+2.5 s");
            run_for(r, c, 3500);
            show(c, "+6 s");
            return 0;
        }
        mqvpn_mobile_reactor_remove_path(r, c, h);
        run_for(r, c, 2000);
        mqvpn_mobile_reactor_path_released(r, c, h);
        show(c, "late iface removed");
        printf("== %s comes back (new path)\n", argv[5]);
        mqvpn_mobile_reactor_add_path(r, c, bound_socket(argv[5]), argv[5], 0, 0, 0, NULL);
        run_for(r, c, 10000);
        show(c, "+10 s");
        return 0;
    }
    mqvpn_client_set_server_addr(c, (struct sockaddr *)&sa, sizeof(sa));
    mqvpn_client_connect(c);
    run_for(r, c, 5000);
    show(c, "after 5 s");

    printf("== %s appears (new path)\n", argv[5]);
    mqvpn_mobile_reactor_add_path(r, c, bound_socket(argv[5]), argv[5], 0, 0, 0, NULL);
    run_for(r, c, 1000);
    show(c, "+1 s");
    run_for(r, c, 9000);
    show(c, "+10 s");
    return 0;
}
