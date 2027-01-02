// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

/*
 * server_addr.c — what Linux and macOS do when the server's address changes
 * between connections. When that happens is common/server_follow.c.
 */

#include "platform_internal.h"
#include "netmon_common.h"
#include "log.h"

#include <stdio.h>
#include <string.h>

static void
use_addr(void *pctx, const struct sockaddr_storage *addr, socklen_t len, const char *ip)
{
    platform_ctx_t *p = pctx;
    /* While the server is contacted over IPv4, paths with IPv6 try that first. */
    struct sockaddr_storage six = {0};
    if (addr->ss_family == AF_INET) six = p->name_v6;
    p->path_peers_stale = !mqvpn_sa_same_ip(&p->server_addr, addr) ||
                          p->server_addr6.ss_family != six.ss_family ||
                          (six.ss_family && !mqvpn_sa_same_ip(&p->server_addr6, &six));
    p->server_addr6 = six;
    p->server_addr6_len = six.ss_family ? sizeof(struct sockaddr_in6) : 0;
    p->server_addr = *addr;
    p->server_addrlen = len;
    snprintf(p->server_ip_str, sizeof(p->server_ip_str), "%s", ip);

    /* Both also make up for a step that failed before an earlier attempt. */
    if (killswitch_follow_server(p) < 0)
        LOG_WRN("the kill switch does not let %s through; the next attempt may fail", ip);
    netmon_paths_follow_family(p);
}

static void
drive(void *pctx)
{
    platform_ctx_t *p = pctx;
    mqvpn_client_tick(p->client);
    schedule_next_tick(p);
}

#ifdef __linux__
/* IPv4 first. With paths bound to interfaces the IPv6 addresses then leave the
 * list: each path tries the server's IPv6 address by itself and falls back to
 * IPv4 (server_addr6), while a tunnel that came up on IPv6 would keep out every
 * interface that has only IPv4. */
static int
arrange(void *pctx, struct sockaddr_storage *addrs, int n)
{
    platform_ctx_t *p = pctx;
    const char *ifaces[MQVPN_MAX_PATHS];
    int n_ifaces = 0;
    if (p->n_paths > 0) {
        for (int i = 0; i < p->n_paths; i++)
            if (p->paths[i].iface[0]) ifaces[n_ifaces++] = p->paths[i].iface;
    } else {
        for (int i = 0; i < p->n_pick_ifaces && i < MQVPN_MAX_PATHS; i++)
            ifaces[n_ifaces++] = p->pick_ifaces[i];
    }
    mqvpn_prefer_server_addr(addrs, n, ifaces, n_ifaces, netmon_iface_has_usable_ip);

    memset(&p->name_v6, 0, sizeof(p->name_v6));
    if (n_ifaces == 0 || addrs[0].ss_family != AF_INET) return n;
    const struct sockaddr_storage *six = mqvpn_native_v6(addrs, n);
    if (six) p->name_v6 = *six;
    int left = 0;
    for (int i = 0; i < n; i++)
        if (addrs[i].ss_family == AF_INET) addrs[left++] = addrs[i];
    return left;
}
#else
#  define arrange NULL
#endif

const server_follow_ops_t platform_server_follow_ops = {use_addr, drive, arrange};
