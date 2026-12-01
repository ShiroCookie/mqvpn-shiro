// Lab probe: SOCKS5 proxy on the socket stream lane (Android "Stufe 2").
// Connects like the app (Android reactor, one bound UDP socket per path,
// hybrid TCP lane on), then runs a minimal SOCKS5 server (no auth) on a local
// port. Each CONNECT is handed to mqvpn_client_stream_attach(), so the bytes
// go socket -> mqvpn-tcp stream -> server, without TUN/kernel TCP/lwIP.
//
// Build: see lab/README (socks_lane_probe). Run inside netns lc:
//   socks_lane_probe <server-ip> <port> <key> <listen-port> <iface> [iface2 ...]
// then e.g.  curl --socks5 127.0.0.1:<listen-port> http://45.10.0.10:8080/big

#include "reactor.h"
#include "libmqvpn.h"

#include <arpa/inet.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static mqvpn_client_t *g_client;
static int g_ready;

static void
log_fn(mqvpn_log_level_t level, const char *msg, void *ctx)
{
    (void)ctx;
    if (getenv("DBG") || (level >= MQVPN_LOG_INFO && !strstr(msg, "[xquic]")))
        printf("  lib: %s\n", msg);
}
static void tun_out(const uint8_t *p, size_t l, void *c) { (void)p; (void)l; (void)c; }
static void
cfg_ready(const mqvpn_tunnel_info_t *i, void *c)
{
    (void)i; (void)c;
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, sv) == 0) mqvpn_client_set_tun_active(g_client, 1, sv[0]);
    g_ready = 1;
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

static int
read_n(int fd, uint8_t *b, size_t n)
{
    size_t got = 0;
    while (got < n) {
        ssize_t r = recv(fd, b + got, n - got, 0);
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

/* Blocking SOCKS5 greeting + request (local client, quick). 0 = attached. */
static int
socks_accept(int cfd)
{
    uint8_t b[300];
    if (read_n(cfd, b, 2) || b[0] != 5 || read_n(cfd, b + 2, b[1])) return -1;
    uint8_t m[2] = {5, 0};
    if (send(cfd, m, 2, MSG_NOSIGNAL) != 2) return -1;
    if (read_n(cfd, b, 4) || b[0] != 5 || b[1] != 1) return -1;
    uint8_t ip[16];
    int ip_len;
    if (b[3] == 1) {
        if (read_n(cfd, ip, 4)) return -1;
        ip_len = 4;
    } else if (b[3] == 4) {
        if (read_n(cfd, ip, 16)) return -1;
        ip_len = 16;
    } else if (b[3] == 3) {
        uint8_t l;
        char host[256];
        if (read_n(cfd, &l, 1) || read_n(cfd, (uint8_t *)host, l)) return -1;
        host[l] = 0;
        struct addrinfo hint = {.ai_family = AF_INET}, *res = NULL;
        if (getaddrinfo(host, NULL, &hint, &res) || !res) return -1;
        memcpy(ip, &((struct sockaddr_in *)res->ai_addr)->sin_addr, 4);
        ip_len = 4;
        freeaddrinfo(res);
    } else {
        return -1;
    }
    uint8_t pb[2];
    if (read_n(cfd, pb, 2)) return -1;
    uint16_t port = (uint16_t)(pb[0] << 8 | pb[1]);
    int one = 1;
    setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    int rc = mqvpn_client_stream_attach(g_client, cfd, ip, ip_len, port, MQVPN_STREAM_SOCKS5_REPLY);
    if (rc != MQVPN_OK) {
        printf("attach failed: %d\n", rc);
        uint8_t r[10] = {5, 1, 0, 1, 0, 0, 0, 0, 0, 0};
        send(cfd, r, sizeof(r), MSG_NOSIGNAL);
        return -1;
    }
    return 0;
}

int
main(int argc, char **argv)
{
    if (argc < 6) {
        fprintf(stderr, "usage: %s server-ip port key listen-port iface [iface...]\n", argv[0]);
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    mqvpn_config_t *cfg = mqvpn_config_new();
    mqvpn_config_set_server(cfg, argv[1], atoi(argv[2]));
    mqvpn_config_set_auth_key(cfg, argv[3]);
    mqvpn_config_set_insecure(cfg, 1);
    mqvpn_config_set_multipath(cfg, 1);
    mqvpn_config_set_scheduler(cfg, MQVPN_SCHED_WLB);
    mqvpn_config_set_hybrid_enabled(cfg, 1);
    mqvpn_config_set_log_level(cfg, getenv("DBG") ? MQVPN_LOG_DEBUG : MQVPN_LOG_INFO);

    mqvpn_client_callbacks_t cbs = MQVPN_CLIENT_CALLBACKS_INIT;
    cbs.tun_output = tun_out;
    cbs.tunnel_config_ready = cfg_ready;
    cbs.log = log_fn;
    mqvpn_client_t *c = mqvpn_client_new(cfg, &cbs, NULL);
    g_client = c;
    mqvpn_config_free(cfg);
    mqvpn_android_reactor_t *r = mqvpn_android_reactor_new();
    for (int i = 5; i < argc; i++) mqvpn_android_reactor_add_path(r, c, bound_socket(argv[i]), argv[i], 0, 0, 0);

    struct sockaddr_in sa = {.sin_family = AF_INET, .sin_port = htons(atoi(argv[2]))};
    inet_pton(AF_INET, argv[1], &sa.sin_addr);
    mqvpn_client_set_server_addr(c, (struct sockaddr *)&sa, sizeof(sa));
    mqvpn_client_connect(c);

    int lfd = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in la = {.sin_family = AF_INET, .sin_port = htons(atoi(argv[4]))};
    la.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(lfd, (struct sockaddr *)&la, sizeof(la)) || listen(lfd, 64)) { perror("listen"); return 2; }
    printf("socks5 on 127.0.0.1:%s\n", argv[4]);
    fflush(stdout);

    time_t last = 0;
    for (;;) {
        mqvpn_client_tick(c);
        if (g_ready) {
            struct pollfd p = {.fd = lfd, .events = POLLIN};
            while (poll(&p, 1, 0) == 1) {
                int cfd = accept(lfd, NULL, NULL);
                if (cfd < 0) break;
                if (socks_accept(cfd) != 0) close(cfd);
                mqvpn_client_tick(c);
            }
        }
        mqvpn_interest_t in = {.struct_size = sizeof(in)};
        mqvpn_client_get_interest(c, &in);
        int t = in.next_timer_ms;
        if (t < 0 || t > 20) t = 20;
        mqvpn_android_reactor_wait(r, c, t);
        if (time(NULL) != last && getenv("STATS")) {
            last = time(NULL);
            printf("flows=%d\n", mqvpn_client_stream_count(c));
            fflush(stdout);
        }
    }
}
