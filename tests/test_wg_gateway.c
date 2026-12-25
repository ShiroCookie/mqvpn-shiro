// SPDX-License-Identifier: Apache-2.0
/* WireGuard gateway timers: once a second while packets flow, none while idle,
 * and run before the first packet after a pause. boringtun is faked. */
#ifndef MQVPN_WITH_WG
#  define MQVPN_WITH_WG 1
#endif
#include "bind/wg_gateway.c"

#include <arpa/inet.h>
#include <stdio.h>

static int g_ticks, g_retry, g_decaps, g_ticks_at_decap;

void mqvpn_wgc_public_key(const uint8_t *a, uint8_t *b) { memcpy(b, a, 32); }
void *mqvpn_wgc_new(const uint8_t *a, const uint8_t *b, const uint8_t *c, uint16_t k, uint32_t i)
{
    (void)a; (void)b; (void)c; (void)k; (void)i;
    return malloc(1);
}
void mqvpn_wgc_free(void *t) { free(t); }
size_t mqvpn_wgc_encap(void *t, const uint8_t *s, size_t n, uint8_t *d, size_t cap, int *op)
{
    (void)t; (void)cap;
    memcpy(d, s, n);
    *op = OP_NET;
    return n;
}
size_t mqvpn_wgc_decap(void *t, const uint8_t *s, size_t n, uint8_t *d, size_t cap, int *op)
{
    (void)t; (void)d; (void)cap;
    g_decaps++;
    g_ticks_at_decap = g_ticks;
    *op = n && s[1] == 0xff ? OP_ERR : OP_DONE; /* 0xff: fails authentication */
    return 0;
}
size_t mqvpn_wgc_tick(void *t, uint8_t *d, size_t cap, int *op)
{
    (void)t; (void)cap;
    g_ticks++;
    *op = OP_DONE;
    if (!g_retry) return 0;
    g_retry--; /* a handshake retry */
    memset(d, 1, 32);
    *op = OP_NET;
    return 32;
}
int64_t mqvpn_wgc_handshake_age_s(const void *t) { (void)t; return -1; }
static int inject(void *c, const uint8_t *p, size_t n) { (void)c; (void)p; (void)n; return 0; }

#define CHECK(x) do { if (!(x)) { printf("FAIL %d: %s\n", __LINE__, #x); return 1; } } while (0)
#define S 1000000ULL

/* follow the timers from *now until they stop or `end`; returns wake-ups */
static int
run(wg_gw_t *g, uint64_t *now, uint64_t end)
{
    int n = 0;
    for (uint64_t t; (t = wg_gw_next_tick(g)) <= end; n++) {
        if (t > *now) *now = t;
        wg_gw_tick(g, *now);
    }
    *now = end;
    return n;
}

int
main(void)
{
    int gw = socket(AF_INET, SOCK_DGRAM, 0), dev = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t al = sizeof(a);
    CHECK(gw >= 0 && dev >= 0 && bind(gw, (struct sockaddr *)&a, sizeof(a)) == 0);
    CHECK(getsockname(gw, (struct sockaddr *)&a, &al) == 0);
    const uint8_t key[1][32] = {{1}};
    wg_gw_t *g = wg_gw_new(gw, key[0], key, NULL, 1, htonl(0x0A424200));
    CHECK(g);
    uint8_t ok[32] = {1}, bad[32] = {1, 0xff};
    uint64_t now = 1000 * S;

    /* no device yet, and junk from the network: no timers */
    CHECK(wg_gw_next_tick(g) == UINT64_MAX);
    CHECK(sendto(dev, bad, 32, 0, (struct sockaddr *)&a, al) == 32);
    wg_gw_on_readable(g, NULL, NULL, inject, NULL, now);
    CHECK(g_decaps == 1 && wg_gw_next_tick(g) == UINT64_MAX);

    /* a packet: timers for 20 s, one more after 10 min, then none */
    now += 100 * S;
    CHECK(sendto(dev, ok, 32, 0, (struct sockaddr *)&a, al) == 32);
    wg_gw_on_readable(g, NULL, NULL, inject, NULL, now);
    uint64_t t0 = now;
    int n = run(g, &now, t0 + 30 * S);
    CHECK(n >= 17 && n <= 20);
    CHECK(wg_gw_next_tick(g) == t0 + 600 * S);
    CHECK(run(g, &now, t0 + 86400 * S) == 1);
    CHECK(wg_gw_next_tick(g) == UINT64_MAX);

    /* after the pause the timers run before the packet is handled */
    int before = g_ticks;
    CHECK(sendto(dev, ok, 32, 0, (struct sockaddr *)&a, al) == 32);
    wg_gw_on_readable(g, NULL, NULL, inject, NULL, now);
    CHECK(g_ticks == before + 1 && g_ticks_at_decap == g_ticks);

    /* handshake retries keep the timers going past the 20 s */
    g_retry = 30;
    t0 = now;
    n = run(g, &now, t0 + 100 * S);
    CHECK(g_retry == 0 && n >= 45 && n <= 52);

    wg_gw_free(g);
    close(dev);
    puts("test_wg_gateway: ok");
    return 0;
}
