/* SPDX-License-Identifier: Apache-2.0 */
/* NAT for the WireGuard gateway — see nat_gw.h.
 *
 * A mapping lives in nat[family][proto][port - NAT_GW_LO]; lookups probe
 * NAT_PROBE slots from a hash of the inner key, so no separate index is
 * needed and expired slots are simply reused. */
#include "nat_gw.h"

#include <stdlib.h>
#include <string.h>

#define NAT_PROBE    64
#define T_UDP_US     (180ULL * 1000000)
#define T_ICMP_US    (30ULL * 1000000)
#define T_TCP_US     (7440ULL * 1000000)
#define T_TCP_FIN_US (10ULL * 1000000)

enum { P_TCP, P_UDP, P_ICMP, P_N };
enum { F4, F6, F_N };

typedef struct {
    uint8_t ip[16]; /* device address (4 bytes used for IPv4) */
    uint16_t port;  /* device port / ICMP id, host order */
    uint8_t peer;
    uint8_t used;
    uint8_t closing; /* TCP FIN or RST seen */
    uint64_t last_us;
} nat_ent_t;

struct nat_gw {
    uint32_t net4;
    uint8_t pre6[8];
    nat_ent_t nat[F_N][P_N][NAT_GW_N];
};

static uint16_t rd16(const uint8_t *p) { return (uint16_t)(p[0] << 8 | p[1]); }

static void
wr16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)v;
}

static uint32_t
sum16(const uint8_t *p, size_t n, uint32_t s)
{
    for (size_t i = 0; i + 1 < n; i += 2) s += rd16(p + i);
    if (n & 1) s += (uint32_t)p[n - 1] << 8;
    return s;
}

static uint16_t
fold(uint32_t s)
{
    while (s >> 16) s = (s & 0xffff) + (s >> 16);
    return (uint16_t)~s;
}

/* RFC 1624 incremental checksum update */
static uint16_t
csum_fix(uint16_t sum, const uint8_t *o, const uint8_t *w, size_t n)
{
    uint32_t s = (uint16_t)~sum;
    for (size_t i = 0; i + 1 < n; i += 2) {
        s += (uint16_t)~((o[i] << 8) | o[i + 1]);
        s += (uint16_t)((w[i] << 8) | w[i + 1]);
    }
    while (s >> 16) s = (s & 0xffff) + (s >> 16);
    return (uint16_t)~s;
}

static int
proto_idx(uint8_t p)
{
    return p == 6 ? P_TCP : p == 17 ? P_UDP : (p == 1 || p == 58) ? P_ICMP : -1;
}

static uint64_t
timeout(int pi, const nat_ent_t *e)
{
    if (pi == P_UDP) return T_UDP_US;
    if (pi == P_ICMP) return T_ICMP_US;
    return e->closing ? T_TCP_FIN_US : T_TCP_US;
}

static int
live(int pi, const nat_ent_t *e, uint64_t now)
{
    return e->used && now - e->last_us < timeout(pi, e);
}

static uint32_t
key_hash(int f, int pi, const uint8_t *ip, size_t al, uint16_t port)
{
    uint32_t h = 2166136261u ^ (uint32_t)(f * 7 + pi);
    for (size_t i = 0; i < al; i++) h = (h ^ ip[i]) * 16777619u;
    h = (h ^ port) * 16777619u;
    h ^= h >> 15;
    return h % NAT_GW_N;
}

/* mapped port for the key; 0 = no slot */
static uint16_t
map_out(nat_gw_t *n, int f, int pi, const uint8_t *ip, uint16_t port, int peer, uint64_t now)
{
    size_t al = f == F6 ? 16 : 4;
    uint32_t h = key_hash(f, pi, ip, al, port);
    int free_i = -1, old_i = -1;
    uint64_t oldest = UINT64_MAX;
    for (int k = 0; k < NAT_PROBE; k++) {
        int i = (int)((h + (uint32_t)k) % NAT_GW_N);
        nat_ent_t *e = &n->nat[f][pi][i];
        if (live(pi, e, now)) {
            if (e->port == port && e->peer == peer && memcmp(e->ip, ip, al) == 0) {
                e->last_us = now;
                return (uint16_t)(NAT_GW_LO + i);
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
    nat_ent_t *e = &n->nat[f][pi][i];
    memset(e, 0, sizeof(*e));
    memcpy(e->ip, ip, al);
    e->port = port;
    e->peer = (uint8_t)peer;
    e->used = 1;
    e->last_us = now;
    return (uint16_t)(NAT_GW_LO + i);
}

static nat_ent_t *
map_in(nat_gw_t *n, int f, int pi, uint16_t mapped, uint64_t now)
{
    if (mapped < NAT_GW_LO || mapped >= NAT_GW_LO + NAT_GW_N) return NULL;
    nat_ent_t *e = &n->nat[f][pi][mapped - NAT_GW_LO];
    if (!live(pi, e, now)) return NULL;
    e->last_us = now;
    return e;
}

nat_gw_t *
nat_gw_new(uint32_t net4, const uint8_t prefix6[8])
{
    nat_gw_t *n = calloc(1, sizeof(*n));
    if (!n) return NULL;
    n->net4 = net4 & 0xffffff00u;
    if (prefix6) memcpy(n->pre6, prefix6, 8);
    return n;
}

void
nat_gw_free(nat_gw_t *n)
{
    free(n);
}

/* device / gateway address of the family */
static void
addr_of(const nat_gw_t *n, int f, int host, uint8_t out[16])
{
    if (f == F4) {
        uint32_t a = n->net4 + (uint32_t)host;
        out[0] = (uint8_t)(a >> 24);
        out[1] = (uint8_t)(a >> 16);
        out[2] = (uint8_t)(a >> 8);
        out[3] = (uint8_t)a;
    } else {
        memcpy(out, n->pre6, 8);
        memset(out + 8, 0, 8);
        out[14] = (uint8_t)(host >> 8);
        out[15] = (uint8_t)host;
    }
}

/* Rewrite one address (at ip+addr_off) and one port (at l4+port_off) with
 * checksum fixes: IPv4 header; TCP/UDP pseudo header; ICMPv6 pseudo header
 * (ICMPv4 has none). */
static void
rewrite(int f, uint8_t *ip, size_t addr_off, uint8_t *l4, size_t l4len, int pi, size_t port_off,
        const uint8_t *new_addr, uint16_t new_port)
{
    size_t al = f == F6 ? 16 : 4;
    uint8_t old_addr[16], old_port[2], np[2];
    memcpy(old_addr, ip + addr_off, al);
    memcpy(old_port, l4 + port_off, 2);
    wr16(np, new_port);
    memcpy(ip + addr_off, new_addr, al);
    if (f == F4) wr16(ip + 10, csum_fix(rd16(ip + 10), old_addr, new_addr, 4));
    memcpy(l4 + port_off, np, 2);
    size_t co = pi == P_TCP ? 16 : pi == P_UDP ? 6 : 2;
    if (co + 2 > l4len) return;
    uint16_t c = rd16(l4 + co);
    if (f == F4 && pi == P_UDP && c == 0) return; /* IPv4 UDP without checksum */
    if (pi != P_ICMP || f == F6) c = csum_fix(c, old_addr, new_addr, al);
    c = csum_fix(c, old_port, np, 2);
    if (pi == P_UDP && c == 0) c = 0xffff;
    wr16(l4 + co, c);
}

/* L4 offset/length of an IP packet; fills f, proto. -1 = not handled
 * (IPv6 extension headers, IPv4 options are fine). */
static int
parse(const uint8_t *pkt, size_t len, int *f, uint8_t *proto, size_t *l4off, size_t *iplen)
{
    if (len < 20) return -1;
    if ((pkt[0] >> 4) == 4) {
        size_t ihl = (size_t)(pkt[0] & 0x0f) * 4, tot = rd16(pkt + 2);
        if (ihl < 20 || tot < ihl || tot > len) return -1;
        *f = F4;
        *proto = pkt[9];
        *l4off = ihl;
        *iplen = tot;
        return (rd16(pkt + 6) & 0x3fff) ? -1 : 0; /* fragments: not NATed */
    }
    if ((pkt[0] >> 4) == 6 && len >= 40) {
        size_t tot = 40 + (size_t)rd16(pkt + 4);
        if (tot > len) return -1;
        *f = F6;
        *proto = pkt[6];
        *l4off = 40;
        *iplen = tot;
        return 0;
    }
    return -1;
}

static int
is_echo_req(int f, uint8_t t) { return f == F4 ? t == 8 : t == 128; }
static int
is_echo_rep(int f, uint8_t t) { return f == F4 ? t == 0 : t == 129; }
static int
is_icmp_err(int f, uint8_t t) { return f == F4 ? (t == 3 || t == 11) : (t >= 1 && t <= 4); }

/* full ICMP(v6) checksum, after the addresses are final */
static void
icmp_csum(int f, uint8_t *pkt, size_t l4off, size_t iplen)
{
    uint8_t *icmp = pkt + l4off;
    size_t il = iplen - l4off;
    wr16(icmp + 2, 0);
    uint32_t s = 0;
    if (f == F6) s = sum16(pkt + 8, 32, 0) + 58 + (uint32_t)il;
    wr16(icmp + 2, fold(sum16(icmp, il, s)));
}

int
nat_gw_out(nat_gw_t *n, int peer, uint8_t *pkt, size_t *len, const uint8_t *tun4,
           const uint8_t *tun6, uint64_t now)
{
    int f;
    uint8_t proto;
    size_t l4off, iplen;
    if (!n || parse(pkt, *len, &f, &proto, &l4off, &iplen) != 0) return NAT_DROP;
    *len = iplen;
    size_t al = f == F6 ? 16 : 4, src_off = f == F6 ? 8 : 12, dst_off = f == F6 ? 24 : 16;
    uint8_t want[16], gw[16];
    addr_of(n, f, 2 + peer, want);
    addr_of(n, f, 1, gw);
    if (memcmp(pkt + src_off, want, al) != 0) return NAT_DROP; /* not this device's address */
    int pi = proto_idx(proto);
    uint8_t *l4 = pkt + l4off;
    size_t l4len = iplen - l4off;
    if (memcmp(pkt + dst_off, gw, al) == 0) {
        if (f == F4 && proto == 17 && l4len == 8 + sizeof(NAT_GW_STATS_ASK) - 1 &&
            rd16(l4 + 2) == NAT_GW_STATS_PORT &&
            memcmp(l4 + 8, NAT_GW_STATS_ASK, sizeof(NAT_GW_STATS_ASK) - 1) == 0)
            return NAT_STATS;
        /* ping to the gateway itself: answer here */
        if (pi != P_ICMP || l4len < 8 || !is_echo_req(f, l4[0])) return NAT_DROP;
        memcpy(pkt + dst_off, want, al);
        memcpy(pkt + src_off, gw, al);
        l4[0] = f == F4 ? 0 : 129;
        if (f == F4) {
            pkt[8] = 64;
            wr16(pkt + 10, 0);
            wr16(pkt + 10, fold(sum16(pkt, l4off, 0)));
        } else {
            pkt[7] = 64;
        }
        icmp_csum(f, pkt, l4off, iplen);
        return NAT_TO_PEER;
    }
    const uint8_t *tun = f == F6 ? tun6 : tun4;
    if (!tun || pi < 0) return NAT_DROP;
    if ((f == F4 && proto == 58) || (f == F6 && proto == 1)) return NAT_DROP;
    size_t port_off;
    if (pi == P_ICMP) {
        if (l4len < 8 || !is_echo_req(f, l4[0])) return NAT_DROP; /* echo requests only */
        port_off = 4;
    } else {
        if (l4len < (pi == P_TCP ? 20u : 8u)) return NAT_DROP;
        port_off = 0;
    }
    uint16_t mapped = map_out(n, f, pi, pkt + src_off, rd16(l4 + port_off), peer, now);
    if (!mapped) return NAT_DROP;
    if (pi == P_TCP && (l4[13] & 0x05)) n->nat[f][pi][mapped - NAT_GW_LO].closing = 1;
    rewrite(f, pkt, src_off, l4, l4len, pi, port_off, tun, mapped);
    return NAT_TO_TUNNEL;
}

size_t
nat_gw_stats_reply(uint8_t *pkt, const char *text, size_t len)
{
    size_t l4off = (size_t)(pkt[0] & 0x0f) * 4, ulen = 8 + len, iplen = l4off + ulen;
    uint8_t *l4 = pkt + l4off, t[4];
    memcpy(t, pkt + 12, 4);
    memcpy(pkt + 12, pkt + 16, 4);
    memcpy(pkt + 16, t, 4);
    memcpy(t, l4, 2);
    memcpy(l4, l4 + 2, 2);
    memcpy(l4 + 2, t, 2);
    memcpy(l4 + 8, text, len);
    wr16(l4 + 4, (uint16_t)ulen);
    wr16(l4 + 6, 0);
    uint16_t c = fold(sum16(l4, ulen, sum16(pkt + 12, 8, 0) + 17 + (uint32_t)ulen));
    wr16(l4 + 6, c ? c : 0xffff);
    wr16(pkt + 2, (uint16_t)iplen);
    pkt[8] = 64;
    wr16(pkt + 10, 0);
    wr16(pkt + 10, fold(sum16(pkt, l4off, 0)));
    return iplen;
}

/* ICMP error about a mapped flow: the quoted packet carries our mapping */
static int
in_icmp_err(nat_gw_t *n, int f, uint8_t *pkt, size_t l4off, size_t iplen, const uint8_t *tun,
            uint64_t now)
{
    size_t al = f == F6 ? 16 : 4, qh = f == F6 ? 40 : 20;
    uint8_t *icmp = pkt + l4off;
    size_t il = iplen - l4off;
    if (il < 8 + qh + 8) return -1;
    uint8_t *q = icmp + 8;
    uint8_t qproto;
    size_t qsrc;
    if (f == F4) {
        qh = (size_t)(q[0] & 0x0f) * 4;
        if ((q[0] >> 4) != 4 || qh < 20 || 8 + qh + 8 > il) return -1;
        qproto = q[9];
        qsrc = 12;
    } else {
        if ((q[0] >> 4) != 6) return -1;
        qproto = q[6];
        qsrc = 8;
    }
    if (memcmp(q + qsrc, tun, al) != 0) return -1;
    int pi = proto_idx(qproto);
    if (pi < 0) return -1;
    uint8_t *ql4 = q + qh;
    size_t qport_off = pi == P_ICMP ? 4 : 0;
    nat_ent_t *e = map_in(n, f, pi, rd16(ql4 + qport_off), now);
    if (!e) return -1;
    uint8_t np[2], op[2];
    memcpy(op, ql4 + qport_off, 2);
    wr16(np, e->port);
    if (f == F4) wr16(q + 10, csum_fix(rd16(q + 10), q + qsrc, e->ip, 4));
    uint8_t old[16];
    memcpy(old, q + qsrc, al);
    memcpy(q + qsrc, e->ip, al);
    memcpy(ql4 + qport_off, np, 2);
    if (pi == P_UDP && rd16(ql4 + 6) != 0) {
        uint16_t c = csum_fix(rd16(ql4 + 6), old, e->ip, al);
        c = csum_fix(c, op, np, 2);
        wr16(ql4 + 6, c ? c : 0xffff);
    } else if (pi == P_ICMP) {
        uint16_t c = rd16(ql4 + 2);
        if (f == F6) c = csum_fix(c, old, e->ip, 16);
        wr16(ql4 + 2, csum_fix(c, op, np, 2));
    } /* TCP: its checksum is not among the 8 quoted bytes */
    /* outer destination → device, then the whole ICMP checksum */
    memcpy(pkt + (f == F6 ? 24 : 16), e->ip, al);
    if (f == F4) {
        wr16(pkt + 10, 0);
        wr16(pkt + 10, fold(sum16(pkt, l4off, 0)));
    }
    icmp_csum(f, pkt, l4off, iplen);
    return e->peer;
}

int
nat_gw_in(nat_gw_t *n, uint8_t *pkt, size_t len, const uint8_t *tun4, const uint8_t *tun6,
          uint64_t now)
{
    int f;
    uint8_t proto;
    size_t l4off, iplen;
    if (!n || parse(pkt, len, &f, &proto, &l4off, &iplen) != 0) return -1;
    const uint8_t *tun = f == F6 ? tun6 : tun4;
    size_t al = f == F6 ? 16 : 4, dst_off = f == F6 ? 24 : 16;
    if (!tun || memcmp(pkt + dst_off, tun, al) != 0) return -1;
    int pi = proto_idx(proto);
    if (pi < 0 || (f == F4 && proto == 58) || (f == F6 && proto == 1)) return -1;
    uint8_t *l4 = pkt + l4off;
    size_t l4len = iplen - l4off;
    if (l4len < 8) return -1;
    size_t port_off;
    if (pi == P_ICMP) {
        if (is_icmp_err(f, l4[0])) return in_icmp_err(n, f, pkt, l4off, iplen, tun, now);
        if (!is_echo_rep(f, l4[0])) return -1;
        port_off = 4;
    } else {
        port_off = 2; /* destination port */
    }
    nat_ent_t *e = map_in(n, f, pi, rd16(l4 + port_off), now);
    if (!e) return -1;
    if (pi == P_TCP && l4len >= 20 && (l4[13] & 0x05)) e->closing = 1;
    rewrite(f, pkt, dst_off, l4, l4len, pi, port_off, e->ip, e->port);
    return e->peer;
}
