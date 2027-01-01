/*
 * kyo_kqueue.c: kqueue shim, compiled where the binary links, like kyo_epoll.c.
 *
 * Binding libc directly let the build host's headers decide, so Linux-built
 * releases shipped throwing kqueue stubs to macOS. Off macOS/BSD every entry
 * point reports ENOSYS.
 *
 * Native links every module's C into one namespace, and kyo-http's kyo_tcp.c
 * already defines kyo_kqueue_create, so kqueue() wraps as kyo_kqueue_kqueue.
 */
#include "kyo_net_api.h"

#include <errno.h>

#if (defined(__APPLE__) || defined(__FreeBSD__) || defined(__OpenBSD__) || defined(__NetBSD__)) && __has_include(<sys/event.h>)

#include <sys/types.h>
#include <sys/event.h>
#include <time.h>
#include <unistd.h>

KYO_NET_API int kyo_kqueue_kqueue(void) {
    return kqueue();
}

KYO_NET_API int kyo_kqueue_kevent(
    int kq, const void* changelist, int nchanges, void* eventlist, int nevents, const void* timeout) {
    return kevent(
        kq,
        (const struct kevent*)changelist,
        nchanges,
        (struct kevent*)eventlist,
        nevents,
        (const struct timespec*)timeout);
}

KYO_NET_API int kyo_kqueue_close(int fd) {
    return close(fd);
}

#else

KYO_NET_API int kyo_kqueue_kqueue(void) {
    errno = ENOSYS;
    return -1;
}

KYO_NET_API int kyo_kqueue_kevent(
    int kq, const void* changelist, int nchanges, void* eventlist, int nevents, const void* timeout) {
    (void)kq;
    (void)changelist;
    (void)nchanges;
    (void)eventlist;
    (void)nevents;
    (void)timeout;
    errno = ENOSYS;
    return -1;
}

KYO_NET_API int kyo_kqueue_close(int fd) {
    (void)fd;
    errno = ENOSYS;
    return -1;
}

#endif
