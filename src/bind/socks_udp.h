/* SPDX-License-Identifier: Apache-2.0 */
/* SOCKS5 UDP ASSOCIATE in the C core: the app keeps the SOCKS control
 * connection (login, ASSOCIATE reply) and hands over the association's UDP
 * socket. Datagrams from the client (SOCKS UDP header, IPv4 destination)
 * (IPv4, or IPv6 when the tunnel has an IPv6 address) become UDP packets
 * from the tunnel address and a port of their own
 * (SOCKS_UDP_PORT_LO + slot), so every destination of one association shares
 * one mapping (WebRTC-friendly); replies to that port go back to the client
 * with the SOCKS header. Tick thread only. */
#ifndef MQVPN_SOCKS_UDP_H
#define MQVPN_SOCKS_UDP_H

#include <stddef.h>
#include <stdint.h>

#include "libmqvpn.h"

#define SOCKS_UDP_PORT_LO 65000 /* WireGuard gateway NAT ends at 64999 */
#define SOCKS_UDP_MAX     64

typedef struct socks_udp socks_udp_t;
typedef int (*socks_udp_inject_fn)(void *ctx, const uint8_t *pkt, size_t len);

socks_udp_t *socks_udp_new(void);
void socks_udp_free(socks_udp_t *s);

/* fd: bound UDP socket (taken over). client_ip: the only sender accepted
 * (network order). block_port: destination port dropped (0 = none; 443 =
 * QUIC block). Returns the association id, or -1 when full. */
int socks_udp_add(socks_udp_t *s, int fd, const uint8_t client_ip[4], uint16_t block_port);
void socks_udp_del(socks_udp_t *s, int id);
int socks_udp_count(const socks_udp_t *s);

int socks_udp_pollfds(const socks_udp_t *s, mqvpn_stream_pollfd_t *out, int cap);
/* 1 if fd is one of ours (then handled), 0 otherwise. */
/* tun_ip / tun_ip6: the tunnel's addresses (NULL = none: such datagrams
 * are dropped). */
int socks_udp_on_readable(socks_udp_t *s, int fd, const uint8_t *tun_ip, const uint8_t *tun_ip6,
                          socks_udp_inject_fn inject, void *ctx);
/* 1 if pkt (from the tunnel) belongs to an association and went to its client. */
int socks_udp_take(socks_udp_t *s, const uint8_t *tun_ip, const uint8_t *tun_ip6,
                   const uint8_t *pkt, size_t len);

#endif
