/* SPDX-License-Identifier: Apache-2.0 */
/* WireGuard gateway: other devices (a tablet on the phone's hotspot) connect
 * with a stock WireGuard app; their IPv4 packets are NATed onto the client's
 * tunnel address and enter the mqvpn tunnel like the device's own traffic.
 * IPv6 too: devices get 2001:db8:66:66::(2+i) (a global-looking address,
 * so Android uses IPv6), NATed onto the tunnel's IPv6 address.
 * Crypto/handshake: wg/ (boringtun, C ABI mqvpn_wgc_*). Everything runs on
 * the client's tick thread. */
#ifndef MQVPN_WG_GATEWAY_H
#define MQVPN_WG_GATEWAY_H

#include <stddef.h>
#include <stdint.h>

#define WG_GW_MAX_PEERS 8

typedef struct wg_gw wg_gw_t;

/* inject: hands an IP packet to the tunnel as if read from the TUN. */
typedef int (*wg_gw_inject_fn)(void *ctx, const uint8_t *pkt, size_t len);

/* fd: bound, non-blocking UDP socket (owned by the gateway from now on).
 * net_be: the gateway subnet, a /24 in network byte order (x.y.z.0); the
 * gateway is .1, peer i is .(2+i). pubs/psks: n peers, 32 bytes each (psks
 * may be NULL). Returns NULL without WireGuard support or on bad input. */
wg_gw_t *wg_gw_new(int fd, const uint8_t priv[32], const uint8_t (*pubs)[32],
                   const uint8_t (*psks)[32], int n, uint32_t net_be);
void wg_gw_free(wg_gw_t *g);
int wg_gw_fd(const wg_gw_t *g);

/* Read and handle every datagram waiting on the socket. tun_ip / tun_ip6:
 * the client's tunnel addresses (NULL while there is none: that family's
 * uplink is dropped). */
void wg_gw_on_readable(wg_gw_t *g, const uint8_t *tun_ip, const uint8_t *tun_ip6,
                       wg_gw_inject_fn inject, void *ctx, uint64_t now_us);

/* A packet the tunnel delivers to the device: 1 if it belongs to a gateway
 * peer (then it went to that peer), 0 if it is for the device itself. */
int wg_gw_take(wg_gw_t *g, const uint8_t *tun_ip, const uint8_t *tun_ip6, const uint8_t *pkt,
               size_t len, uint64_t now_us);

/* Writes the text a device gets when it asks for the line stats; returns its
 * length (at most cap). Without it such a request is dropped. */
typedef size_t (*wg_gw_stats_fn)(void *ctx, char *out, size_t cap);
void wg_gw_set_stats(wg_gw_t *g, wg_gw_stats_fn fn, void *ctx);

/* WireGuard timers: about once a second while packets flow, then not until the
 * next packet (UINT64_MAX), so an idle gateway does not wake the phone.
 * Returns the time of the next call, like wg_gw_next_tick(). */
uint64_t wg_gw_tick(wg_gw_t *g, uint64_t now_us);
uint64_t wg_gw_next_tick(const wg_gw_t *g);

/* X25519 public key of a private key; -1 without WireGuard support. */
int wg_gw_public_key(const uint8_t priv[32], uint8_t pub[32]);

/* Peer i: seconds since its last handshake (-1 never), bytes each way. */
int wg_gw_peer_info(const wg_gw_t *g, int i, int64_t *handshake_age_s, uint64_t *rx,
                    uint64_t *tx);

#endif
