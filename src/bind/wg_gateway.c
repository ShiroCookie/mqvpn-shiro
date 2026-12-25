/* SPDX-License-Identifier: Apache-2.0 */
/* WireGuard gateway — see wg_gateway.h. Crypto: wg/ (boringtun); NAT:
 * nat_gw.c (IPv4 + IPv6, pure packet code). */
#include "bind/wg_gateway.h"
#include "bind/nat_gw.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>

#ifdef MQVPN_WITH_WG
#  include <fcntl.h>
#  include <netinet/in.h>
#  include <sys/socket.h>
#  include <unistd.h>

#  include "log.h"

/* wg/src/lib.rs */
void mqvpn_wgc_public_key(const uint8_t *priv, uint8_t *pub_out);
void *mqvpn_wgc_new(const uint8_t *priv, const uint8_t *peer_pub, const uint8_t *psk,
                    uint16_t keepalive_s, uint32_t index);
void mqvpn_wgc_free(void *t);
size_t mqvpn_wgc_encap(void *t, const uint8_t *src, size_t len, uint8_t *dst, size_t cap,
                       int *op);
size_t mqvpn_wgc_decap(void *t, const uint8_t *src, size_t len, uint8_t *dst, size_t cap,
                       int *op);
size_t mqvpn_wgc_tick(void *t, uint8_t *dst, size_t cap, int *op);
int64_t mqvpn_wgc_handshake_age_s(const void *t);

enum { OP_DONE = 0, OP_NET = 1, OP_ERR = 2, OP_V4 = 4, OP_V6 = 6 };

#  define WG_TICK_US     1000000ULL
/* Timers run only this long after the last packet: past boringtun's passive
 * keepalive (10 s) and "no answer" handshake (15 s). A handshake it retries
 * sends packets itself, so it is followed to its end. */
#  define WG_ACTIVE_US   (20 * WG_TICK_US)
/* then once more, past the 540 s after which old keys are wiped */
#  define WG_WIPE_US     (600 * WG_TICK_US)
#  define WG_BUF         (65535 + 256)
#  define WG_RX_BATCH    64

typedef struct {
    void *t;
    struct sockaddr_storage ep;
    socklen_t ep_len; /* 0 = not known yet */
    uint64_t rx, tx;
} wg_peer_t;

struct wg_gw {
    int fd;
    int n;
    wg_peer_t peer[WG_GW_MAX_PEERS];
    uint64_t now_us;       /* time of the current call */
    uint64_t last_tick_us; /* timers last ran */
    uint64_t active_us;    /* last packet from or to a peer; 0 = none since the wipe */
    uint64_t drops; /* downlink datagrams the socket refused (EAGAIN) */
    nat_gw_t *nat;
    wg_gw_stats_fn stats;
    void *stats_ctx;
    uint8_t in[WG_BUF];
    uint8_t out[WG_BUF];
    uint8_t pkt[WG_BUF];
};

static void
send_to_peer(wg_gw_t *g, int k, const uint8_t *d, size_t n)
{
    wg_peer_t *p = &g->peer[k];
    if (!p->ep_len || !n) return;
    g->active_us = g->now_us;
    if (sendto(g->fd, d, n, 0, (const struct sockaddr *)&p->ep, p->ep_len) < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) g->drops++;
        else LOG_DBG("wg gateway: sendto peer %d: %s", k, strerror(errno));
    }
}

/* IP packet → peer k */
static void
to_peer(wg_gw_t *g, int k, const uint8_t *pkt, size_t len)
{
    int op = 0;
    size_t n = mqvpn_wgc_encap(g->peer[k].t, pkt, len, g->out, sizeof(g->out), &op);
    if (op == OP_NET) {
        send_to_peer(g, k, g->out, n);
        g->peer[k].tx += len;
    }
}

/* decrypted IP packet from peer k → NAT → tunnel (or answered here) */
static void
uplink(wg_gw_t *g, int k, uint8_t *pkt, size_t len, const uint8_t *tun_ip,
       const uint8_t *tun_ip6, wg_gw_inject_fn inject, void *ctx, uint64_t now)
{
    switch (nat_gw_out(g->nat, k, pkt, &len, tun_ip, tun_ip6, now)) {
    case NAT_TO_TUNNEL:
        g->peer[k].rx += len;
        inject(ctx, pkt, len);
        break;
    case NAT_TO_PEER:
        to_peer(g, k, pkt, len);
        break;
    case NAT_STATS:
        if (g->stats) {
            char text[NAT_GW_STATS_MAX];
            size_t n = g->stats(g->stats_ctx, text, sizeof(text));
            to_peer(g, k, pkt, nat_gw_stats_reply(pkt, text, n));
        }
        break;
    default:
        break;
    }
}

/* index the peer encoded in a type 2/3/4 message (receiver index), -1 = none */
static int
peer_of(const wg_gw_t *g, const uint8_t *d, size_t n)
{
    if (n < 8) return -1;
    uint32_t type = d[0];
    if (type < 2 || type > 4) return -1;
    uint32_t idx = (uint32_t)d[4] | (uint32_t)d[5] << 8 | (uint32_t)d[6] << 16 |
                   (uint32_t)d[7] << 24;
    int k = (int)(idx >> 8) - 1; /* mqvpn_wgc_new index = k + 1 */
    return k >= 0 && k < g->n ? k : -1;
}

static int
same_ep(const wg_peer_t *p, const struct sockaddr_storage *a, socklen_t l)
{
    return p->ep_len == l && memcmp(&p->ep, a, l) == 0;
}

/* run one datagram through peer k; 1 if it was this peer's */
static int
try_peer(wg_gw_t *g, int k, const uint8_t *d, size_t n, const struct sockaddr_storage *from,
         socklen_t fl, const uint8_t *tun_ip, const uint8_t *tun_ip6, wg_gw_inject_fn inject,
         void *ctx, uint64_t now)
{
    wg_peer_t *p = &g->peer[k];
    int op = 0;
    size_t m = mqvpn_wgc_decap(p->t, d, n, g->pkt, sizeof(g->pkt), &op);
    if (op == OP_ERR) return 0;
    g->active_us = now;
    /* authenticated: the peer is (now) at this address (roaming) */
    if (!same_ep(p, from, fl)) {
        memcpy(&p->ep, from, fl);
        p->ep_len = fl;
    }
    for (int guard = 0; guard < 64; guard++) {
        if (op == OP_NET) {
            send_to_peer(g, k, g->pkt, m);
            /* drain packets queued behind the handshake */
            m = mqvpn_wgc_decap(p->t, NULL, 0, g->pkt, sizeof(g->pkt), &op);
            continue;
        }
        if (op == OP_V4 || op == OP_V6) uplink(g, k, g->pkt, m, tun_ip, tun_ip6, inject, ctx, now);
        break;
    }
    return 1;
}

wg_gw_t *
wg_gw_new(int fd, const uint8_t priv[32], const uint8_t (*pubs)[32], const uint8_t (*psks)[32],
          int n, uint32_t net_be)
{
    if (fd < 0 || !priv || !pubs || n < 1 || n > WG_GW_MAX_PEERS) return NULL;
    wg_gw_t *g = calloc(1, sizeof(*g));
    if (!g) return NULL;
    g->fd = fd;
    static const uint8_t pre6[8] = {0x20, 0x01, 0x0d, 0xb8, 0x00, 0x66, 0x00, 0x66};
    g->nat = nat_gw_new(ntohl(net_be), pre6);
    if (!g->nat) {
        free(g);
        return NULL;
    }
    /* downlink comes in bursts (a whole lwIP/xquic round at once): a small
     * send buffer drops them on EAGAIN */
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    int buf = 4 << 20;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf, sizeof(buf));
    g->n = n;
    for (int k = 0; k < n; k++) {
        g->peer[k].t = mqvpn_wgc_new(priv, pubs[k], psks ? psks[k] : NULL, 0, (uint32_t)k + 1);
        if (!g->peer[k].t) {
            wg_gw_free(g);
            return NULL;
        }
    }
    return g;
}

void
wg_gw_free(wg_gw_t *g)
{
    if (!g) return;
    for (int k = 0; k < g->n; k++)
        if (g->peer[k].t) mqvpn_wgc_free(g->peer[k].t);
    if (g->fd >= 0) close(g->fd);
    nat_gw_free(g->nat);
    free(g);
}

void
wg_gw_set_stats(wg_gw_t *g, wg_gw_stats_fn fn, void *ctx)
{
    g->stats = fn;
    g->stats_ctx = ctx;
}

int
wg_gw_fd(const wg_gw_t *g)
{
    return g ? g->fd : -1;
}

static void
run_timers(wg_gw_t *g, uint64_t now_us)
{
    g->now_us = g->last_tick_us = now_us;
    for (int k = 0; k < g->n; k++) {
        int op = 0;
        size_t n = mqvpn_wgc_tick(g->peer[k].t, g->out, sizeof(g->out), &op);
        if (op == OP_NET) send_to_peer(g, k, g->out, n);
    }
}

/* Before a packet: boringtun knows the time only from its timer call, and
 * after a pause must drop expired sessions first. */
static void
catch_up(wg_gw_t *g, uint64_t now_us)
{
    g->now_us = now_us;
    if (now_us >= g->last_tick_us + WG_TICK_US) run_timers(g, now_us);
}

void
wg_gw_on_readable(wg_gw_t *g, const uint8_t *tun_ip, const uint8_t *tun_ip6,
                  wg_gw_inject_fn inject, void *ctx, uint64_t now_us)
{
    catch_up(g, now_us);
    for (int b = 0; b < WG_RX_BATCH; b++) {
        struct sockaddr_storage from;
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(g->fd, g->in, sizeof(g->in), 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) return;
        int k = peer_of(g, g->in, (size_t)n);
        if (k >= 0) {
            try_peer(g, k, g->in, (size_t)n, &from, fl, tun_ip, tun_ip6, inject, ctx, now_us);
            continue;
        }
        if (g->in[0] != 1) continue; /* only a handshake initiation names no index */
        /* the peer last seen at this address first, then the others */
        int first = -1;
        for (int i = 0; i < g->n; i++)
            if (same_ep(&g->peer[i], &from, fl)) first = i;
        if (first >= 0 &&
            try_peer(g, first, g->in, (size_t)n, &from, fl, tun_ip, tun_ip6, inject, ctx, now_us))
            continue;
        for (int i = 0; i < g->n; i++)
            if (i != first &&
                try_peer(g, i, g->in, (size_t)n, &from, fl, tun_ip, tun_ip6, inject, ctx, now_us))
                break;
    }
}

int
wg_gw_take(wg_gw_t *g, const uint8_t *tun_ip, const uint8_t *tun_ip6, const uint8_t *in, size_t len,
           uint64_t now_us)
{
    if (!g || len < 28 || len > sizeof(g->pkt)) return 0;
    /* cheap pre-check before the copy: our tunnel address as destination */
    if ((in[0] >> 4) == 4) {
        if (!tun_ip || memcmp(in + 16, tun_ip, 4) != 0) return 0;
    } else if ((in[0] >> 4) == 6) {
        if (!tun_ip6 || len < 48 || memcmp(in + 24, tun_ip6, 16) != 0) return 0;
    } else {
        return 0;
    }
    memcpy(g->pkt, in, len);
    int k = nat_gw_in(g->nat, g->pkt, len, tun_ip, tun_ip6, now_us);
    if (k < 0 || k >= g->n) return 0;
    catch_up(g, now_us);
    to_peer(g, k, g->pkt, len);
    return 1;
}

uint64_t
wg_gw_tick(wg_gw_t *g, uint64_t now_us)
{
    if (now_us < wg_gw_next_tick(g)) return wg_gw_next_tick(g);
    run_timers(g, now_us);
    if (now_us >= g->active_us + WG_WIPE_US) g->active_us = 0;
    return wg_gw_next_tick(g);
}

uint64_t
wg_gw_next_tick(const wg_gw_t *g)
{
    if (!g || !g->active_us) return UINT64_MAX;
    uint64_t next = g->last_tick_us + WG_TICK_US;
    return next < g->active_us + WG_ACTIVE_US ? next : g->active_us + WG_WIPE_US;
}

int
wg_gw_public_key(const uint8_t priv[32], uint8_t pub[32])
{
    mqvpn_wgc_public_key(priv, pub);
    return 0;
}

int
wg_gw_peer_info(const wg_gw_t *g, int i, int64_t *age, uint64_t *rx, uint64_t *tx)
{
    if (!g || i < 0 || i >= g->n) return -1;
    if (age) *age = mqvpn_wgc_handshake_age_s(g->peer[i].t);
    if (rx) *rx = g->peer[i].rx;
    if (tx) *tx = g->peer[i].tx;
    return 0;
}

#else /* !MQVPN_WITH_WG: built without wg/ — every call fails or does nothing */

wg_gw_t *
wg_gw_new(int fd, const uint8_t priv[32], const uint8_t (*pubs)[32], const uint8_t (*psks)[32],
          int n, uint32_t net_be)
{
    (void)fd; (void)priv; (void)pubs; (void)psks; (void)n; (void)net_be;
    return NULL;
}
void wg_gw_free(wg_gw_t *g) { (void)g; }
void wg_gw_set_stats(wg_gw_t *g, wg_gw_stats_fn fn, void *ctx) { (void)g; (void)fn; (void)ctx; }
int wg_gw_fd(const wg_gw_t *g) { (void)g; return -1; }
void
wg_gw_on_readable(wg_gw_t *g, const uint8_t *tun_ip, const uint8_t *tun_ip6,
                  wg_gw_inject_fn inject, void *ctx, uint64_t now_us)
{
    (void)g; (void)tun_ip; (void)tun_ip6; (void)inject; (void)ctx; (void)now_us;
}
int
wg_gw_take(wg_gw_t *g, const uint8_t *tun_ip, const uint8_t *tun_ip6, const uint8_t *pkt,
           size_t len, uint64_t now_us)
{
    (void)g; (void)tun_ip; (void)tun_ip6; (void)pkt; (void)len; (void)now_us;
    return 0;
}
uint64_t wg_gw_tick(wg_gw_t *g, uint64_t now_us) { (void)g; (void)now_us; return UINT64_MAX; }
uint64_t wg_gw_next_tick(const wg_gw_t *g) { (void)g; return UINT64_MAX; }
int wg_gw_public_key(const uint8_t priv[32], uint8_t pub[32]) { (void)priv; (void)pub; return -1; }
int
wg_gw_peer_info(const wg_gw_t *g, int i, int64_t *a, uint64_t *rx, uint64_t *tx)
{
    (void)g; (void)i; (void)a; (void)rx; (void)tx;
    return -1;
}
#endif
