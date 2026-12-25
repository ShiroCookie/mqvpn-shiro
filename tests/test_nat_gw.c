/* SPDX-License-Identifier: Apache-2.0 */
/* src/bind/nat_gw.c: WireGuard gateway NAT for IPv4 and IPv6 (pure packet
 * code: no kernel IPv6 needed). Every rewritten packet must carry valid
 * checksums and come back to the right device. */
#include "bind/nat_gw.h"

#include <stdio.h>
#include <string.h>

static int fails;
#define CHECK(x)                                                         \
    do {                                                                 \
        if (!(x)) {                                                      \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #x); \
            fails++;                                                     \
        }                                                                \
    } while (0)

static uint16_t rd16(const uint8_t *p) { return (uint16_t)(p[0] << 8 | p[1]); }
static void wr16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)v; }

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
    return (uint16_t)s;
}

/* L4 checksum incl. pseudo header (ICMPv4 without) folds to 0xffff */
static int
l4_ok(const uint8_t *p)
{
    if ((p[0] >> 4) == 4) {
        size_t ihl = (size_t)(p[0] & 15) * 4, tot = rd16(p + 2);
        if (fold(sum16(p, ihl, 0)) != 0xffff) return 0;
        uint32_t s = p[9] == 1 ? 0 : sum16(p + 12, 8, 0) + p[9] + (uint32_t)(tot - ihl);
        return fold(sum16(p + ihl, tot - ihl, s)) == 0xffff;
    }
    size_t pl = rd16(p + 4);
    uint32_t s = sum16(p + 8, 32, 0) + p[6] + (uint32_t)pl;
    return fold(sum16(p + 40, pl, s)) == 0xffff;
}

/* fill in all checksums of a hand-built packet */
static void
finish(uint8_t *p)
{
    if ((p[0] >> 4) == 4) {
        size_t ihl = (size_t)(p[0] & 15) * 4, tot = rd16(p + 2);
        wr16(p + 10, 0);
        wr16(p + 10, (uint16_t)~fold(sum16(p, ihl, 0)));
        size_t co = p[9] == 6 ? 16 : p[9] == 17 ? 6 : 2;
        wr16(p + ihl + co, 0);
        uint32_t s = p[9] == 1 ? 0 : sum16(p + 12, 8, 0) + p[9] + (uint32_t)(tot - ihl);
        wr16(p + ihl + co, (uint16_t)~fold(sum16(p + ihl, tot - ihl, s)));
    } else {
        size_t pl = rd16(p + 4), co = p[6] == 6 ? 16 : p[6] == 17 ? 6 : 2;
        wr16(p + 40 + co, 0);
        uint32_t s = sum16(p + 8, 32, 0) + p[6] + (uint32_t)pl;
        wr16(p + 40 + co, (uint16_t)~fold(sum16(p + 40, pl, s)));
    }
}

static size_t
v4(uint8_t *p, const uint8_t src[4], const uint8_t dst[4], uint8_t proto, size_t l4len)
{
    memset(p, 0, 20 + l4len);
    p[0] = 0x45;
    wr16(p + 2, (uint16_t)(20 + l4len));
    p[8] = 64;
    p[9] = proto;
    memcpy(p + 12, src, 4);
    memcpy(p + 16, dst, 4);
    return 20 + l4len;
}

static size_t
v6(uint8_t *p, const uint8_t src[16], const uint8_t dst[16], uint8_t nh, size_t l4len)
{
    memset(p, 0, 40 + l4len);
    p[0] = 0x60;
    wr16(p + 4, (uint16_t)l4len);
    p[6] = nh;
    p[7] = 64;
    memcpy(p + 8, src, 16);
    memcpy(p + 24, dst, 16);
    return 40 + l4len;
}

int
main(void)
{
    static const uint8_t pre6[8] = {0x20, 0x01, 0x0d, 0xb8, 0, 0x66, 0, 0x66};
    nat_gw_t *n = nat_gw_new(0x0A424200, pre6);
    const uint8_t tun4[4] = {10, 0, 0, 2};
    const uint8_t tun6[16] = {0x20, 0x01, 0x0d, 0xb8, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2};
    const uint8_t dev4[4] = {10, 66, 66, 3}; /* device 1 */
    uint8_t dev6[16] = {0x20, 0x01, 0x0d, 0xb8, 0, 0x66, 0, 0x66, 0, 0, 0, 0, 0, 0, 0, 3};
    uint8_t gw6[16] = {0x20, 0x01, 0x0d, 0xb8, 0, 0x66, 0, 0x66, 0, 0, 0, 0, 0, 0, 0, 1};
    const uint8_t web4[4] = {93, 184, 216, 34};
    const uint8_t web6[16] = {0x26, 0x06, 0x28, 0, 0x02, 0x20, 0, 1, 0, 0, 0, 0, 0, 0, 0x02, 0x48};
    uint8_t p[1500];
    size_t len;
    uint64_t now = 1000000;

    /* IPv4 TCP SYN out, SYN-ACK back */
    len = v4(p, dev4, web4, 6, 20);
    wr16(p + 20, 40000); wr16(p + 22, 443); p[32] = 5 << 4; p[33] = 0x02;
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, tun4, tun6, now) == NAT_TO_TUNNEL);
    CHECK(memcmp(p + 12, tun4, 4) == 0 && l4_ok(p));
    uint16_t m4 = rd16(p + 20);
    CHECK(m4 >= NAT_GW_LO && m4 < NAT_GW_LO + NAT_GW_N);
    len = v4(p, web4, tun4, 6, 20);
    wr16(p + 20, 443); wr16(p + 22, m4); p[32] = 5 << 4; p[33] = 0x12;
    finish(p);
    CHECK(nat_gw_in(n, p, len, tun4, tun6, now) == 1);
    CHECK(memcmp(p + 16, dev4, 4) == 0 && rd16(p + 22) == 40000 && l4_ok(p));

    /* a device may only use its own address */
    len = v4(p, dev4, web4, 17, 8);
    wr16(p + 20, 5000); wr16(p + 22, 53); wr16(p + 24, 8);
    finish(p);
    CHECK(nat_gw_out(n, 0, p, &len, tun4, tun6, now) == NAT_DROP);

    /* IPv6 UDP out and back */
    len = v6(p, dev6, web6, 17, 12);
    wr16(p + 40, 50000); wr16(p + 42, 3478); wr16(p + 44, 12); memcpy(p + 48, "stun", 4);
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, tun4, tun6, now) == NAT_TO_TUNNEL);
    CHECK(memcmp(p + 8, tun6, 16) == 0 && l4_ok(p));
    uint16_t m6 = rd16(p + 40);
    len = v6(p, web6, tun6, 17, 12);
    wr16(p + 40, 3478); wr16(p + 42, m6); wr16(p + 44, 12); memcpy(p + 48, "ok!!", 4);
    finish(p);
    CHECK(nat_gw_in(n, p, len, tun4, tun6, now) == 1);
    CHECK(memcmp(p + 24, dev6, 16) == 0 && rd16(p + 42) == 50000 && l4_ok(p));

    /* IPv6 without a tunnel IPv6 address: dropped */
    len = v6(p, dev6, web6, 17, 8);
    wr16(p + 40, 50001); wr16(p + 42, 53); wr16(p + 44, 8);
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, tun4, NULL, now) == NAT_DROP);

    /* ICMPv6 Packet Too Big about the mapped UDP flow → back to the device */
    {
        uint8_t q[48];
        v6(q, tun6, web6, 17, 8);
        wr16(q + 40, m6); wr16(q + 42, 3478); wr16(q + 44, 1300);
        len = v6(p, web6, tun6, 58, 8 + 48);
        p[40] = 2; /* PTB */
        wr16(p + 46, 1280);
        memcpy(p + 48, q, 48);
        finish(p);
        CHECK(nat_gw_in(n, p, len, tun4, tun6, now) == 1);
        CHECK(memcmp(p + 24, dev6, 16) == 0 && l4_ok(p));
        CHECK(memcmp(p + 48 + 8, dev6, 16) == 0 && rd16(p + 48 + 40) == 50000);
    }

    /* ICMPv6 echo to the gateway itself: answered in place */
    len = v6(p, dev6, gw6, 58, 12);
    p[40] = 128; wr16(p + 44, 7); wr16(p + 46, 1);
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, tun4, tun6, now) == NAT_TO_PEER);
    CHECK(p[40] == 129 && memcmp(p + 24, dev6, 16) == 0 && memcmp(p + 8, gw6, 16) == 0 && l4_ok(p));

    /* ICMPv6 echo through: id mapped, checksum incl. pseudo header right */
    len = v6(p, dev6, web6, 58, 12);
    p[40] = 128; wr16(p + 44, 9); wr16(p + 46, 1);
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, tun4, tun6, now) == NAT_TO_TUNNEL && l4_ok(p));
    uint16_t mid = rd16(p + 44);
    len = v6(p, web6, tun6, 58, 12);
    p[40] = 129; wr16(p + 44, mid); wr16(p + 46, 1);
    finish(p);
    CHECK(nat_gw_in(n, p, len, tun4, tun6, now) == 1 && rd16(p + 44) == 9 && l4_ok(p));

    /* IPv4 ping out and back */
    len = v4(p, dev4, web4, 1, 8);
    p[20] = 8; wr16(p + 24, 77);
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, tun4, tun6, now) == NAT_TO_TUNNEL && l4_ok(p));
    uint16_t mi4 = rd16(p + 24);
    len = v4(p, web4, tun4, 1, 8);
    p[20] = 0; wr16(p + 24, mi4);
    finish(p);
    CHECK(nat_gw_in(n, p, len, tun4, tun6, now) == 1 && rd16(p + 24) == 77 && l4_ok(p));

    /* expired UDP mapping: not translated any more */
    len = v6(p, web6, tun6, 17, 12);
    wr16(p + 40, 3478); wr16(p + 42, m6); wr16(p + 44, 12);
    finish(p);
    CHECK(nat_gw_in(n, p, len, tun4, tun6, now + 200ULL * 1000000) == -1);

    /* line stats: asked at the gateway's address, answered in place */
    len = v4(p, dev4, (const uint8_t[]){10, 66, 66, 1}, 17, 12);
    wr16(p + 20, 5000); wr16(p + 22, NAT_GW_STATS_PORT); wr16(p + 24, 12);
    memcpy(p + 28, NAT_GW_STATS_ASK, 4);
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, NULL, NULL, now) == NAT_STATS);
    char text[NAT_GW_STATS_MAX];
    memset(text, 'x', sizeof(text));
    for (size_t t = 0; t <= sizeof(text); t += 399 + (t == 0 ? 0 : 1)) {
        uint8_t q[1500];
        memcpy(q, p, len);
        CHECK(nat_gw_stats_reply(q, text, t) == 28 + t && rd16(q + 2) == 28 + t && l4_ok(q));
        CHECK(memcmp(q + 16, dev4, 4) == 0 && q[15] == 1);
        CHECK(rd16(q + 20) == NAT_GW_STATS_PORT && rd16(q + 22) == 5000 && memcmp(q + 28, text, t) == 0);
    }
    p[28] = 'M'; /* anything else to the gateway stays dropped */
    finish(p);
    CHECK(nat_gw_out(n, 1, p, &len, NULL, NULL, now) == NAT_DROP);

    nat_gw_free(n);
    if (fails) return 1;
    printf("test_nat_gw: ok\n");
    return 0;
}
