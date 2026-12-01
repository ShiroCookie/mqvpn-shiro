#ifndef _GNU_SOURCE
#  define _GNU_SOURCE /* ppoll */
#endif
// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

/* reactor.c — see reactor.h. Linux-only (eventfd); Android is Linux. */

#include "reactor.h"

#include "log.h"
#include "mqvpn_bind_posix.h"

#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define REACTOR_DRAIN_BUDGET 64 /* the BULK_READ_COUNT every platform uses */
#define RX_LINE_FMT          "android-reactor: udp-rx: receives=%" PRIu64 " datagrams=%" PRIu64

typedef struct {
    mqvpn_android_reactor_entry_state_t state;
    int fd;
    mqvpn_path_handle_t handle;
    void *ctx; /* posix bind ctx; library-owned while the entry is not FREE */
    char tag[16];
} entry_t;

struct mqvpn_android_reactor {
    int wake_fd;
    entry_t e[MQVPN_MAX_PATHS];
    int wake_err_logged;
    int poll_err_logged;
    uint64_t rx_receives; /* totals of released paths (added on MQVPN_OK) */
    uint64_t rx_datagrams;
    /* native TUN uplink (mqvpn_android_reactor_set_tun); -1 = off */
    int tun_fd;
    int tun_err_logged;
    uint64_t tun_wakeups;
    uint64_t tun_packets;
    uint64_t tun_again;
    uint8_t tun_buf[65536];
};

static entry_t *
find_entry(mqvpn_android_reactor_t *r, mqvpn_path_handle_t handle)
{
    for (int i = 0; i < MQVPN_MAX_PATHS; i++) {
        if (r->e[i].state != MQVPN_REACTOR_ENTRY_FREE && r->e[i].handle == handle)
            return &r->e[i];
    }
    return NULL;
}

static void
read_rx(const entry_t *e, uint64_t *receives, uint64_t *datagrams)
{
    mqvpn_bind_posix_stats_t st;
    memset(&st, 0, sizeof(st));
    st.struct_size = sizeof(st);
    mqvpn_bind_posix_path_get_stats(e->ctx, &st);
    *receives = st.rx_receives;
    *datagrams = st.rx_datagrams;
}

mqvpn_android_reactor_t *
mqvpn_android_reactor_new(void)
{
    mqvpn_android_reactor_t *r = calloc(1, sizeof(*r));
    if (!r) return NULL;
    r->tun_fd = -1;
    r->wake_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (r->wake_fd < 0) {
        LOG_ERR("android-reactor: eventfd: %s", strerror(errno));
        free(r);
        return NULL;
    }
    return r;
}

void
mqvpn_android_reactor_free(mqvpn_android_reactor_t *r)
{
    if (!r) return;
    int live = 0;
    for (int i = 0; i < MQVPN_MAX_PATHS; i++)
        if (r->e[i].state != MQVPN_REACTOR_ENTRY_FREE) live++;
    assert(live == 0 &&
           "android-reactor: freed with live entries; destroy the client first");
    if (live)
        LOG_WRN("android-reactor: freed with %d live entries (leaked, never freed here)",
                live);
    close(r->wake_fd);
    free(r);
}

int
mqvpn_android_reactor_wake(mqvpn_android_reactor_t *r)
{
    const uint64_t one = 1;
    for (;;) {
        ssize_t n = write(r->wake_fd, &one, sizeof(one));
        if (n == (ssize_t)sizeof(one)) return 0;
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
            return 0; /* already pending */
        /* Any thread: the once-only latch is an atomic exchange. */
        if (!__atomic_exchange_n(&r->wake_err_logged, 1, __ATOMIC_RELAXED))
            LOG_ERR("android-reactor: wake: %s", n < 0 ? strerror(errno) : "short write");
        return -1;
    }
}

static void
consume_wake(mqvpn_android_reactor_t *r)
{
    /* A non-EFD_SEMAPHORE eventfd read returns the whole counter and resets
     * it atomically: one read consumes every pending wake; a second one
     * would only report EAGAIN. POLLIN was reported, so the result needs no
     * handling: on EAGAIN there is nothing to consume, and an EINTR leaves
     * the counter set, so the next poll() returns at once. Assigned, not
     * cast to void: gcc's -Wunused-result (read() under _FORTIFY_SOURCE)
     * ignores a (void) cast. */
    uint64_t v;
    ssize_t n = read(r->wake_fd, &v, sizeof(v));
    (void)n;
}

int
mqvpn_android_reactor_set_tun(mqvpn_android_reactor_t *r, int fd)
{
    if (!r) return -1;
    if (fd < 0) {
        r->tun_fd = -1;
        return 0;
    }
    int fl = fcntl(fd, F_GETFL);
    if (fl < 0 || fcntl(fd, F_SETFL, fl | O_NONBLOCK) < 0) {
        LOG_ERR("android-reactor: tun fd %d: O_NONBLOCK: %s", fd, strerror(errno));
        return -1;
    }
    r->tun_fd = fd;
    r->tun_err_logged = 0;
    LOG_INF("android-reactor: native TUN uplink on fd %d", fd);
    return 0;
}

void
mqvpn_android_reactor_tun_stats(const mqvpn_android_reactor_t *r, uint64_t *wakeups,
                                uint64_t *packets, uint64_t *again)
{
    if (wakeups) *wakeups = r ? r->tun_wakeups : 0;
    if (packets) *packets = r ? r->tun_packets : 0;
    if (again) *again = r ? r->tun_again : 0;
}

/* Reads queued TUN packets into the client until the kernel queue is empty,
 * the budget is spent or the client pushes back. Returns packets fed. */
static int
drain_tun(mqvpn_android_reactor_t *r, mqvpn_client_t *client)
{
    int fed = 0;
    r->tun_wakeups++;
    while (fed < MQVPN_REACTOR_TUN_BUDGET) {
        ssize_t n = read(r->tun_fd, r->tun_buf, sizeof(r->tun_buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno != EAGAIN && errno != EWOULDBLOCK && !r->tun_err_logged) {
                r->tun_err_logged = 1;
                LOG_ERR("android-reactor: tun read: %s", strerror(errno));
            }
            break;
        }
        if (n == 0) break;
        fed++;
        r->tun_packets++;
        if (mqvpn_client_on_tun_packet(client, r->tun_buf, (size_t)n) == MQVPN_ERR_AGAIN) {
            /* this packet is dropped (core contract); stop until tun_readable */
            r->tun_again++;
            break;
        }
    }
    return fed;
}

/* One poll round; ts == NULL waits forever. *woken = the wake fd fired
 * (an API call was enqueued for the platform's loop). */
static int
reactor_wait_ts(mqvpn_android_reactor_t *r, mqvpn_client_t *client, const struct timespec *ts,
                int *woken)
{
    struct pollfd pfd[MQVPN_MAX_PATHS + 2 + MQVPN_REACTOR_STREAM_CAP];
    mqvpn_stream_pollfd_t sp[MQVPN_REACTOR_STREAM_CAP];
    int slot[MQVPN_MAX_PATHS];
    int n = 0;
    for (int i = 0; i < MQVPN_MAX_PATHS; i++) {
        if (r->e[i].state != MQVPN_REACTOR_ENTRY_ATTACHED) continue;
        pfd[n].fd = r->e[i].fd;
        pfd[n].events = POLLIN;
        pfd[n].revents = 0;
        slot[n] = i;
        n++;
    }
    if (!client && n > 0)
        return -1; /* contract: NULL client only with nothing attached */
    pfd[n].fd = r->wake_fd;
    pfd[n].events = POLLIN;
    pfd[n].revents = 0;

    /* The TUN is polled only while the client takes packets: polling it under
     * backpressure would spin on a readable fd nobody may read. */
    nfds_t nfds = (nfds_t)(n + 1);
    int tun_slot = -1;
    if (r->tun_fd >= 0 && client) {
        mqvpn_interest_t it;
        memset(&it, 0, sizeof(it));
        it.struct_size = sizeof(it);
        if (mqvpn_client_get_interest(client, &it) == MQVPN_OK && it.tun_readable) {
            tun_slot = n + 1;
            pfd[tun_slot].fd = r->tun_fd;
            pfd[tun_slot].events = POLLIN;
            pfd[tun_slot].revents = 0;
            nfds++;
        }
    }

    /* Socket stream lane (SOCKS proxy flows): the client says what it waits for. */
    int stream_base = (int)nfds;
    int ns = client ? mqvpn_client_stream_pollfds(client, sp, MQVPN_REACTOR_STREAM_CAP) : 0;
    for (int k = 0; k < ns; k++) {
        pfd[stream_base + k].fd = sp[k].fd;
        pfd[stream_base + k].events = sp[k].events;
        pfd[stream_base + k].revents = 0;
    }
    nfds += (nfds_t)ns;

    int rc = ppoll(pfd, nfds, ts, NULL);
    if (rc < 0) {
        if (errno == EINTR) return 0;
        if (!r->poll_err_logged) {
            r->poll_err_logged = 1;
            LOG_ERR("android-reactor: poll: %s", strerror(errno));
        }
        return -1;
    }

    int drains = 0;
    for (int k = 0; k < n; k++) {
        entry_t *e = &r->e[slot[k]];
        if (pfd[k].revents == 0) continue;
        if (pfd[k].revents & POLLNVAL) {
            /* The number is no longer open: someone closed it behind the
             * platform. Stop polling it; the platform learns the handle from
             * take_bad_fd() and finishes the removal without closing. */
            e->state = MQVPN_REACTOR_ENTRY_INVALID;
            LOG_WRN("android-reactor: path[%" PRId64
                    "] (%s): fd %d is not open (POLLNVAL); "
                    "removed from the poll set",
                    e->handle, e->tag, e->fd);
            continue;
        }
        if (pfd[k].revents & (POLLIN | POLLERR | POLLHUP)) {
            /* A pending socket error is consumed only by a receive; draining
             * on POLLIN alone would spin. Hard errors are ignored, as on
             * Linux: the network monitor owns drop detection. */
            (void)mqvpn_bind_posix_path_drain(e->ctx, client, e->handle,
                                              REACTOR_DRAIN_BUDGET);
            drains++;
        }
    }
    if (tun_slot >= 0 && pfd[tun_slot].revents) {
        if (pfd[tun_slot].revents & POLLNVAL) {
            LOG_WRN("android-reactor: tun fd %d is not open (POLLNVAL); native TUN uplink off",
                    r->tun_fd);
            r->tun_fd = -1;
        } else if (pfd[tun_slot].revents & POLLIN) {
            if (drain_tun(r, client) > 0) drains++;
        }
    }
    for (int k = 0; k < ns; k++) {
        short rv = pfd[stream_base + k].revents;
        if (rv && mqvpn_client_stream_on_ready(client, sp[k].fd, rv)) drains++;
    }
    if (pfd[n].revents & POLLIN) {
        consume_wake(r);
        if (woken) *woken = 1;
    }
    return drains;
}

int
mqvpn_android_reactor_wait(mqvpn_android_reactor_t *r, mqvpn_client_t *client,
                           int timeout_ms)
{
    struct timespec ts = {.tv_sec = timeout_ms / 1000, .tv_nsec = (long)(timeout_ms % 1000) * 1000000L};
    return reactor_wait_ts(r, client, timeout_ms < 0 ? NULL : &ts, NULL);
}

static uint64_t
mono_us(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000u + (uint64_t)t.tv_nsec / 1000u;
}

static int
has_bad_fd(const mqvpn_android_reactor_t *r)
{
    for (int i = 0; i < MQVPN_MAX_PATHS; i++)
        if (r->e[i].state == MQVPN_REACTOR_ENTRY_INVALID) return 1;
    return 0;
}

int
mqvpn_android_reactor_run(mqvpn_android_reactor_t *r, mqvpn_client_t *client, int budget_ms)
{
    if (!r || !client) return -1;
    const uint64_t end = mono_us() + (uint64_t)(budget_ms > 0 ? budget_ms : 1) * 1000u;
    int cycles = 0, due_streak = 0;
    for (;;) {
        mqvpn_client_tick(client);
        cycles++;
        if (has_bad_fd(r)) return cycles;

        mqvpn_interest_t it;
        memset(&it, 0, sizeof(it));
        it.struct_size = sizeof(it);
        if (mqvpn_client_get_interest(client, &it) != MQVPN_OK) return -1;
        int64_t wait_us;
        if (it.is_idle) {
            wait_us = (int64_t)it.next_timer_ms * 1000;
            due_streak = 0;
        } else if ((wait_us = mqvpn_client_next_timer_us(client)) > 0) {
            due_streak = 0;
        } else if (due_streak < MQVPN_REACTOR_DUE_STREAK) {
            wait_us = 0; /* due now: run it at once */
            due_streak++;
        } else {
            wait_us = MQVPN_REACTOR_DUE_BACKOFF_US; /* "due" forever must not spin a core */
            due_streak = 0;
        }

        uint64_t now = mono_us();
        if (now >= end) return cycles;
        if ((uint64_t)wait_us > end - now) wait_us = (int64_t)(end - now);
        struct timespec ts = {.tv_sec = (time_t)(wait_us / 1000000),
                              .tv_nsec = (long)(wait_us % 1000000) * 1000L};
        int woken = 0;
        if (reactor_wait_ts(r, client, &ts, &woken) < 0) return -1;
        if (woken) return cycles; /* the platform has work queued */
    }
}

mqvpn_path_handle_t
mqvpn_android_reactor_take_bad_fd(mqvpn_android_reactor_t *r)
{
    for (int i = 0; i < MQVPN_MAX_PATHS; i++) {
        if (r->e[i].state == MQVPN_REACTOR_ENTRY_INVALID) {
            r->e[i].state = MQVPN_REACTOR_ENTRY_DETACHED;
            return r->e[i].handle;
        }
    }
    return -1;
}

mqvpn_path_handle_t
mqvpn_android_reactor_add_path(mqvpn_android_reactor_t *r, mqvpn_client_t *client, int fd,
                               const char *iface, int gso_policy, int gro_policy,
                               uint32_t path_flags)
{
    entry_t *e = NULL;
    for (int i = 0; i < MQVPN_MAX_PATHS; i++) {
        if (r->e[i].state == MQVPN_REACTOR_ENTRY_FREE) {
            e = &r->e[i];
            break;
        }
    }
    if (!e) {
        LOG_ERR("android-reactor: add_path(%s): table full", iface ? iface : "");
        return -1;
    }
    memset(e, 0, sizeof(*e));
    snprintf(e->tag, sizeof(e->tag), "%s", (iface && iface[0]) ? iface : "path");

    mqvpn_path_desc_t desc;
    memset(&desc, 0, sizeof(desc));
    desc.struct_size = sizeof(desc);
    snprintf(desc.iface, sizeof(desc.iface), "%s", iface ? iface : "");
    desc.flags = path_flags; /* MQVPN_PATH_FLAG_* */
    struct sockaddr_storage ss;
    socklen_t ss_len = sizeof(ss);
    if (getsockname(fd, (struct sockaddr *)&ss, &ss_len) == 0 &&
        ss_len <= sizeof(desc.local_addr)) {
        memcpy(desc.local_addr, &ss, ss_len);
        desc.local_addr_len = ss_len;
    } else {
        /* xquic learns the local address from the first packet instead. */
        LOG_WRN("android-reactor: add_path(%s): getsockname: %s", e->tag,
                strerror(errno));
    }

    mqvpn_bind_posix_opts_t bopts;
    memset(&bopts, 0, sizeof(bopts));
    bopts.struct_size = sizeof(bopts);
    bopts.udp_gso = gso_policy;
    bopts.udp_gro = gro_policy;
    bopts.socket_buf_bytes = 0; /* 0 = the bind's default 7 MiB request */
    snprintf(bopts.tag, sizeof(bopts.tag), "%s", e->tag);
    bopts.dont_fragment = mqvpn_client_pmtud_enabled(client);

    void *ctx = NULL;
    int brc = mqvpn_bind_posix_path_new(fd, &bopts, &ctx);
    if (brc != MQVPN_OK) {
        LOG_ERR("android-reactor: add_path(%s): transport setup failed: %s", e->tag,
                mqvpn_error_string(brc));
        memset(e, 0, sizeof(*e));
        return -1;
    }

    mqvpn_add_path_outcome_t outcome = MQVPN_ADD_PATH_OK;
    mqvpn_path_handle_t h =
        mqvpn_client_add_path(client, &desc, mqvpn_bind_posix_path_ops(), ctx, &outcome);
    if (h < 0) {
        LOG_ERR("android-reactor: add_path(%s): library refused the path", e->tag);
        mqvpn_bind_posix_path_free(ctx); /* add failed: still ours */
        memset(e, 0, sizeof(*e));
        return -1;
    }
    e->state = MQVPN_REACTOR_ENTRY_ATTACHED;
    e->fd = fd;
    e->handle = h;
    e->ctx = ctx;
    if (outcome != MQVPN_ADD_PATH_OK) {
        /* The ctx is library-owned now and the path is kept: the library's
         * retry timer or the platform's next Lost resolves it (the same
         * policy as the iOS PathBinder). */
        LOG_WRN("android-reactor: path[%" PRId64 "] (%s) activation outcome=%d, kept", h,
                e->tag, (int)outcome);
    }
    if (gro_policy) {
        if (mqvpn_bind_posix_path_gro_enabled(ctx)) {
            LOG_INF("udp-gro: enabled on path[%" PRId64 "]", h);
        } else {
            LOG_INF("udp-gro: unavailable on path[%" PRId64
                    "] (%s); receiving one datagram per syscall",
                    h, strerror(mqvpn_bind_posix_path_gro_errno(ctx)));
        }
    }
    return h;
}

int
mqvpn_android_reactor_remove_path(mqvpn_android_reactor_t *r, mqvpn_client_t *client,
                                  mqvpn_path_handle_t handle)
{
    entry_t *e = find_entry(r, handle);
    if (!e || e->state == MQVPN_REACTOR_ENTRY_POISONED) return MQVPN_ERR_INVALID_ARG;
    /* Every non-FREE state reaches the library: on the bad-fd chain this is
     * the call that moves the slot to CLOSED_DROPPED so the core stops
     * sending; the library ignores a repeat. */
    int rc = mqvpn_client_remove_path(client, handle);
    e->state = MQVPN_REACTOR_ENTRY_DETACHED;
    return rc;
}

int
mqvpn_android_reactor_path_released(mqvpn_android_reactor_t *r, mqvpn_client_t *client,
                                    mqvpn_path_handle_t handle)
{
    entry_t *e = find_entry(r, handle);
    if (!e || e->state != MQVPN_REACTOR_ENTRY_DETACHED) return MQVPN_ERR_INVALID_ARG;

    /* Read BEFORE the notification (the library finalises the ctx inside it)
     * and add only on MQVPN_OK, so a refused release cannot count twice at
     * the destroy-time harvest. */
    uint64_t rx_r, rx_d;
    read_rx(e, &rx_r, &rx_d);

    int rc = mqvpn_client_on_platform_path_released(client, handle);
    if (rc == MQVPN_OK) {
        r->rx_receives += rx_r;
        r->rx_datagrams += rx_d;
        LOG_INF("android-reactor: path[%" PRId64 "] (%s) released: receives=%" PRIu64
                " datagrams=%" PRIu64,
                handle, e->tag, rx_r, rx_d);
        memset(e, 0, sizeof(*e)); /* FREE; the library finalised the ctx */
        return MQVPN_OK;
    }
    if (rc == MQVPN_ERR_INVALID_ARG) {
        /* The library does not know a handle this table holds: ledger
         * corruption. Whether it still holds the ctx cannot be known here,
         * so the entry is never polled, dereferenced or reused again; the
         * caller ends the session (destroy clears the entry). */
        LOG_ERR("android-reactor: path[%" PRId64 "] (%s): unknown to the library; entry "
                "poisoned, session must end",
                handle, e->tag);
        e->state = MQVPN_REACTOR_ENTRY_POISONED;
        return MQVPN_REACTOR_POISONED;
    }
    LOG_WRN("android-reactor: path[%" PRId64
            "] (%s): path_released returned %s; transport "
            "stays library-owned",
            handle, e->tag, mqvpn_error_string(rc));
    return rc;
}

void
mqvpn_android_reactor_client_destroy(mqvpn_android_reactor_t *r, mqvpn_client_t *client)
{
    if (!client) {
        /* No client: nothing to harvest or destroy, the table is just cleared. */
        memset(r->e, 0, sizeof(r->e));
        r->rx_receives = 0;
        r->rx_datagrams = 0;
        return;
    }
    uint64_t receives = r->rx_receives, datagrams = r->rx_datagrams;
    for (int i = 0; i < MQVPN_MAX_PATHS; i++) {
        entry_t *e = &r->e[i];
        if (e->state == MQVPN_REACTOR_ENTRY_ATTACHED)
            e->state = MQVPN_REACTOR_ENTRY_DETACHED;
        if (e->state == MQVPN_REACTOR_ENTRY_DETACHED ||
            e->state == MQVPN_REACTOR_ENTRY_INVALID) {
            /* Still library-owned: readable now, dangling after destroy. */
            uint64_t rx_r, rx_d;
            read_rx(e, &rx_r, &rx_d);
            receives += rx_r;
            datagrams += rx_d;
        }
        /* POISONED: never dereferenced. */
    }
    LOG_INF(RX_LINE_FMT, receives, datagrams);
    mqvpn_client_destroy(client);  /* finalises every still-attached ctx */
    memset(r->e, 0, sizeof(r->e)); /* forget_all: no pointer is followed */
    r->rx_receives = 0;
    r->rx_datagrams = 0;
}

int
mqvpn_android_reactor_entry_state(const mqvpn_android_reactor_t *r,
                                  mqvpn_path_handle_t handle)
{
    const entry_t *e = find_entry((mqvpn_android_reactor_t *)r, handle);
    return e ? (int)e->state : -1;
}
