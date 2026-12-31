// SPDX-License-Identifier: Apache-2.0

/* server_stats.c — see server_stats.h. */

#include "server_stats.h"

#include <stdio.h>
#include <string.h>

/* CMakeLists.txt sets both */
#ifndef SHIRO_VERSION
#  define SHIRO_VERSION ""
#endif
#ifndef SHIRO_COMMIT
#  define SHIRO_COMMIT ""
#endif

#define FORMAT_VERSION 1
#define HEAD_VALUES    4
#define PATH_VALUES    10

static uint8_t *
put64(uint8_t *p, uint64_t v)
{
    for (int i = 7; i >= 0; i--)
        *p++ = (uint8_t)(v >> (8 * i));
    return p;
}

static uint64_t
get64(const uint8_t *p)
{
    uint64_t v = 0;
    for (int i = 0; i < 8; i++)
        v = v << 8 | p[i];
    return v;
}

static void
put_header(uint8_t *p, size_t payload_len)
{
    p[0] = (uint8_t)(0x80 | MQVPN_CAPSULE_SERVER_STATS >> 24);
    p[1] = (uint8_t)(MQVPN_CAPSULE_SERVER_STATS >> 16);
    p[2] = (uint8_t)(MQVPN_CAPSULE_SERVER_STATS >> 8);
    p[3] = (uint8_t)MQVPN_CAPSULE_SERVER_STATS;
    p[4] = (uint8_t)(0x40 | payload_len >> 8);
    p[5] = (uint8_t)payload_len;
}

size_t
mqvpn_server_stats_request(uint8_t out[MQVPN_SERVER_STATS_HDR])
{
    put_header(out, 0);
    return MQVPN_SERVER_STATS_HDR;
}

size_t
mqvpn_server_stats_encode(const mqvpn_server_stats_t *s, uint8_t *out, size_t cap)
{
    int n = s->n_paths < 0                 ? 0
            : s->n_paths > MQVPN_MAX_PATHS ? MQVPN_MAX_PATHS
                                           : s->n_paths;
    size_t text = strnlen(s->version, sizeof(s->version) - 1);
    size_t len = 4 + 8 * (HEAD_VALUES + (size_t)n * PATH_VALUES) + text;
    if (cap < MQVPN_SERVER_STATS_HDR + len) return 0;
    put_header(out, len);
    uint8_t *p = out + MQVPN_SERVER_STATS_HDR;
    *p++ = FORMAT_VERSION;
    *p++ = HEAD_VALUES;
    *p++ = PATH_VALUES;
    *p++ = (uint8_t)n;
    p = put64(p, s->now_us);
    p = put64(p, s->cpu_us);
    p = put64(p, (uint64_t)s->cc);
    p = put64(p, (uint64_t)s->scheduler);
    for (int i = 0; i < n; i++) {
        const mqvpn_server_path_stats_t *e = &s->paths[i];
        p = put64(p, e->path_id);
        p = put64(p, e->srtt_us);
        p = put64(p, e->min_rtt_us);
        p = put64(p, e->cwnd);
        p = put64(p, e->bytes_in_flight);
        p = put64(p, e->bytes_tx);
        p = put64(p, e->bytes_rx);
        p = put64(p, e->pkt_sent);
        p = put64(p, e->pkt_lost);
        p = put64(p, e->resent_bytes);
    }
    memcpy(p, s->version, text);
    return MQVPN_SERVER_STATS_HDR + len;
}

int
mqvpn_server_stats_parse(const uint8_t *p, size_t len, mqvpn_server_stats_t *out)
{
    memset(out, 0, sizeof(*out));
    out->struct_size = sizeof(*out);
    if (len < 4 || p[0] != FORMAT_VERSION) return -1;
    size_t n_head = p[1], n_val = p[2], n = p[3];
    size_t values = 4 + 8 * (n_head + n * n_val);
    if (len < values) return -1;
    const uint8_t *v = p + 4;
#define VAL(count, i) ((size_t)(i) < (count) ? get64(v + 8 * (size_t)(i)) : 0)
    out->now_us = VAL(n_head, 0);
    out->cpu_us = VAL(n_head, 1);
    out->cc = (int)(VAL(n_head, 2) & 0xff);
    out->scheduler = (int)(VAL(n_head, 3) & 0xff);
    v += 8 * n_head;
    for (size_t i = 0; i < n && i < MQVPN_MAX_PATHS; i++, v += 8 * n_val) {
        mqvpn_server_path_stats_t *e = &out->paths[i];
        e->path_id = VAL(n_val, 0);
        e->srtt_us = VAL(n_val, 1);
        e->min_rtt_us = VAL(n_val, 2);
        e->cwnd = VAL(n_val, 3);
        e->bytes_in_flight = VAL(n_val, 4);
        e->bytes_tx = VAL(n_val, 5);
        e->bytes_rx = VAL(n_val, 6);
        e->pkt_sent = VAL(n_val, 7);
        e->pkt_lost = VAL(n_val, 8);
        e->resent_bytes = VAL(n_val, 9);
        out->n_paths++;
    }
#undef VAL
    /* shown to the user and passed to JNI: printable ASCII only */
    size_t text = len - values;
    if (text > sizeof(out->version) - 1) text = sizeof(out->version) - 1;
    for (size_t i = 0; i < text; i++) {
        uint8_t ch = p[values + i];
        out->version[i] = ch >= 0x20 && ch < 0x7f ? (char)ch : '?';
    }
    return 0;
}

const char *
mqvpn_shiro_version(void)
{
    static char v[48];
    snprintf(v, sizeof(v), "%s+shiro",
             SHIRO_VERSION[0] ? SHIRO_VERSION : mqvpn_version_string());
    return v;
}

const char *
mqvpn_shiro_version_line(void)
{
    static char line[128];
    snprintf(line, sizeof(line), "mqvpn %s (upstream %s, build %s)",
             mqvpn_shiro_version(), mqvpn_version_string(),
             SHIRO_COMMIT[0] ? SHIRO_COMMIT : "unknown");
    return line;
}
