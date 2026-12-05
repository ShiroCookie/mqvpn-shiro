/* SPDX-License-Identifier: Apache-2.0 */
/* src/bind/socks_udp.c: SOCKS5 UDP datagrams ↔ tunnel packets, IPv4 and
 * IPv6 destinations (the SOCKS client itself talks IPv4 over loopback). */
#include "bind/socks_udp.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int fails;
#define CHECK(x)                                                         \
    do {                                                                 \
        if (!(x)) {                                                      \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #x); \
            fails++;                                                     \
        }                                                                \
    } while (0)

static uint8_t got[2048];
static size_t got_len;
static int
inject(void *ctx, const uint8_t *p, size_t l)
{
    (void)ctx;
    memcpy(got, p, l);
    got_len = l;
    return 0;
}

static uint16_t rd16(const uint8_t *p) { return (uint16_t)(p[0] << 8 | p[1]); }

/* ones-complement sum incl. pseudo header must fold to 0xffff */
static int
udp_csum_ok(const uint8_t *pkt, int v6)
{
    uint32_t s = 0;
    const uint8_t *u;
    size_t ul;
    if (v6) {
        for (int i = 8; i < 40; i += 2) s += rd16(pkt + i);
        ul = rd16(pkt + 4);
        u = pkt + 40;
    } else {
        for (int i = 12; i < 20; i += 2) s += rd16(pkt + i);
        ul = rd16(pkt + 2) - 20;
        u = pkt + 20;
    }
    s += 17 + (uint32_t)ul;
    for (size_t i = 0; i + 1 < ul; i += 2) s += rd16(u + i);
    if (ul & 1) s += (uint32_t)u[ul - 1] << 8;
    while (s >> 16) s = (s & 0xffff) + (s >> 16);
    return s == 0xffff;
}

int
main(void)
{
    const uint8_t tun4[4] = {10, 0, 0, 2};
    uint8_t tun6[16] = {0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2};
    uint8_t dst6[16] = {0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x53};
    const uint8_t lo[4] = {127, 0, 0, 1};

    int relay = socket(AF_INET, SOCK_DGRAM, 0), cli = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in a = {.sin_family = AF_INET};
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    socklen_t al = sizeof(a);
    bind(relay, (struct sockaddr *)&a, sizeof(a));
    getsockname(relay, (struct sockaddr *)&a, &al);
    struct sockaddr_in c = {.sin_family = AF_INET};
    c.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    bind(cli, (struct sockaddr *)&c, sizeof(c));

    socks_udp_t *s = socks_udp_new();
    int id = socks_udp_add(s, relay, lo, 443);
    CHECK(id == 0);
    uint16_t mapped = (uint16_t)(SOCKS_UDP_PORT_LO + id);

    /* IPv6 destination: ATYP 4 */
    uint8_t d[64] = {0, 0, 0, 4};
    memcpy(d + 4, dst6, 16);
    d[20] = 0; d[21] = 53;
    memcpy(d + 22, "hello", 5);
    sendto(cli, d, 27, 0, (struct sockaddr *)&a, sizeof(a));
    usleep(20000);
    got_len = 0;
    CHECK(socks_udp_on_readable(s, relay, tun4, tun6, inject, NULL) == 1);
    CHECK(got_len == 40 + 8 + 5);
    CHECK(got[0] >> 4 == 6 && got[6] == 17 && rd16(got + 4) == 13);
    CHECK(memcmp(got + 8, tun6, 16) == 0 && memcmp(got + 24, dst6, 16) == 0);
    CHECK(rd16(got + 40) == mapped && rd16(got + 42) == 53);
    CHECK(memcmp(got + 48, "hello", 5) == 0);
    CHECK(udp_csum_ok(got, 1));

    /* without a tunnel IPv6 address the same datagram is dropped */
    sendto(cli, d, 27, 0, (struct sockaddr *)&a, sizeof(a));
    usleep(20000);
    got_len = 0;
    socks_udp_on_readable(s, relay, tun4, NULL, inject, NULL);
    CHECK(got_len == 0);

    /* IPv6 reply to the mapped port → ATYP 4 datagram to the client */
    uint8_t r[64] = {0x60};
    r[4] = 0; r[5] = 8 + 3; r[6] = 17; r[7] = 60;
    memcpy(r + 8, dst6, 16);
    memcpy(r + 24, tun6, 16);
    r[40] = 0; r[41] = 53;
    r[42] = (uint8_t)(mapped >> 8); r[43] = (uint8_t)mapped;
    r[44] = 0; r[45] = 11;
    memcpy(r + 48, "ok!", 3);
    CHECK(socks_udp_take(s, tun4, tun6, r, 51) == 1);
    uint8_t in[128];
    struct pollfd p = {.fd = cli, .events = POLLIN};
    CHECK(poll(&p, 1, 500) == 1);
    ssize_t n = recv(cli, in, sizeof(in), 0);
    CHECK(n == 22 + 3);
    CHECK(in[3] == 4 && memcmp(in + 4, dst6, 16) == 0 && rd16(in + 20) == 53);
    CHECK(memcmp(in + 22, "ok!", 3) == 0);

    /* IPv4 destination + blocked port 443 */
    uint8_t d4[32] = {0, 0, 0, 1, 1, 1, 1, 1, 0, 53, 'x'};
    sendto(cli, d4, 11, 0, (struct sockaddr *)&a, sizeof(a));
    usleep(20000);
    got_len = 0;
    socks_udp_on_readable(s, relay, tun4, tun6, inject, NULL);
    CHECK(got_len == 29 && got[0] == 0x45 && udp_csum_ok(got, 0));
    d4[8] = 1; d4[9] = 0xbb;
    sendto(cli, d4, 11, 0, (struct sockaddr *)&a, sizeof(a));
    usleep(20000);
    got_len = 0;
    socks_udp_on_readable(s, relay, tun4, tun6, inject, NULL);
    CHECK(got_len == 0);

    /* packets for other ports / addresses are not taken */
    r[43] ^= 1;
    CHECK(socks_udp_take(s, tun4, tun6, r, 51) == 0);

    socks_udp_free(s);
    close(cli);
    if (fails) return 1;
    printf("test_socks_udp: ok\n");
    return 0;
}
