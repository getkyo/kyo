package kyo.net.internal.posix

import kyo.AllowUnsafe
import kyo.Fiber
import kyo.ffi.Buffer
import kyo.ffi.Ffi

/** macOS/BSD kqueue bindings, productionized from the kyo-ffi-it `KqueueBindings`.
  *
  * Every method is part of the unsafe FFI tier and takes a trailing `(using AllowUnsafe)` clause. The `@Ffi.blocking` methods (`kevent`,
  * `close`) return a `Fiber.Unsafe[<value>, Any]`: on JVM/Native the blocking downcall runs synchronously on the calling carrier and the
  * result is wrapped in an already-completed fiber; on JS it is dispatched on a libuv worker and the fiber is genuinely pending. Callers must
  * AWAIT the fiber rather than assume completion.
  *
  * `struct timespec` is a codegen case class ([[Timespec]]), marshalled by value (the 16-byte flat layout is derived and self-checked at impl
  * class init). `struct kevent` is passed as a raw `Buffer[Byte]` changelist / eventlist (the kernel reads it through a `struct kevent*` cast,
  * so the binding only marshals the buffer as a pointer and never reads fields), encoded and decoded by the manual [[KEvent$]] codec. This
  * mirrors how the epoll arm marshals `struct epoll_event` as a `Buffer[Byte]`, and avoids the per-event `Long`-field boxing that a generic
  * `Buffer[KEvent]` round-trip through `StructLayout` incurs on the poll hot path (a JFR alloc profile pinpointed it). `kevent` takes the
  * changelist and eventlist `Buffer[Byte]`s (the standard register-and-poll pattern) plus a single [[Timespec]] timeout passed by reference.
  *
  * Every method resolves to a `kyo_kqueue_*` symbol in kyo-net's own `kyo_kqueue.c` shim, compiled where the binary links, so the target
  * platform decides rather than the host that published kyo. Off macOS/BSD the shim reports `ENOSYS`.
  */
private[net] trait KqueueBindings extends Ffi:

    /** `int kqueue(void)`. Returns the kqueue fd or -1 with `errno`. */
    def kqueue()(using AllowUnsafe): Ffi.Outcome[Int]

    /** `int kevent(int kq, const struct kevent* changelist, int nchanges, struct kevent* eventlist, int nevents, const struct timespec*
      * timeout)`. Submits `nchanges` interest changes and collects up to `nevents` ready events into `eventlist`, blocking up to `timeout`.
      * Returns the number of events placed in `eventlist`, 0 on timeout, -1 with `errno`. Blocking-annotated: the result is a `Fiber.Unsafe`
      * the caller must await. The changelist / eventlist are raw `Buffer[Byte]` regions of `KEvent.size`-byte elements, encoded and decoded by
      * the [[KEvent$]] codec; the kernel reads them through a `struct kevent*` cast so the binding marshals each as a pointer.
      */
    @Ffi.blocking
    def kevent(
        kq: Int,
        changelist: Buffer[Byte],
        nchanges: Int,
        eventlist: Buffer[Byte],
        nevents: Int,
        timeout: Timespec
    )(using AllowUnsafe): Fiber.Unsafe[Ffi.Outcome[Int], Any]

    /** Non-blocking synchronous companion of [[kevent]] for interest REGISTRATION only. A register-only `kevent` (a one-element changelist
      * with a zero `timeout`) never blocks: it applies the change and returns immediately. This overload omits `@Ffi.blocking`, so it returns
      * the rc inline (no `Fiber.Unsafe`) and an interest change is a single non-blocking syscall, not a carrier-parking blocking call that the
      * serial change worker would drain one await at a time (which collapses registration throughput under load). Bound to the same
      * `kyo_kqueue_kevent` symbol as [[kevent]] via the `symbols` remap. MUST be called only with `timeout == 0`: a non-zero timeout would
      * block, and on JS would freeze the event loop. The polling path (a non-zero timeout that genuinely waits for events) uses the
      * `@Ffi.blocking` [[kevent]].
      */
    def keventNow(
        kq: Int,
        changelist: Buffer[Byte],
        nchanges: Int,
        eventlist: Buffer[Byte],
        nevents: Int,
        timeout: Timespec
    )(using AllowUnsafe): Ffi.Outcome[Int]

    /** `int close(int fd)`. Releases the kqueue fd. Blocking-annotated: the result is a `Fiber.Unsafe` the caller must await. */
    @Ffi.blocking
    def close(fd: Int)(using AllowUnsafe): Fiber.Unsafe[Int, Any]

end KqueueBindings

private[net] object KqueueBindings extends Ffi.Config(
        library = "kyonet_posix_uring",
        // No `headers`: the probe runs on the build host and would bake its platform into the artifact.
        symbols = Map(
            "kqueue"    -> "kyo_kqueue_kqueue",
            "kevent"    -> "kyo_kqueue_kevent",
            "keventNow" -> "kyo_kqueue_kevent",
            "close"     -> "kyo_kqueue_close"
        ),
        // The shim is compiled into the Native binary, so there is no shared library to `-l`.
        nativeBundled = true
    )
