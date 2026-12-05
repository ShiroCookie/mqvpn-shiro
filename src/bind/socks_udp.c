/* SPDX-License-Identifier: Apache-2.0 */
/* SOCKS5 UDP ASSOCIATE relay in C — see socks_udp.h. */
#include "socks_udp.h"

#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define SU_BATCH 64
#define SU_BUF   (65535 + 64)

typedef struct {
    int fd; /* -1 = free */
    uint8_t client_ip[4];
    uint16_t client_port; /* host order, 0 = not seen yet */
    uint16_t block_port;
} su_assoc_t;

struct socks_udp {
    su_assoc_t a[SOCKS_UDP_MAX];
    int n;
    uint8_t in[SU_BUF];
    uint8_t pkt[SU_BUF];
};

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

socks_udp_t *
socks_udp_new(void)
{
    socks_udp_t *s = calloc(1, sizeof(*s));
    if (!s) return NULL;
    for (int i = 0; i < SOCKS_UDP_MAX; i++) s->a[i].fd = -1;
    return s;
}

void
socks_udp_free(socks_udp_t *s)
{
    if (!s) return;
    for (int i = 0; i < SOCKS_UDP_MAX; i++)
        if (s->a[i].fd >= 0) close(s->a[i].fd);
    free(s);
}

int
socks_udp_add(socks_udp_t *s, int fd, const uint8_t client_ip[4], uint16_t block_port)
{
    if (!s || fd < 0 || !client_ip) return -1;
    for (int i = 0; i < SOCKS_UDP_MAX; i++) {
        su_assoc_t *a = &s->a[i];
        if (a->fd >= 0) continue;
        int fl = fcntl(fd, F_GETFL, 0);
        if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
        int buf = 1 << 20;
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf, sizeof(buf));
        a->fd = fd;
        memcpy(a->client_ip, client_ip, 4);
        a->client_port = 0;
        a->block_port = block_port;
        s->n++;
        return i;
    }
    return -1;
}

void
socks_udp_del(socks_udp_t *s, int id)
{
    if (!s || id < 0 || id >= SOCKS_UDP_MAX || s->a[id].fd < 0) return;
    close(s->a[id].fd);
    s->a[id].fd = -1;
    s->n--;
}

int
socks_udp_count(const socks_udp_t *s)
{
    return s ? s->n : 0;
}

int
socks_udp_pollfds(const socks_udp_t *s, mqvpn_stream_pollfd_t *out, int cap)
{
    int n = 0;
    for (int i = 0; s && i < SOCKS_UDP_MAX && n < cap; i++) {
        if (s->a[i].fd < 0) continue;
        out[n].fd = s->a[i].fd;
        out[n].events = POLLIN;
        out[n].revents = 0;
        n++;
    }
    return n;
}

/* one SOCKS UDP datagram from the client → IPv4 or IPv6 UDP packet into the tunnel */
static void
from_client(socks_udp_t *s, int id, const uint8_t *d, size_t n, const uint8_t *tun_ip,
            const uint8_t *tun_ip6, socks_udp_inject_fn inject, void *ctx)
{
    su_assoc_t *a = &s->a[id];
    /* RSV(2) FRAG(1) ATYP(1): IPv4 (1) or IPv6 (4) addresses; names are the
     * app's business (UDP clients such as tun2proxy send addresses) */
    if (n < 4 || d[2] != 0) return;
    int v6 = d[3] == 4;
    if (d[3] != 1 && !v6) return;
    size_t al = v6 ? 16 : 4, ho = 4 + al + 2; /* SOCKS header length */
    if (n < ho || (v6 ? !tun_ip6 : !tun_ip)) return;
    uint16_t dport = rd16(d + 4 + al);
    if (dport == 0 || (a->block_port && dport == a->block_port)) return;
    size_t plen = n - ho;
    size_t ih = v6 ? 40 : 20;
    if (plen > 65535 - ih - 8) return;
    uint8_t *p = s->pkt;
    size_t tot = ih + 8 + plen;
    memset(p, 0, ih + 8);
    uint32_t ps; /* pseudo-header sum */
    if (v6) {
        p[0] = 0x60;
        wr16(p + 4, (uint16_t)(8 + plen));
        p[6] = 17;
        p[7] = 64;
        memcpy(p + 8, tun_ip6, 16);
        memcpy(p + 24, d + 4, 16);
        ps = sum16(p + 8, 32, 0) + 17 + (uint32_t)(8 + plen);
    } else {
        p[0] = 0x45;
        wr16(p + 2, (uint16_t)tot);
        wr16(p + 6, 0x4000); /* DF */
        p[8] = 64;
        p[9] = 17;
        memcpy(p + 12, tun_ip, 4);
        memcpy(p + 16, d + 4, 4);
        wr16(p + 10, fold(sum16(p, 20, 0)));
        ps = sum16(p + 12, 8, 0) + 17 + (uint32_t)(8 + plen);
    }
    uint8_t *u = p + ih;
    wr16(u, (uint16_t)(SOCKS_UDP_PORT_LO + id));
    wr16(u + 2, dport);
    wr16(u + 4, (uint16_t)(8 + plen));
    memcpy(u + 8, d + ho, plen);
    uint16_t c = fold(sum16(u, 8 + plen, ps));
    wr16(u + 6, c ? c : 0xffff);
    inject(ctx, p, tot);
}

int
socks_udp_on_readable(socks_udp_t *s, int fd, const uint8_t *tun_ip, const uint8_t *tun_ip6,
                      socks_udp_inject_fn inject, void *ctx)
{
    if (!s || fd < 0) return 0;
    int id = -1;
    for (int i = 0; i < SOCKS_UDP_MAX; i++)
        if (s->a[i].fd == fd) id = i;
    if (id < 0) return 0;
    su_assoc_t *a = &s->a[id];
    for (int b = 0; b < SU_BATCH; b++) {
        struct sockaddr_in from;
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(fd, s->in, sizeof(s->in), 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) break;
        if (from.sin_family != AF_INET || memcmp(&from.sin_addr, a->client_ip, 4) != 0) continue;
        a->client_port = ntohs(from.sin_port);
        from_client(s, id, s->in, (size_t)n, tun_ip, tun_ip6, inject, ctx);
    }
    return 1;
}

int
socks_udp_take(socks_udp_t *s, const uint8_t *tun_ip, const uint8_t *tun_ip6, const uint8_t *pkt,
               size_t len)
{
    if (!s || !s->n || len < 28) return 0;
    int v6 = (pkt[0] >> 4) == 6;
    const uint8_t *u, *src;
    size_t ulen;
    if (v6) {
        /* no extension headers: UDP right after the fixed header */
        if (!tun_ip6 || len < 48 || pkt[6] != 17 || memcmp(pkt + 24, tun_ip6, 16) != 0) return 0;
        ulen = rd16(pkt + 4);
        if (ulen < 8 || 40 + ulen > len) return 0;
        u = pkt + 40;
        src = pkt + 8;
    } else {
        if (!tun_ip || pkt[0] != 0x45 || pkt[9] != 17 || memcmp(pkt + 16, tun_ip, 4) != 0) return 0;
        if ((rd16(pkt + 6) & 0x3fff) != 0) return 0; /* fragments: not ours to rebuild */
        size_t tot = rd16(pkt + 2);
        if (tot > len || tot < 28) return 0;
        ulen = tot - 20;
        u = pkt + 20;
        src = pkt + 12;
    }
    uint16_t dport = rd16(u + 2);
    if (dport < SOCKS_UDP_PORT_LO || dport >= SOCKS_UDP_PORT_LO + SOCKS_UDP_MAX) return 0;
    su_assoc_t *a = &s->a[dport - SOCKS_UDP_PORT_LO];
    if (a->fd < 0) return 0;
    if (!a->client_port) return 1; /* nobody to give it to yet */
    size_t al = v6 ? 16 : 4, ho = 4 + al + 2, plen = ulen - 8;
    uint8_t *o = s->pkt;
    o[0] = o[1] = o[2] = 0;
    o[3] = v6 ? 4 : 1;
    memcpy(o + 4, src, al); /* the remote end as SOCKS address */
    memcpy(o + 4 + al, u, 2);
    memcpy(o + ho, u + 8, plen);
    struct sockaddr_in to = {.sin_family = AF_INET, .sin_port = htons(a->client_port)};
    memcpy(&to.sin_addr, a->client_ip, 4);
    ssize_t n = sendto(a->fd, o, ho + plen, 0, (struct sockaddr *)&to, sizeof(to));
    (void)n;
    return 1;
}
