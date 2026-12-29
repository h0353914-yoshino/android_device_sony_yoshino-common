/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 *
 * The modem waits up to 20 seconds before every LTE attach until 3GPP profile 1
 * has been written since it booted. Android never writes it when the APN already
 * matches, so write the current PDP type back to it once per modem boot.
 */
#include <android/log.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <linux/qrtr.h>
typedef unsigned char u8;
static int fd; static struct sockaddr_qrtr dst; static unsigned txn;
static double up(void) { struct timespec t; clock_gettime(CLOCK_BOOTTIME, &t); return t.tv_sec + t.tv_nsec / 1e9; }
/* Returns the response length (TLVs start at b + 7), or -1 on timeout. */
static int req(unsigned msg, const u8 *tlv, int n, u8 *b, int cap) {
    u8 q[512]; unsigned id = ++txn; q[0] = 0; q[1] = id; q[2] = id >> 8; q[3] = msg; q[4] = msg >> 8; q[5] = n; q[6] = n >> 8; memcpy(q + 7, tlv, n);
    if (sendto(fd, q, 7 + n, 0, (void *)&dst, sizeof(dst)) != 7 + n) return -1;
    for (double e = up() + 5; up() < e;) {
        struct pollfd p = {fd, POLLIN, 0}; if (poll(&p, 1, 200) <= 0) continue;
        int r = recv(fd, b, cap, 0); if (r >= 7 && b[0] == 2 && (b[1] | b[2] << 8) == (int)id) return r;
    }
    return -1;
}
static const u8 *tlv(const u8 *b, int r, int t, int *len) {
    for (int o = 7; o + 3 <= r;) { int l = b[o + 1] | b[o + 2] << 8; if (o + 3 + l > r) break; if (b[o] == t) { *len = l; return b + o + 3; } o += 3 + l; }
    return 0;
}
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "modem_profile", __VA_ARGS__)
static int ok(const u8 *b, int r) { int l; const u8 *v = r > 0 ? tlv(b, r, 2, &l) : 0; return v && l >= 4 && !(v[0] | v[1]); }
/* Rewrites the PDP type only if the subscription really has profile 1. */
static void touch(int sub, int wait) {
    u8 b[4096], w[9]; int r, l;
    const u8 bind_[] = {1, 4, 0, (u8)sub, 0, 0, 0}, id[] = {1, 2, 0, 0, 1};
    fd = socket(42, SOCK_DGRAM, 0); if (fd < 0) return;
    for (double e = up() + wait; up() < e; usleep(200000)) {
        if (!ok(b, req(0xAF, bind_, 7, b, sizeof(b)))) continue;
        r = req(0x2B, id, 5, b, sizeof(b)); if (!ok(b, r)) continue;
        const u8 *p = tlv(b, r, 0x11, &l); if (!p || l != 1) break;
        int pdp = p[0]; memcpy(w, id, 5); w[5] = 0x11; w[6] = 1; w[7] = 0; w[8] = pdp;
        r = req(0x28, w, 9, b, sizeof(b));
        LOG("sub%d profile 1 rewritten (pdp type %d): %s", sub, pdp, ok(b, r) ? "ok" : "failed");
        close(fd); return;
    }
    LOG("sub%d no profile 1, skipped", sub); close(fd);
}
int main(void) {
    struct sockaddr_qrtr sq; socklen_t sl = sizeof(sq); struct qrtr_ctrl_pkt k, k0;
    int ls = socket(42, SOCK_DGRAM, 0);
    if (ls < 0 || getsockname(ls, (void *)&sq, &sl)) return 1;
    sq.sq_port = QRTR_PORT_CTRL; memset(&k, 0, sizeof(k)); k.cmd = QRTR_TYPE_NEW_LOOKUP; k.server.service = 1; k0 = k;
    if (sendto(ls, &k, sizeof(k), 0, (void *)&sq, sizeof(sq)) < 0) return 1;
    LOG("waiting for modem WDS");
    for (int heard = 0;;) {   /* WDS shows up again after every modem restart. */
        struct pollfd p = {ls, POLLIN, 0};
        if (poll(&p, 1, heard ? -1 : 1000) <= 0) {   /* The lookup is lost if the name service is not up yet. */
            if (!heard) sendto(ls, &k0, sizeof(k0), 0, (void *)&sq, sizeof(sq));
            continue;
        }
        if (recv(ls, &k, sizeof(k), 0) < (int)sizeof(k)) continue;
        heard = 1;
        if (k.cmd != QRTR_TYPE_NEW_SERVER || k.server.service != 1 || k.server.node != 0) continue;
        dst.sq_family = 42; dst.sq_node = 0; dst.sq_port = k.server.port; LOG("WDS up");
        touch(1, 15); touch(2, 2);
    }
}
