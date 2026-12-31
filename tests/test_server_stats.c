// SPDX-License-Identifier: Apache-2.0

/* server_stats.c: what the server encodes is what the client reads; answers
 * of older, newer and broken servers. */

#include "server_stats.h"

#include <stdio.h>
#include <string.h>

static int failed;
#define CHECK(c)                                                    \
    do {                                                            \
        if (!(c)) {                                                 \
            fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #c); \
            failed = 1;                                             \
        }                                                           \
    } while (0)

int
main(void)
{
    uint8_t buf[MQVPN_SERVER_STATS_MAX];
    CHECK(mqvpn_server_stats_request(buf) == MQVPN_SERVER_STATS_HDR);
    CHECK(buf[0] == 0xad && buf[1] == 0x71 && buf[2] == 0x76 && buf[3] == 0x31);
    CHECK(buf[4] == 0x40 && buf[5] == 0);

    mqvpn_server_stats_t s = {
        .now_us = 1ULL << 40, .cpu_us = 77, .cc = 5, .scheduler = 1};
    s.n_paths = MQVPN_MAX_PATHS;
    for (int i = 0; i < s.n_paths; i++)
        s.paths[i] = (mqvpn_server_path_stats_t){.path_id = (uint64_t)i + 3,
                                                 .srtt_us = 23000,
                                                 .min_rtt_us = 9000,
                                                 .cwnd = 1 << 20,
                                                 .bytes_in_flight = 5,
                                                 .bytes_tx = 6,
                                                 .bytes_rx = 7,
                                                 .pkt_sent = 8,
                                                 .pkt_lost = 9,
                                                 .resent_bytes = 10};
    memset(s.version, 'v', sizeof(s.version) - 1);
    size_t n = mqvpn_server_stats_encode(&s, buf, sizeof(buf));
    CHECK(n > 0 && n <= sizeof(buf));
    CHECK(mqvpn_server_stats_encode(&s, buf, n - 1) == 0);
    const uint8_t *p = buf + MQVPN_SERVER_STATS_HDR;
    size_t len = n - MQVPN_SERVER_STATS_HDR;
    CHECK((size_t)((buf[4] & 0x3f) << 8 | buf[5]) == len);

    mqvpn_server_stats_t r;
    CHECK(mqvpn_server_stats_parse(p, len, &r) == 0);
    CHECK(r.now_us == s.now_us && r.cpu_us == 77 && r.cc == 5 && r.scheduler == 1);
    CHECK(r.n_paths == MQVPN_MAX_PATHS && strcmp(r.version, s.version) == 0);
    CHECK(memcmp(&r.paths[1], &s.paths[1], sizeof(r.paths[1])) == 0);

    /* every truncation is refused or reads as a shorter text, never past the end */
    size_t values = len - strlen(s.version);
    for (size_t l = 0; l < len; l++) {
        uint8_t copy[MQVPN_SERVER_STATS_MAX];
        memcpy(copy, p, l);
        CHECK(mqvpn_server_stats_parse(copy, l, &r) == (l < values ? -1 : 0));
    }

    /* a newer server: 5 head values, 2 per path, more paths than we hold */
    uint8_t big[4 + 8 * (5 + 2 * 200) + 3];
    memset(big, 0, sizeof(big));
    big[0] = 1, big[1] = 5, big[2] = 2, big[3] = 200;
    big[4 + 8 * 5 + 7] = 42; /* path 0: path_id */
    memcpy(big + sizeof(big) - 3, "x\n\xff", 3);
    CHECK(mqvpn_server_stats_parse(big, sizeof(big), &r) == 0);
    CHECK(r.n_paths == MQVPN_MAX_PATHS && r.paths[0].path_id == 42 &&
          r.paths[0].cwnd == 0);
    CHECK(strcmp(r.version, "x??") == 0);
    big[0] = 2;
    CHECK(mqvpn_server_stats_parse(big, sizeof(big), &r) == -1);

    CHECK(strstr(mqvpn_shiro_version(), "+shiro") != NULL);
    CHECK(strncmp(mqvpn_shiro_version_line(), "mqvpn ", 6) == 0);
    return failed;
}
