/* SPDX-License-Identifier: Apache-2.0 */
/* NAT for the WireGuard gateway (wg_gateway.c): devices' IPv4 and IPv6
 * packets onto the client's tunnel addresses. Pure packet code (no I/O), so
 * it is unit-tested without kernel IPv6.
 *
 * Endpoint-independent mapping per (family, protocol, device address,
 * port/ICMP id) onto a port from NAT_GW_LO..NAT_GW_LO+NAT_GW_N-1, above
 * Linux/Android's ephemeral range so the device's own sockets never collide
 * (65000+ is SOCKS UDP, socks_udp.h). TCP, UDP and ICMP/ICMPv6 echo; ICMP
 * errors about a mapped flow are translated back (Packet Too Big included).
 *
 * Addresses: IPv4 net.0/24 (gateway .1, device i .(2+i)); IPv6 prefix::/64
 * (gateway ::1, device i ::(2+i)). */
#ifndef MQVPN_NAT_GW_H
#define MQVPN_NAT_GW_H

#include <stddef.h>
#include <stdint.h>

#define NAT_GW_LO 61000
#define NAT_GW_N  4000 /* 61000..64999 */

/* Line stats for a device's app: UDP to the gateway's IPv4 address with the
 * payload NAT_GW_STATS_ASK; the answer is text (mqvpn_client.c, wg_stats). */
#define NAT_GW_STATS_PORT 61821
#define NAT_GW_STATS_ASK  "mqs1"
#define NAT_GW_STATS_MAX  1200 /* answer, fits a 1280 MTU */

typedef struct nat_gw nat_gw_t;

/* net4: the /24 in host order (0x0A424200 = 10.66.66.0); prefix6: the /64. */
nat_gw_t *nat_gw_new(uint32_t net4, const uint8_t prefix6[8]);
void nat_gw_free(nat_gw_t *n);

enum {
    NAT_DROP = 0,
    NAT_TO_TUNNEL = 1, /* pkt rewritten in place: hand to the tunnel */
    NAT_TO_PEER = 2,   /* pkt rewritten in place: send back to the device (echo reply) */
    NAT_STATS = 3,     /* a device asks for the line stats: answer with nat_gw_stats_reply */
};

/* A packet from device `peer`. tun4 / tun6: the tunnel addresses (NULL = that
 * family has none: dropped). *len may shrink to the IP total length. */
int nat_gw_out(nat_gw_t *n, int peer, uint8_t *pkt, size_t *len, const uint8_t *tun4,
               const uint8_t *tun6, uint64_t now_us);

/* Turns the request pkt (NAT_STATS) into its answer with this text, in place;
 * returns the packet's length. len <= NAT_GW_STATS_MAX. */
size_t nat_gw_stats_reply(uint8_t *pkt, const char *text, size_t len);

/* A packet from the tunnel: if it belongs to a mapping, rewrites it in place
 * for its device and returns that device's index; -1 otherwise (untouched). */
int nat_gw_in(nat_gw_t *n, uint8_t *pkt, size_t len, const uint8_t *tun4, const uint8_t *tun6,
              uint64_t now_us);

#endif
