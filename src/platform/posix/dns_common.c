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
#include <sys/socket.h>
#include <unistd.h>

static socklen_t
sa_len(const struct sockaddr_storage *ss)
{
    return ss->ss_family == AF_INET6 ? sizeof(struct sockaddr_in6)
                                     : sizeof(struct sockaddr_in);
}

/* The host has a route to this address (connect() on UDP sends nothing). */
static int
has_route(const struct sockaddr_storage *ss)
{
    int fd = socket(ss->ss_family, SOCK_DGRAM, 0);
    if (fd < 0) return 0;
    int ok = connect(fd, (const struct sockaddr *)ss, sa_len(ss)) == 0;
    close(fd);
    return ok;
}

static int
addr_usable(const struct sockaddr_storage *ss, const char *const *ifaces, int n_ifaces,
            int (*has_ip)(const char *ifname, sa_family_t af))
{
    if (n_ifaces == 0) return has_route(ss);
    for (int i = 0; i < n_ifaces; i++)
        if (has_ip(ifaces[i], ss->ss_family) == 1) return 1;
    return 0;
}

void
mqvpn_prefer_server_addr(struct sockaddr_storage *addrs, int n, const char *const *ifaces,
                         int n_ifaces, int (*has_ip)(const char *ifname, sa_family_t af))
{
    int v4 = -1, other = -1;
    for (int i = 0; i < n; i++) {
        int *slot = addrs[i].ss_family == AF_INET ? &v4 : &other;
        if (*slot < 0 && addr_usable(&addrs[i], ifaces, n_ifaces, has_ip)) *slot = i;
    }
    int pick = v4 >= 0 ? v4 : other;
    if (pick <= 0) return;
    struct sockaddr_storage first = addrs[pick];
    memmove(&addrs[1], &addrs[0], (size_t)pick * sizeof(*addrs));
    addrs[0] = first;
}

/* 64:ff9b::/96 or an address ending in one of the name's own IPv4 addresses:
 * made up by DNS64. It leads to the same IPv4 address, through a translator. */
static int
is_dns64(const struct in6_addr *a, const struct sockaddr_storage *addrs, int n)
{
    static const uint8_t wk[12] = {0x00, 0x64, 0xff, 0x9b};
    if (memcmp(a->s6_addr, wk, sizeof(wk)) == 0) return 1;
    for (int i = 0; i < n; i++)
        if (addrs[i].ss_family == AF_INET &&
            memcmp(&((const struct sockaddr_in *)&addrs[i])->sin_addr, a->s6_addr + 12,
                   4) == 0)
            return 1;
    return 0;
}

const struct sockaddr_storage *
mqvpn_native_v6(const struct sockaddr_storage *addrs, int n)
{
    for (int i = 0; i < n; i++) {
        if (addrs[i].ss_family != AF_INET6) continue;
        const struct in6_addr *a = &((const struct sockaddr_in6 *)&addrs[i])->sin6_addr;
        if (!IN6_IS_ADDR_LINKLOCAL(a) && !IN6_IS_ADDR_LOOPBACK(a) &&
            !IN6_IS_ADDR_V4MAPPED(a) && !is_dns64(a, addrs, n))
            return &addrs[i];
    }
    return NULL;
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
mqvpn_sa_same_ip(const struct sockaddr_storage *a, const struct sockaddr_storage *b)
{
    if (a->ss_family != b->ss_family) return 0;
    if (a->ss_family == AF_INET)
        return memcmp(&((const struct sockaddr_in *)a)->sin_addr,
                      &((const struct sockaddr_in *)b)->sin_addr,
                      sizeof(struct in_addr)) == 0;
    return memcmp(&((const struct sockaddr_in6 *)a)->sin6_addr,
                  &((const struct sockaddr_in6 *)b)->sin6_addr,
                  sizeof(struct in6_addr)) == 0;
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
