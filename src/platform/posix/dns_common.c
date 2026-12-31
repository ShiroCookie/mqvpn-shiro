// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

/*
 * dns_common.c — portable DNS/sockaddr helpers shared by all POSIX platforms
 */
#include "dns.h"
#include "log.h"

#include <stdio.h>
#include <string.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <sys/socket.h>
#include <unistd.h>

/* The host has a route to this address (connect() on UDP sends nothing). */
static int
has_route(const struct addrinfo *ai)
{
    struct sockaddr_storage ss = {0};
    memcpy(&ss, ai->ai_addr, ai->ai_addrlen);
    mqvpn_sa_set_port(&ss, 443);
    int fd = socket(ai->ai_family, SOCK_DGRAM, 0);
    if (fd < 0) return 0;
    int ok = connect(fd, (struct sockaddr *)&ss, ai->ai_addrlen) == 0;
    close(fd);
    return ok;
}

static int
addr_usable(const struct addrinfo *ai, const char *const *ifaces, int n_ifaces,
            int (*has_ip)(const char *ifname, sa_family_t af))
{
    if (n_ifaces == 0) return has_route(ai);
    for (int i = 0; i < n_ifaces; i++)
        if (has_ip(ifaces[i], (sa_family_t)ai->ai_family) == 1) return 1;
    return 0;
}

const struct addrinfo *
mqvpn_pick_server_addr(const struct addrinfo *list, const char *const *ifaces,
                       int n_ifaces, int (*has_ip)(const char *ifname, sa_family_t af))
{
    if (!has_ip) return list;
    const struct addrinfo *v4 = NULL, *other = NULL;
    for (const struct addrinfo *ai = list; ai; ai = ai->ai_next) {
        const struct addrinfo **slot = ai->ai_family == AF_INET ? &v4 : &other;
        if (!*slot && addr_usable(ai, ifaces, n_ifaces, has_ip)) *slot = ai;
    }
    return v4 ? v4 : other ? other : list;
}

/* 64:ff9b::/96 or an address ending in one of the name's own IPv4 addresses:
 * made up by DNS64. It leads to the same IPv4 address, through a translator. */
static int
is_dns64(const struct in6_addr *a, const struct addrinfo *list)
{
    static const uint8_t wk[12] = {0x00, 0x64, 0xff, 0x9b};
    if (memcmp(a->s6_addr, wk, sizeof(wk)) == 0) return 1;
    for (; list; list = list->ai_next)
        if (list->ai_family == AF_INET &&
            memcmp(&((const struct sockaddr_in *)list->ai_addr)->sin_addr, a->s6_addr + 12,
                   4) == 0)
            return 1;
    return 0;
}

const struct addrinfo *
mqvpn_native_v6(const struct addrinfo *list)
{
    for (const struct addrinfo *ai = list; ai; ai = ai->ai_next) {
        if (ai->ai_family != AF_INET6) continue;
        const struct in6_addr *a = &((const struct sockaddr_in6 *)ai->ai_addr)->sin6_addr;
        if (!IN6_IS_ADDR_LINKLOCAL(a) && !IN6_IS_ADDR_LOOPBACK(a) &&
            !IN6_IS_ADDR_V4MAPPED(a) && !is_dns64(a, list))
            return ai;
    }
    return NULL;
}

int
mqvpn_resolve_host(const char *host, struct sockaddr_storage *out, socklen_t *out_len)
{
    return mqvpn_resolve_host_for(host, NULL, 0, NULL, out, out_len, NULL, NULL);
}

int
mqvpn_resolve_host_for(const char *host, const char *const *ifaces, int n_ifaces,
                       int (*has_ip)(const char *ifname, sa_family_t af),
                       struct sockaddr_storage *out, socklen_t *out_len,
                       struct sockaddr_storage *v6, socklen_t *v6_len)
{
    if (v6_len) *v6_len = 0;
    if (!host || !host[0]) {
        return -1;
    }

    memset(out, 0, sizeof(*out));

    /* Fast path: try IPv4 literal */
    struct in_addr addr4;
    if (inet_pton(AF_INET, host, &addr4) == 1) {
        struct sockaddr_in *sin = (struct sockaddr_in *)out;
        sin->sin_family = AF_INET;
        sin->sin_addr = addr4;
        *out_len = sizeof(struct sockaddr_in);
        return 0;
    }

    /* Fast path: try IPv6 literal */
    struct in6_addr addr6;
    if (inet_pton(AF_INET6, host, &addr6) == 1) {
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)out;
        sin6->sin6_family = AF_INET6;
        sin6->sin6_addr = addr6;
        *out_len = sizeof(struct sockaddr_in6);
        return 0;
    }

    /* Slow path: hostname resolution via getaddrinfo (dual-stack) */
    struct addrinfo hints, *res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;

    int ret = getaddrinfo(host, NULL, &hints, &res);
    if (ret != 0 || !res) {
        LOG_WRN("dns: failed to resolve '%s': %s", host, gai_strerror(ret));
        if (res) freeaddrinfo(res);
        return -1;
    }

    const struct addrinfo *ai = mqvpn_pick_server_addr(res, ifaces, n_ifaces, has_ip);
    memcpy(out, ai->ai_addr, ai->ai_addrlen);
    *out_len = ai->ai_addrlen;
    const struct addrinfo *six = v6 && ai->ai_family == AF_INET ? mqvpn_native_v6(res) : NULL;
    if (six) {
        memset(v6, 0, sizeof(*v6));
        memcpy(v6, six->ai_addr, six->ai_addrlen);
        *v6_len = six->ai_addrlen;
    }
    freeaddrinfo(res);
    return 0;
}

void
mqvpn_sa_set_port(struct sockaddr_storage *ss, uint16_t port)
{
    if (ss->ss_family == AF_INET) {
        ((struct sockaddr_in *)ss)->sin_port = htons(port);
    } else if (ss->ss_family == AF_INET6) {
        ((struct sockaddr_in6 *)ss)->sin6_port = htons(port);
    }
}

const char *
mqvpn_sa_ntop(const struct sockaddr_storage *ss, char *buf, size_t buflen)
{
    if (ss->ss_family == AF_INET) {
        return inet_ntop(AF_INET, &((const struct sockaddr_in *)ss)->sin_addr, buf,
                         (socklen_t)buflen);
    } else if (ss->ss_family == AF_INET6) {
        return inet_ntop(AF_INET6, &((const struct sockaddr_in6 *)ss)->sin6_addr, buf,
                         (socklen_t)buflen);
    }
    return NULL;
}

int
mqvpn_sa_host_prefix(const struct sockaddr_storage *ss)
{
    if (ss->ss_family == AF_INET) return 32;
    if (ss->ss_family == AF_INET6) return 128;
    return 0;
}

int
mqvpn_dns_add_server(mqvpn_dns_t *dns, const char *addr)
{
    if (dns->n_servers >= MQVPN_DNS_MAX_SERVERS) {
        LOG_WRN("dns: max %d servers supported", MQVPN_DNS_MAX_SERVERS);
        return -1;
    }
    snprintf(dns->servers[dns->n_servers], sizeof(dns->servers[0]), "%s", addr);
    dns->n_servers++;
    return 0;
}
