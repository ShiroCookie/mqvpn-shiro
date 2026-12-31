// SPDX-License-Identifier: Apache-2.0

/*
 * server_stats.h — mqvpn-shiro fork: a client asks the server for the figures
 * of its own connection. Only the server knows how a download is sent.
 *
 * One capsule type on the CONNECT-IP stream: empty = the request, else the
 * answer. A peer without it skips the unknown type (RFC 9297 Section 3.2), so
 * a client that gets no answer simply has no figures. The answer holds
 * numbers and the server's version, nothing about other clients.
 *
 * Answer: version (1 byte), number of head values, values per path, paths
 * (1 byte each), then the values as 64-bit big endian, then the version text.
 * New values are appended to the head or to a path; a reader skips what it
 * does not know and reads what is missing as 0.
 *
 * xquic-free, so the test links nothing else.
 */
#ifndef MQVPN_SERVER_STATS_H
#define MQVPN_SERVER_STATS_H

#include "libmqvpn.h"

#include <stddef.h>
#include <stdint.h>

/* private-use capsule type, a 4-byte varint */
#define MQVPN_CAPSULE_SERVER_STATS 0x2d717631u
/* type and length of the capsule */
#define MQVPN_SERVER_STATS_HDR 6
/* the largest answer, header included */
#define MQVPN_SERVER_STATS_MAX \
    (MQVPN_SERVER_STATS_HDR + 4 + 8 * (4 + 10 * MQVPN_MAX_PATHS) + 48)

/* Whole capsule for the request. Returns its length. */
size_t mqvpn_server_stats_request(uint8_t out[MQVPN_SERVER_STATS_HDR]);

/* Whole capsule for the answer (paths[].path_id is sent, .handle is not).
 * Returns its length, 0 if cap is too small. */
size_t mqvpn_server_stats_encode(const mqvpn_server_stats_t *s, uint8_t *out, size_t cap);

/* Parse the payload of an answer. 0, or -1 if it is malformed. */
int mqvpn_server_stats_parse(const uint8_t *p, size_t len, mqvpn_server_stats_t *out);

/* "1.7.3+shiro" (the upstream version without a release number), and the line
 * --version prints: "mqvpn 1.7.3+shiro (upstream 0.25.0, build 98418991)". */
const char *mqvpn_shiro_version(void);
const char *mqvpn_shiro_version_line(void);

#endif /* MQVPN_SERVER_STATS_H */
