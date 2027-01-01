package kyo.net.internal.transport

import kyo.*
import kyo.net.Connection
import kyo.net.NetTlsConfig
import kyo.scheduler.IOPromise

/** A TCP connection bundling handle, channels, and pumps.
  *
  * ## Architecture
  *
  * ```
  * Socket ←→ Driver ←→ Pumps ←→ Channels ←→ User code
  *                      ↑
  *                 Connection owns these
  * ```
  *
  * ## Lifecycle
  *
  *   1. `init()` creates channels and pumps
  *   2. `start()` starts the pumps (begins I/O)
  *   3. User reads from `inbound`, writes to `outbound`
  *   4. `close()` stops pumps and closes handle
  *
  * ## Backpressure
  *
  * Channel capacity controls backpressure. When inbound channel fills, ReadPump stops requesting reads, causing TCP flow control. When
  * outbound channel fills, writers block until WritePump drains data.
  */
final private[kyo] class Connection[Handle] private (
    val handle: Handle,
    private val driver: IoDriver[Handle],
    val inbound: Channel.Unsafe[Span[Byte]],
    val outbound: Channel.Unsafe[Span[Byte]],
    private val readPump: ReadPump[Handle],
    private val writePump: WritePump[Handle],
    private val state: AtomicRef.Unsafe[Connection.State],
    private val releasePromise: Promise.Unsafe[Unit, Any],
    private val closingPromise: Promise.Unsafe[Unit, Any],
    private val upgradeClaimed: AtomicBoolean.Unsafe,
    private val canRelease: () => Boolean,
    private val teardown: AtomicRef.Unsafe[Connection.Teardown],
    private val onClose: () => Unit,
    private val closeFlushGrace: Duration,
    private val clock: Clock
) extends kyo.net.Connection:

    // The close-flush grace timer of the close in progress, read cross-carrier by the WritePump's re-entry that disarms it.
    @volatile private var closeFlushTimer: Maybe[Fiber.Unsafe[Unit, Any]] = Absent

    /** The connection's close signal (see [[kyo.net.Connection.onClosing]]). Completed once in `closeFn`'s win-the-close branch. */
    private[kyo] def onClosing: Fiber.Unsafe[Unit, Any] = closingPromise

    /** Set after construction by the transport (the posix transport on JVM/Native, the Node transport on JS). Left uninitialized on platforms
      * without STARTTLS support.
      */
    // Set post-construction by the owning transport (a different package), so private[kyo] cross-package visibility is required;
    // @volatile because the write and the pump/caller reads happen on different carriers.
    @volatile private[kyo] var upgradeFn: Maybe[(NetTlsConfig, Frame) => Fiber.Unsafe[kyo.net.Connection, Abort[kyo.net.NetException]]] =
        Absent

    /** How to abandon the in-flight STARTTLS upgrade that owns this connection's fd. Installed by every transport that upgrades in place (the
      * posix transport on JVM/Native, the NIO transport on the JVM floor, the JS transport on Node) immediately BEFORE it calls
      * [[detachForUpgrade]], and read ONLY by [[close]], and only while the state is `Upgrading`. Left `Absent` on a connection that never
      * detaches.
      *
      * A detached connection's fd is deliberately kept open for the upgrade to reuse, so [[close]] cannot close it directly: the upgrade is
      * mid-handshake on that same fd, and closing it underneath would break a handshake that is about to succeed. The thunk instead hands the
      * close to the upgrade's own owner (its outcome promise), which releases the fd, and the TLS engine where the transport owns one, on
      * exactly the path a handshake failure already takes. When the upgrade has ALREADY settled, that promise is complete and the thunk is
      * inherently a no-op, so a close arriving after a successful upgrade leaves the fd the upgraded connection now owns untouched: the promise,
      * not this connection's state, is what discriminates a still-in-flight upgrade from a finished one.
      *
      * Armed before the detach so a `close()` that observes `Upgrading` always finds it installed (the volatile write happens-before the state
      * CAS the detach wins, and only the CAS winner publishes `Upgrading`). Follows the same arm-before-detach discipline as the posix handle's
      * `upgradeActive` window flag; [[claimUpgrade]] is what makes the at-most-one-upgrade assumption both arms rely on actually hold.
      */
    // Set post-construction by the owning transport (a different package), so private[kyo] cross-package visibility is required;
    // @volatile because the write and the closing caller's read happen on different carriers.
    @volatile private[kyo] var upgradeAbandon: Maybe[() => Unit] = Absent

    /** Win the right to run this connection's single STARTTLS upgrade. The arm-before-detach discipline ([[upgradeAbandon]], the posix
      * handle's upgrade-window flags) mutates shared state BEFORE [[detachForUpgrade]]'s CAS decides a winner, so a second `upgradeToTls`
      * call must be turned away before it can touch any of that state: an unconditional second arm would overwrite the in-flight upgrade's
      * abandon thunk with one over the loser's already-settled promise, permanently disarming `close()`'s only route to the first upgrade's
      * fd, and would re-arm handle state on a window it does not own. One-shot: the first caller wins and proceeds to the arm and the
      * detach; every later caller gets `false` and must fail typed (`NetAlreadyDetachedException`) without writing anything.
      */
    private[kyo] def claimUpgrade()(using AllowUnsafe): Boolean =
        upgradeClaimed.compareAndSet(false, true)

    /** Whether this connection was accepted by a listener (server origin) rather than initiated by `connect` (client origin). A STARTTLS
      * upgrade through the public `Transport.upgradeToTls` runs in the TLS role that matches the TCP origin: an accepted connection upgrades as
      * the TLS server, a connected one as the TLS client. The TCP and TLS roles always coincide for an in-place STARTTLS upgrade, so the origin
      * is the authoritative role source (a config heuristic, e.g. "has a cert+key therefore server", misclassifies a mutual-TLS client that
      * presents its own client certificate). The transport sets this at connection creation; it defaults to the client role.
      */
    @volatile private[kyo] var isServerOrigin: Boolean = false

    /** Set after construction by the transport for platforms that support TLS introspection (JVM, Native). Left Absent on platforms
      * without TLS introspection (JS).
      *
      * The transport installs a function that reads the cached cert hash (computed once at handshake completion on the engine-serialized
      * path) gated on [[isOpen]], NOT one that touches the TLS engine: `serverCertificateHash` runs on the caller's carrier, so a live engine
      * touch here would race the read/write engine ops the driver runs on its FIFO worker (concurrent `SSL` access on a native engine is
      * undefined behavior, and it could read a freed `ssl`). Caching the fixed-for-the-connection-lifetime hash makes this read synchronous and
      * engine-free.
      */
    @volatile private[kyo] var certHashFn: Maybe[() => Maybe[Span[Byte]]] = Absent

    /** Returns the RFC 5929 tls-server-end-point hash of the server's leaf certificate. Delegates to the
      * transport-installed certHashFn (a cache read gated on [[isOpen]]; see [[certHashFn]]), or returns Absent if not supported.
      */
    override def serverCertificateHash: Maybe[Span[Byte]] =
        certHashFn.map(fn => fn()).getOrElse(Absent)

    /** Set after construction by the transport for a TLS connection. Reads the handle's observed close signals (the peer's close_notify on the
      * read side vs a bare TCP FIN) to report the security-relevant close reason. Left Absent for a plaintext connection, which has no
      * close_notify exchange and reports the default [[kyo.net.Connection.Status.Active]].
      */
    @volatile private[kyo] var statusFn: Maybe[() => kyo.net.Connection.Status] = Absent

    /** How the inbound stream ended (RFC 8446 6.1 / RFC 5246 7.2.1). For a TLS connection this delegates to the transport-installed
      * [[statusFn]], which distinguishes an orderly close (the peer's authenticated close_notify was received) from a truncation (a bare
      * TCP FIN with no close_notify) and from a local close. For a plaintext connection (no `statusFn`) it reports
      * [[kyo.net.Connection.Status.Active]].
      */
    override def status: kyo.net.Connection.Status =
        statusFn.map(fn => fn()).getOrElse(kyo.net.Connection.Status.Active)

    /** Start the connection. Begins pumping data between socket and channels. Returns true when the Created -> Established CAS won and the
      * pumps started; false when the connection had already raced to a terminal or Upgrading state (see [[kyo.net.Connection.start]]).
      */
    private[kyo] def start()(using AllowUnsafe, Frame): Boolean =
        Log.live.unsafe.info(s"Connection starting")
        // Created -> Established: pumps begin I/O. A connection detached or closed before start
        // (CAS lost) stays in its terminal/Upgrading state and the pumps are not started; the
        // false return tells the caller not to hand the connection out as open.
        val won = state.compareAndSet(Connection.State.Created, Connection.State.Established)
        if won then
            readPump.start()
            writePump.start()
        won
    end start

    /** Check if connection is still open. */
    def isOpen(using AllowUnsafe): Boolean = state.get().isOpen

    private[kyo] def isReleased(using AllowUnsafe): Boolean = releasePromise.done()

    def released(using AllowUnsafe): Fiber.Unsafe[Unit, Any] = releasePromise

    private[kyo] def writeState(using AllowUnsafe): WriteState = writePump.current

    // Only an explicit owner close may abandon STARTTLS. The pump callbacks run during detach as well.
    def close()(using AllowUnsafe, Frame): Unit =
        beginClose(abortive = false)
        if state.get() == Connection.State.Upgrading then upgradeAbandon.foreach(abandon => abandon())
    end close

    def abort()(using AllowUnsafe, Frame): Unit =
        beginClose(abortive = true)
        if state.get() == Connection.State.Upgrading then upgradeAbandon.foreach(abandon => abandon())
    end abort

    private def beginClose(abortive: Boolean)(using AllowUnsafe, Frame): Unit =
        val started = state.compareAndSet(Connection.State.Established, Connection.State.Closing)
        if started || state.compareAndSet(Connection.State.Created, Connection.State.Closing) then
            // Closing inbound for writes preserves any bytes staged before EOF. Its consumer never gates socket release.
            closingPromise.completeUnitDiscard()
            discard(inbound.closeAwaitEmpty())
            if abortive then forceRelease()
            else
                discard(teardown.compareAndSet(Connection.Teardown.Live, Connection.Teardown.ReleaseRequested))
                discard(outbound.closeAwaitEmpty())
                // A take can already own the last span before its callback changes Idle to Flushing. Only TornDown
                // proves the write pump has finished. A connection closed before start has no pump to wait for.
                if !started || writePump.current == WriteState.TornDown then finishWrites()
                if closeFlushGrace.isFinite && draining then armCloseFlushGrace(writePump.current, driver.pendingWriteBytes(handle))
            end if
        else if state.get() == Connection.State.Closing then
            if abortive then forceRelease()
            else if writePump.current == WriteState.TornDown then finishWrites()
            else releaseHandle()
        end if
    end beginClose

    private def finishWrites()(using AllowUnsafe, Frame): Unit =
        if teardown.compareAndSet(Connection.Teardown.ReleaseRequested, Connection.Teardown.Draining) then
            driver.awaitWriteDrain(
                handle,
                () =>
                    if teardown.compareAndSet(Connection.Teardown.Draining, Connection.Teardown.AwaitingInFlight) then
                        disarmCloseFlushGrace()
                        releaseHandle()
            )
        else releaseHandle()
    end finishWrites

    private def draining(using AllowUnsafe): Boolean =
        teardown.get() match
            case Connection.Teardown.ReleaseRequested | Connection.Teardown.Draining => true
            case _                                                                   => false

    private def forceRelease()(using AllowUnsafe, Frame): Unit =
        import Connection.Teardown
        // Live is possible when an abort races the winner of the lifecycle CAS, before it publishes ReleaseRequested.
        if teardown.compareAndSet(Teardown.Live, Teardown.Aborting) ||
            teardown.compareAndSet(Teardown.ReleaseRequested, Teardown.Aborting) ||
            teardown.compareAndSet(Teardown.Draining, Teardown.Aborting) ||
            teardown.compareAndSet(Teardown.AwaitingInFlight, Teardown.Aborting)
        then
            discard(outbound.close())
            disarmCloseFlushGrace()
        end if
        releaseHandle()
    end forceRelease

    /** Upgrade this connection to TLS via the transport-provided upgrade function.
      *
      * Returns a Fiber.Unsafe that completes with the new TLS connection, or aborts [[kyo.net.NetException]] if the upgrade fails or is
      * unsupported on this platform.
      */
    private[net] def doUpgradeToTls(tls: NetTlsConfig, frame: Frame)(using
        AllowUnsafe
    ): Fiber.Unsafe[kyo.net.Connection, Abort[kyo.net.NetException]] =
        upgradeFn match
            case Present(fn) => fn(tls, frame)
            case Absent      =>
                given Frame = frame
                Fiber.Unsafe.fromResult(Result.fail(kyo.net.NetNotUpgradableException()))
    end doUpgradeToTls

    /** Detach the underlying handle for reuse in a TLS upgrade, WITHOUT closing the handle.
      *
      * Closes the inbound/outbound channels (causing pumps to stop) and cancels the driver registration, but does not call
      * `driver.closeHandle`. This leaves the underlying socket/fd open so the caller (NioTransport.upgradeToTls) can drive a TLS handshake
      * on the same channel and then create a new Connection over it.
      *
      * Returns any bytes that the ReadPump had already placed in the inbound channel but the caller had not yet consumed. These bytes are
      * raw ciphertext (for an upgrading plaintext connection) and must be fed to the TLS engine before registering for further socket
      * reads, so that no data is silently discarded.
      *
      * The caller is responsible for: (a) cancelling driver registrations before calling this, and (b) eventually closing the handle.
      *
      * This method is idempotent. On second call it returns Absent (channel was already closed).
      */
    def detachForUpgrade()(using AllowUnsafe, Frame): Fiber.Unsafe[Maybe[Chunk[Span[Byte]]], Any] =
        // Win the detach by CASing Established -> Upgrading: the Upgrading state keeps the fd open and
        // bars teardown, so the socket can be handed to the TLS upgrade. A second detach, or a detach
        // after a close already won, loses the CAS and returns Absent (idempotent), so the fd is never
        // double-handed-off.
        if state.compareAndSet(Connection.State.Established, Connection.State.Upgrading)
            || state.compareAndSet(Connection.State.Created, Connection.State.Upgrading)
        then
            // Close inbound and capture any bytes the ReadPump already staged but nobody consumed.
            // These are raw network bytes (TLS ciphertext) that the handshake engine needs.
            //
            // The capture is a handover rather than a return value because the driver is detached below, AFTER this line: a ReadPump
            // offer carrying the peer's first flight can still be committing right here. Missing it would strand the handshake waiting
            // for bytes that were read and dropped, so the result is delivered once that offer lands. The handover settles inline
            // whenever no offer is in flight, which is the ordinary case.
            val buffered = inbound.close()
            // The outbound close result is intentionally discarded: detachForUpgrade hands the fd to the TLS upgrade, so any queued outbound
            // bytes are abandoned by design (the upgrade re-drives the socket); unlike inbound, whose staged ciphertext the handshake needs.
            discard(outbound.close())
            // Fail pending I/O promises (causes pumps to see failure and exit teardown). Routed through driver.detachForUpgrade rather than
            // driver.cancel so a driver can keep its transport registration for the upgrade: the NIO driver keeps the SelectionKey (avoiding a
            // cancel+re-register race), while other drivers fall back to cancel. Intentionally does NOT call driver.closeHandle so the fd stays open.
            driver.detachForUpgrade(handle)
            releasePromise.completeUnitDiscard()
            buffered.map(_.map(Chunk.from(_)))
        else Fiber.Unsafe.fromResult(Result.succeed(Absent))
        end if
    end detachForUpgrade

    /** A parked pump or a driver tail can be the last outstanding write. Progress on either renews the window. */
    private def armCloseFlushGrace(seen: WriteState, pending: Int)(using AllowUnsafe, Frame): Unit =
        val timer = clock.unsafe.sleep(closeFlushGrace)
        closeFlushTimer = Present(timer)
        timer.onComplete { _ =>
            if draining then
                val now       = writePump.current
                val remaining = driver.pendingWriteBytes(handle)
                val stalled   = now.eq(seen) && remaining == pending &&
                    (now match
                        case WriteState.AwaitingWritable(_, _) | WriteState.Backpressured(_, _) | WriteState.TornDown => true
                        case _                                                                                        => false)
                if stalled then
                    Log.live.unsafe.debug(
                        s"close flush grace (${closeFlushGrace.show}) elapsed with no write progress on ${driver.handleLabel(handle)}, aborting"
                    )
                    forceRelease()
                else armCloseFlushGrace(now, remaining)
                end if
        }
        if !draining then disarmCloseFlushGrace()
    end armCloseFlushGrace

    private def disarmCloseFlushGrace()(using allow: AllowUnsafe, frame: Frame): Unit =
        closeFlushTimer.foreach(t => discard(t.interruptDiscard(Result.Panic(Interrupted(frame, "close flush finished")))))

    private def releaseHandle()(using AllowUnsafe, Frame): Unit =
        import Connection.Teardown
        val phase = teardown.get()
        if (phase == Teardown.Aborting || phase == Teardown.AwaitingInFlight) && canRelease() &&
            teardown.compareAndSet(phase, Teardown.Released)
        then
            state.set(Connection.State.Closed)
            driver.closeConnection(handle, phase == Teardown.Aborting, releasePromise)
            onClose()
        end if
    end releaseHandle

end Connection

private[kyo] object Connection:

    /** The named lifecycle state of a connection, held in one atomic cell and advanced by single-CAS
      * transitions (the kyo Queue/Gate lifecycle idiom).
      *
      * The lifecycle is one named state in one atomic cell. Naming the states makes each transition a
      * single CAS one carrier wins: the loser re-reads the winner's state rather than acting on a stale
      * field, so a check-one-field-act-on-another race is unrepresentable.
      *
      * Distinct from the public close-reason enum `kyo.net.Connection.Status`: this tracks the internal
      * open/upgrading/closing progression, not the close reason surfaced to a caller.
      *
      *   - [[State.Created]]: built, pumps not yet started.
      *   - [[State.Established]]: pumps running, normal I/O.
      *   - [[State.Upgrading]]: a STARTTLS detach won; the fd is kept open and NOT torn down (the connection is
      *     closed to its own pumps yet its socket lives on for the TLS upgrade). The fd is owned by that
      *     upgrade, so this state is terminal for the connection's OWN teardown path: `closeFn` never
      *     takes an Upgrading fd, and a `close()` is routed to the upgrade's owner to abandon it instead
      *     (see `Connection.upgradeAbandon`). It is NOT a state the connection ever leaves: a successful
      *     upgrade builds a fresh connection over the same fd rather than moving this one on.
      *   - [[State.Closing]]: a close was initiated; the outbound side is draining before teardown.
      *   - [[State.Closed]]: terminal; the handle has been released exactly once.
      */
    private[kyo] enum State derives CanEqual:
        case Created
        case Established
        case Upgrading
        case Closing
        case Closed

        /** Whether a connection in this state is still open. */
        def isOpen: Boolean = this match
            case Created | Established        => true
            case Upgrading | Closing | Closed => false
    end State

    /** The pump drains first, then the driver. Abort may bypass either stage. Released means the driver owns the final
      * close, whose completion is observable through the connection's release promise.
      */
    private[kyo] enum Teardown derives CanEqual:
        case Live, ReleaseRequested, Draining, AwaitingInFlight, Aborting, Released
    end Teardown

    /** Create a connection. Call start to run the pumps. */
    def init[Handle](
        handle: Handle,
        driver: IoDriver[Handle],
        channelCapacity: Int,
        grace: Duration = Duration.Infinity,
        closeFlushGrace: Duration = Duration.Infinity,
        onClose: () => Unit = () => (),
        canRelease: () => Boolean = () => true,
        clock: Clock = Clock.live
    )(using AllowUnsafe, Frame): Connection[Handle] =
        val inbound        = Channel.Unsafe.init[Span[Byte]](channelCapacity)
        val outbound       = Channel.Unsafe.init[Span[Byte]](channelCapacity)
        val state          = AtomicRef.Unsafe.init[Connection.State](Connection.State.Created)
        val teardown       = AtomicRef.Unsafe.init[Connection.Teardown](Connection.Teardown.Live)
        val closingPromise = Promise.Unsafe.initUninterruptible[Unit, Any]()
        val releasePromise = driver.initRelease(handle)

        // Pumps cannot run until start, after construction. A pump stopping during detach must never abandon the upgrade.
        var self: Connection[Handle] = null.asInstanceOf[Connection[Handle]]
        val closeFn: () => Unit      = () => self.beginClose(abortive = false)

        val readPump  = new ReadPump(handle, driver, inbound, closeFn, grace, clock)
        val writePump = new WritePump(handle, driver, outbound, closeFn, AtomicRef.Unsafe.init[WriteState](WriteState.Idle))

        self = new Connection(
            handle,
            driver,
            inbound,
            outbound,
            readPump,
            writePump,
            state,
            releasePromise,
            closingPromise,
            AtomicBoolean.Unsafe.init(false),
            canRelease,
            teardown,
            onClose,
            closeFlushGrace,
            clock
        )
        self
    end init

    /** Create a driverless in-memory connection over two pre-existing channels.
      *
      * Unlike [[init]], which always wires a driver and two pumps, this connection has neither: reads come straight from `inbound` and writes
      * go straight to `outbound`, so it backs piping and testing with no syscalls. It is a direct [[kyo.net.Connection]] rather than the
      * generic `Connection[Handle]` (which requires a driver), so there is no null driver. It does not support in-place STARTTLS: `upgradeToTls`
      * aborts `Closed` via the public path, and `detachForUpgrade` returns `Absent`.
      */
    def inMemory(
        inbound: Channel.Unsafe[Span[Byte]],
        outbound: Channel.Unsafe[Span[Byte]]
    )(using AllowUnsafe, Frame): kyo.net.Connection =
        val in         = inbound
        val out        = outbound
        val closedFlag = AtomicBoolean.Unsafe.init(false)
        // Uninterruptible for the same reason as the socket connection's signal: a waiter that gives up must not complete it.
        val closingPromise = Promise.Unsafe.initUninterruptible[Unit, Any]()
        new kyo.net.Connection:
            def inbound: Channel.Unsafe[Span[Byte]]     = in
            def outbound: Channel.Unsafe[Span[Byte]]    = out
            def isOpen(using AllowUnsafe): Boolean      = !closedFlag.get()
            def close()(using AllowUnsafe, Frame): Unit =
                // Close both channels; there is no driver to cancel or handle to close. Idempotent via the CAS.
                if closedFlag.compareAndSet(false, true) then
                    discard(in.close())
                    discard(out.closeAwaitEmpty())
                    closingPromise.completeUnitDiscard()
            def abort()(using AllowUnsafe, Frame): Unit =
                close()
                discard(out.close())
            def released(using AllowUnsafe): Fiber.Unsafe[Unit, Any] = closingPromise
            private[kyo] def onClosing: Fiber.Unsafe[Unit, Any]      = closingPromise
            // not upgradable: no driver or socket, so the answer is known immediately
            def detachForUpgrade()(using AllowUnsafe, Frame)            = Fiber.Unsafe.fromResult(Result.succeed(Absent))
            private[net] def start()(using AllowUnsafe, Frame): Boolean = true // no pumps; immediately usable
            // Plaintext, driverless connection: no peer certificate to hash and no close_notify exchange to observe.
            def serverCertificateHash: Maybe[Span[Byte]] = Absent
            def status: kyo.net.Connection.Status        = kyo.net.Connection.Status.Active
        end new
    end inMemory

    /** Allocate two unbounded channels and cross-wire them into a connected in-memory pair: each side's `outbound` is the other side's
      * `inbound`, so a write on one is readable on the other (the INMEM shape kyo-jsonrpc's `InMemoryTransport` uses).
      */
    def inMemoryPair()(using AllowUnsafe, Frame): (kyo.net.Connection, kyo.net.Connection) =
        val ab = Channel.Unsafe.init[Span[Byte]](Int.MaxValue)
        val ba = Channel.Unsafe.init[Span[Byte]](Int.MaxValue)
        (inMemory(inbound = ba, outbound = ab), inMemory(inbound = ab, outbound = ba))
    end inMemoryPair

end Connection
