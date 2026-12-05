/* SPDX-License-Identifier: Apache-2.0 */
/* WireGuard gateway — see wg_gateway.h.
 *
 * NAT: endpoint-independent mapping per (protocol, peer address, port) onto
 * the tunnel address and a port from WG_NAT_LO..WG_NAT_LO+WG_NAT_N-1 (above
 * Linux/Android's ephemeral range 32768–60999, so the device's own sockets
 * never collide). ICMP echo uses its identifier as the port. A mapping lives
 * in nat[proto][port - WG_NAT_LO]; lookups probe WG_NAT_PROBE slots from a
 * hash of the inner key, so no separate index is needed and expired slots
 * are simply reused. */
#include "bind/wg_gateway.h"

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

#  define WG_NAT_LO      61000
#  define WG_NAT_N       4000 /* 61000..64999; 65000+ = SOCKS UDP (socks_udp.h) */
#  define WG_NAT_PROBE   64
#  define WG_TICK_US     1000000ULL
#  define T_UDP_US       (180ULL * 1000000)
#  define T_ICMP_US      (30ULL * 1000000)
#  define T_TCP_US       (7440ULL * 1000000)
#  define T_TCP_FIN_US   (10ULL * 1000000)
#  define WG_BUF         (65535 + 256)
#  define WG_RX_BATCH    64

enum { P_TCP, P_UDP, P_ICMP, P_N };

typedef struct {
    uint32_t ip;   /* peer address (network order), 0 = free */
    uint16_t port; /* peer's port / ICMP id (host order) */
    uint8_t peer;
    uint8_t closing; /* TCP FIN or RST seen */
    uint64_t last_us;
} nat_ent_t;

typedef struct {
    void *t;
    struct sockaddr_storage ep;
    socklen_t ep_len; /* 0 = not known yet */
    uint64_t rx, tx;
} wg_peer_t;

struct wg_gw {
    int fd;
    uint32_t net; /* host order, x.y.z.0 */
    int n;
    wg_peer_t peer[WG_GW_MAX_PEERS];
    uint64_t next_tick_us;
    uint64_t drops; /* downlink datagrams the socket refused (EAGAIN) */
    nat_ent_t nat[P_N][WG_NAT_N];
    uint8_t in[WG_BUF];
    uint8_t out[WG_BUF];
    uint8_t pkt[WG_BUF];
};

static int
proto_idx(uint8_t p)
{
    return p == 6 ? P_TCP : p == 17 ? P_UDP : p == 1 ? P_ICMP : -1;
}

static uint64_t
nat_timeout(int pi, const nat_ent_t *e)
{
    if (pi == P_UDP) return T_UDP_US;
    if (pi == P_ICMP) return T_ICMP_US;
    return e->closing ? T_TCP_FIN_US : T_TCP_US;
}

static int
nat_live(int pi, const nat_ent_t *e, uint64_t now)
{
    return e->ip && now - e->last_us < nat_timeout(pi, e);
}

static uint32_t
nat_hash(int pi, uint32_t ip, uint16_t port)
{
    uint32_t h = ip * 2654435761u ^ (uint32_t)port * 40503u ^ (uint32_t)pi * 97u;
    h ^= h >> 15;
    return h % WG_NAT_N;
}

/* mapped port for (pi, ip, port) from peer; 0 = table full */
static uint16_t
nat_out(wg_gw_t *g, int pi, uint32_t ip, uint16_t port, int peer, uint64_t now)
{
    uint32_t h = nat_hash(pi, ip, port);
    int free_i = -1, old_i = -1;
    uint64_t oldest = UINT64_MAX;
    for (int k = 0; k < WG_NAT_PROBE; k++) {
        int i = (int)((h + (uint32_t)k) % WG_NAT_N);
        nat_ent_t *e = &g->nat[pi][i];
        if (nat_live(pi, e, now)) {
            if (e->ip == ip && e->port == port && e->peer == peer) {
                e->last_us = now;
                return (uint16_t)(WG_NAT_LO + i);
            }
            if (e->last_us < oldest) {
                oldest = e->last_us;
                old_i = i;
            }
        } else if (free_i < 0) {
            free_i = i;
        }
    }
    int i = free_i >= 0 ? free_i : old_i; /* full: reuse the stalest of the probe */
    if (i < 0) return 0;
    nat_ent_t *e = &g->nat[pi][i];
    e->ip = ip;
    e->port = port;
    e->peer = (uint8_t)peer;
    e->closing = 0;
    e->last_us = now;
    return (uint16_t)(WG_NAT_LO + i);
}

static nat_ent_t *
nat_in(wg_gw_t *g, int pi, uint16_t mapped, uint64_t now)
{
    if (mapped < WG_NAT_LO || mapped >= WG_NAT_LO + WG_NAT_N) return NULL;
    nat_ent_t *e = &g->nat[pi][mapped - WG_NAT_LO];
    if (!nat_live(pi, e, now)) return NULL;
    e->last_us = now;
    return e;
}

/* RFC 1624 incremental checksum update */
static uint16_t
csum_fix(uint16_t sum, const void *oldp, const void *newp, size_t n)
{
    const uint8_t *o = oldp, *w = newp;
    uint32_t s = (uint16_t)~sum;
    for (size_t i = 0; i + 1 < n; i += 2) {
        s += (uint16_t)~((o[i] << 8) | o[i + 1]);
        s += (uint16_t)((w[i] << 8) | w[i + 1]);
    }
    while (s >> 16) s = (s & 0xffff) + (s >> 16);
    return (uint16_t)~s;
}

static uint16_t
rd16(const uint8_t *p)
{
    return (uint16_t)(p[0] << 8 | p[1]);
}

static void
wr16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)v;
}

static uint16_t
csum_full(const uint8_t *p, size_t n)
{
    uint32_t s = 0;
    for (size_t i = 0; i + 1 < n; i += 2) s += rd16(p + i);
    if (n & 1) s += (uint32_t)p[n - 1] << 8;
    while (s >> 16) s = (s & 0xffff) + (s >> 16);
    return (uint16_t)~s;
}

/* Replace the 4-byte address at ip+addr_off and the port at l4+port_off,
 * fixing the IP checksum and the L4 one (TCP/UDP pseudo header; ICMP has
 * none). l4len: bytes of L4 present (for the checksum offset check). */
static void
rewrite(uint8_t *ip, size_t addr_off, uint8_t *l4, size_t l4len, int pi, size_t port_off,
        const uint8_t new_addr[4], uint16_t new_port)
{
    uint8_t old_addr[4], old_port[2], np[2];
    memcpy(old_addr, ip + addr_off, 4);
    memcpy(old_port, l4 + port_off, 2);
    wr16(np, new_port);
    memcpy(ip + addr_off, new_addr, 4);
    wr16(ip + 10, csum_fix(rd16(ip + 10), old_addr, new_addr, 4));
    memcpy(l4 + port_off, np, 2);
    size_t co = pi == P_TCP ? 16 : pi == P_UDP ? 6 : 2;
    if (co + 2 > l4len) return;
    uint16_t c = rd16(l4 + co);
    if (pi == P_UDP && c == 0) return; /* no UDP checksum */
    if (pi != P_ICMP) c = csum_fix(c, old_addr, new_addr, 4);
    c = csum_fix(c, old_port, np, 2);
    if (pi == P_UDP && c == 0) c = 0xffff;
    wr16(l4 + co, c);
}

static void
send_to_peer(wg_gw_t *g, int k, const uint8_t *d, size_t n)
{
    wg_peer_t *p = &g->peer[k];
    if (!p->ep_len || !n) return;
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

/* ICMP echo request to the gateway address itself: answer it */
static void
echo_reply(wg_gw_t *g, int k, uint8_t *pkt, size_t len, size_t ihl)
{
    if (len < ihl + 8 || pkt[ihl] != 8) return;
    uint8_t tmp[4];
    memcpy(tmp, pkt + 12, 4);
    memcpy(pkt + 12, pkt + 16, 4);
    memcpy(pkt + 16, tmp, 4);
    pkt[8] = 64;
    wr16(pkt + 10, 0);
    wr16(pkt + 10, csum_full(pkt, ihl));
    pkt[ihl] = 0;
    wr16(pkt + ihl + 2, 0);
    wr16(pkt + ihl + 2, csum_full(pkt + ihl, len - ihl));
    to_peer(g, k, pkt, len);
}

/* decrypted IPv4 packet from peer k → NAT → tunnel */
static void
uplink(wg_gw_t *g, int k, uint8_t *pkt, size_t len, const uint8_t *tun_ip,
       wg_gw_inject_fn inject, void *ctx, uint64_t now)
{
    if (len < 20 || (pkt[0] >> 4) != 4) return;
    size_t ihl = (size_t)(pkt[0] & 0x0f) * 4;
    size_t tot = rd16(pkt + 2);
    if (ihl < 20 || tot < ihl || tot > len) return;
    len = tot;
    uint32_t src, dst;
    memcpy(&src, pkt + 12, 4);
    memcpy(&dst, pkt + 16, 4);
    if (ntohl(src) != g->net + 2 + (uint32_t)k) return; /* not this peer's address */
    if (ntohl(dst) == g->net + 1) {
        if (pkt[9] == 1) echo_reply(g, k, pkt, len, ihl);
        return;
    }
    if (!tun_ip) return;
    if ((rd16(pkt + 6) & 0x3fff) != 0) return; /* fragments: not NATed */
    int pi = proto_idx(pkt[9]);
    if (pi < 0) return;
    uint8_t *l4 = pkt + ihl;
    size_t l4len = len - ihl;
    size_t port_off;
    if (pi == P_ICMP) {
        if (l4len < 8 || l4[0] != 8) return; /* echo requests only */
        port_off = 4;
    } else {
        if (l4len < (pi == P_TCP ? 20u : 8u)) return;
        port_off = 0;
    }
    uint16_t port = rd16(l4 + port_off);
    uint16_t mapped = nat_out(g, pi, src, port, k, now);
    if (!mapped) return;
    if (pi == P_TCP && (l4[13] & 0x05)) /* FIN or RST */
        g->nat[pi][mapped - WG_NAT_LO].closing = 1;
    rewrite(pkt, 12, l4, l4len, pi, port_off, tun_ip, mapped);
    g->peer[k].rx += len;
    inject(ctx, pkt, len);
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
         socklen_t fl, const uint8_t *tun_ip, wg_gw_inject_fn inject, void *ctx, uint64_t now)
{
    wg_peer_t *p = &g->peer[k];
    int op = 0;
    size_t m = mqvpn_wgc_decap(p->t, d, n, g->pkt, sizeof(g->pkt), &op);
    if (op == OP_ERR) return 0;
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
        if (op == OP_V4) uplink(g, k, g->pkt, m, tun_ip, inject, ctx, now);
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
    g->net = ntohl(net_be) & 0xffffff00u;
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
    free(g);
}

int
wg_gw_fd(const wg_gw_t *g)
{
    return g ? g->fd : -1;
}

void
wg_gw_on_readable(wg_gw_t *g, const uint8_t *tun_ip, wg_gw_inject_fn inject, void *ctx,
                  uint64_t now_us)
{
    for (int b = 0; b < WG_RX_BATCH; b++) {
        struct sockaddr_storage from;
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(g->fd, g->in, sizeof(g->in), 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) return;
        int k = peer_of(g, g->in, (size_t)n);
        if (k >= 0) {
            try_peer(g, k, g->in, (size_t)n, &from, fl, tun_ip, inject, ctx, now_us);
            continue;
        }
        if (g->in[0] != 1) continue; /* only a handshake initiation names no index */
        /* the peer last seen at this address first, then the others */
        int first = -1;
        for (int i = 0; i < g->n; i++)
            if (same_ep(&g->peer[i], &from, fl)) first = i;
        if (first >= 0 &&
            try_peer(g, first, g->in, (size_t)n, &from, fl, tun_ip, inject, ctx, now_us))
            continue;
        for (int i = 0; i < g->n; i++)
            if (i != first &&
                try_peer(g, i, g->in, (size_t)n, &from, fl, tun_ip, inject, ctx, now_us))
                break;
    }
}

/* ICMP error for a NATed flow: the quoted packet carries our mapping */
static int
take_icmp_error(wg_gw_t *g, const uint8_t tun_ip[4], uint8_t *pkt, size_t len, size_t ihl,
                uint64_t now)
{
    uint8_t *icmp = pkt + ihl;
    size_t il = len - ihl;
    if (il < 8 + 20 + 8) return 0;
    uint8_t *q = icmp + 8; /* quoted IP header */
    size_t qihl = (size_t)(q[0] & 0x0f) * 4;
    if ((q[0] >> 4) != 4 || qihl < 20 || 8 + qihl + 8 > il) return 0;
    if (memcmp(q + 12, tun_ip, 4) != 0) return 0;
    int pi = proto_idx(q[9]);
    if (pi < 0) return 0;
    uint8_t *ql4 = q + qihl;
    size_t qport_off = pi == P_ICMP ? 4 : 0;
    nat_ent_t *e = nat_in(g, pi, rd16(ql4 + qport_off), now);
    if (!e) return 0;
    uint8_t peer_ip[4], old_ip[4], np[2], op_[2];
    memcpy(peer_ip, &e->ip, 4);
    /* quoted packet: its source back to the peer's address and port */
    memcpy(old_ip, q + 12, 4);
    memcpy(op_, ql4 + qport_off, 2);
    wr16(np, e->port);
    memcpy(q + 12, peer_ip, 4);
    wr16(q + 10, csum_fix(rd16(q + 10), old_ip, peer_ip, 4));
    memcpy(ql4 + qport_off, np, 2);
    if (pi == P_UDP && rd16(ql4 + 6) != 0) {
        uint16_t c = csum_fix(rd16(ql4 + 6), old_ip, peer_ip, 4);
        c = csum_fix(c, op_, np, 2);
        wr16(ql4 + 6, c ? c : 0xffff);
    } else if (pi == P_ICMP) {
        wr16(ql4 + 2, csum_fix(rd16(ql4 + 2), op_, np, 2));
    } /* TCP: its checksum is not among the 8 quoted bytes */
    memcpy(pkt + 16, peer_ip, 4);
    wr16(pkt + 10, 0);
    wr16(pkt + 10, csum_full(pkt, ihl));
    wr16(icmp + 2, 0);
    wr16(icmp + 2, csum_full(icmp, il));
    to_peer(g, e->peer, pkt, len);
    return 1;
}

int
wg_gw_take(wg_gw_t *g, const uint8_t tun_ip[4], const uint8_t *in, size_t len, uint64_t now_us)
{
    if (!g || !tun_ip || len < 28 || (in[0] >> 4) != 4) return 0;
    if (memcmp(in + 16, tun_ip, 4) != 0) return 0;
    size_t ihl = (size_t)(in[0] & 0x0f) * 4;
    if (ihl < 20 || len < ihl + 8) return 0;
    int pi = proto_idx(in[9]);
    if (pi < 0) return 0;
    const uint8_t *l4 = in + ihl;
    uint16_t mapped;
    size_t port_off;
    if (pi == P_ICMP) {
        if (l4[0] == 3 || l4[0] == 11) { /* unreachable / time exceeded */
            if (len > sizeof(g->pkt)) return 0;
            memcpy(g->pkt, in, len);
            return take_icmp_error(g, tun_ip, g->pkt, len, ihl, now_us);
        }
        if (l4[0] != 0) return 0; /* echo replies only */
        port_off = 4;
    } else {
        port_off = 2; /* destination port */
    }
    mapped = rd16(l4 + port_off);
    if (mapped < WG_NAT_LO) return 0;
    nat_ent_t *e = nat_in(g, pi, mapped, now_us);
    if (!e) return 0;
    if (len > sizeof(g->pkt)) return 1;
    memcpy(g->pkt, in, len);
    uint8_t *pkt = g->pkt;
    uint8_t peer_ip[4];
    memcpy(peer_ip, &e->ip, 4);
    if (pi == P_TCP && len >= ihl + 20 && (pkt[ihl + 13] & 0x05)) e->closing = 1;
    rewrite(pkt, 16, pkt + ihl, len - ihl, pi, port_off, peer_ip, e->port);
    to_peer(g, e->peer, pkt, len);
    return 1;
}

uint64_t
wg_gw_tick(wg_gw_t *g, uint64_t now_us)
{
    if (!g) return UINT64_MAX;
    if (now_us < g->next_tick_us) return g->next_tick_us;
    g->next_tick_us = now_us + WG_TICK_US;
    for (int k = 0; k < g->n; k++) {
        int op = 0;
        size_t n = mqvpn_wgc_tick(g->peer[k].t, g->out, sizeof(g->out), &op);
        if (op == OP_NET) send_to_peer(g, k, g->out, n);
    }
    return g->next_tick_us;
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
int wg_gw_fd(const wg_gw_t *g) { (void)g; return -1; }
void
wg_gw_on_readable(wg_gw_t *g, const uint8_t *tun_ip, wg_gw_inject_fn inject, void *ctx,
                  uint64_t now_us)
{
    (void)g; (void)tun_ip; (void)inject; (void)ctx; (void)now_us;
}
int
wg_gw_take(wg_gw_t *g, const uint8_t tun_ip[4], const uint8_t *pkt, size_t len, uint64_t now_us)
{
    (void)g; (void)tun_ip; (void)pkt; (void)len; (void)now_us;
    return 0;
}
uint64_t wg_gw_tick(wg_gw_t *g, uint64_t now_us) { (void)g; (void)now_us; return UINT64_MAX; }
int wg_gw_public_key(const uint8_t priv[32], uint8_t pub[32]) { (void)priv; (void)pub; return -1; }
int
wg_gw_peer_info(const wg_gw_t *g, int i, int64_t *a, uint64_t *rx, uint64_t *tx)
{
    (void)g; (void)i; (void)a; (void)rx; (void)tx;
    return -1;
}
#endif
