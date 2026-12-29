package kyo

import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import kyo.*
import kyo.Actor.Subject
import kyo.kernel.ArrowEffect
import kyo.kernel.ContextEffect
import scala.annotation.*
import scala.annotation.nowarn

/** An actor that processes messages asynchronously through a mailbox until completion or failure.
  *
  * WARNING: Actor is a low-level primitive with complex semantics. For most concurrent programming needs, consider using simpler primitives
  * like kyo.Async or kyo.Stream instead.
  *
  * Actors provide a message-based concurrency model where each instance:
  *   - Maintains a private mailbox for receiving messages
  *   - Processes messages sequentially in FIFO order
  *   - Can communicate with other actors by sending messages
  *   - Can maintain and modify internal state between messages
  *   - Can spawn new child actors
  *   - Completes with either a success value of type B or failure of type E
  *
  * Messages can be sent to an actor using its `subject` interface, which provides both fire-and-forget `send` operations and
  * request-response style `ask` operations. The actor processes these messages one at a time until it either successfully completes,
  * encounters an error, or is explicitly closed.
  *
  * Actors can form parent-child hierarchies where:
  *   - Parent actors can spawn and supervise child actors
  *   - Child actors inherit the resource scope of their parent
  *   - When a parent actor completes or fails, its children are automatically shut down
  *
  * Graceful shutdown can be initiated by:
  *   - Calling `close()` on the actor, which prevents new messages from being accepted
  *   - Allowing the actor to process any remaining messages in its mailbox
  *   - Awaiting the actor's completion via its `fiber` or `result`
  *
  * If an error of type E occurs during message processing and is not handled within the actor's implementation (via Abort), the actor will
  * fail and complete with that error. The actor's lifecycle can be monitored through its underlying `fiber`, or by awaiting its final
  * `result`.
  *
  * @tparam E
  *   The type of errors that can terminate the actor if not handled internally
  * @tparam A
  *   The type of messages this actor can receive
  * @tparam B
  *   The type of result this actor produces upon completion
  */
sealed abstract class Actor[+E, A, B](
    _subject: Subject[A],
    _fiber: Fiber[B, Abort[Closed | E]],
    _pending: Actor.PendingReplies
):

    /** Returns the message subject interface for sending messages to this actor.
      *
      * Messages sent through this subject will be queued in the actor's mailbox and processed sequentially in FIFO order.
      *
      * @return
      *   A Subject[A] that can be used to send messages to this actor
      */
    def subject: Subject[A] = _subject

    export _subject.send
    export _subject.trySend

    /** Sends a request and awaits the reply, completing even if the actor terminates first.
      *
      * Unlike the bare `Subject.ask`, this surfaces the actor's failure `E` or a panic when the actor ends before replying, instead of
      * collapsing to `Closed`. The caller is never stranded.
      */
    def ask[C](f: Subject[C] => A)(using frame: Frame): C < (Async & Abort[Closed | E]) =
        Promise.init[C, Abort[Closed]].map { reply =>
            _pending.awaitReply[C, E](reply, _subject.send(f(Subject.init(reply.asInstanceOf[Promise[C, Any]])))) {
                // The actor ended before replying (the sweep failed our reply with Closed): surface its
                // terminal outcome via a non-blocking poll of the actor fiber, which registers no interrupts
                // and so leaves the actor fiber untouched. An interruption (scope close / mailbox close)
                // reads as Closed from the caller's perspective; a genuine handler panic stays a panic.
                _fiber.poll.map {
                    case Present(Result.Success(_)) | Absent   => Abort.fail(Closed("Actor", frame))
                    case Present(Result.Failure(e))            => Abort.fail(e)
                    case Present(Result.Panic(_: Interrupted)) => Abort.fail(Closed("Actor", frame))
                    case Present(Result.Panic(ex))             => Abort.panic(ex)
                }
            }
        }

    /** Sends a request to a `respond` actor and awaits the reply, strand-safe via the lifecycle-aware [[ask]].
      *
      * Available only when the actor's message type `A` is an `Ask[Req, Resp]` envelope, witnessed by the `A =:= Actor.Ask[Req, Resp]`
      * evidence. It builds the envelope, wiring the framework's reply `Subject`, and delegates to the member `ask`. For
      * manually-constructed envelopes or non-`respond` actors, use the `ask` overload taking a `Subject[C] => A` builder directly.
      *
      * @param request
      *   The request payload to send to the actor
      * @tparam Req
      *   The request payload type sent to the actor
      * @tparam Resp
      *   The response type returned by the actor
      */
    def ask[Req, Resp](request: Req)(using frame: Frame, ev: A =:= Actor.Ask[Req, Resp]): Resp < (Async & Abort[Closed | E]) =
        ask[Resp](replyTo => ev.flip(Actor.Ask(request, replyTo)))

    /** The number of in-flight `ask` replies currently registered with this actor.
      *
      * Exposed for tests: it must be bounded by concurrent in-flight asks and must drop back to zero once they resolve, never growing with
      * the actor's lifetime.
      */
    private[kyo] def pendingReplies: Int = _pending.size

    /** Exposed for tests that need a handle to a specific reply, to observe it or complete it.
      */
    private[kyo] def inFlightReplies: Chunk[Promise[Any, Abort[Closed]]] = _pending.snapshot

    /** Returns the fiber executing this actor's message processing.
      *
      * The fiber completes when the actor finishes processing all messages and produces its final result. It will fail with Closed if the
      * actor's mailbox is closed, or with error E if an unhandled error occurs during message processing.
      *
      * @return
      *   A Fiber containing the actor's execution
      */
    def fiber: Fiber[B, Abort[Closed | E]] = _fiber

    /** Retrieves the final result of this actor.
      *
      * Waits for the actor to complete processing all messages and return its final value. Closing the mailbox signals end-of-stream to the
      * receive loop, so a behavior that consumes to end-of-stream (the receive combinators) completes with its final value B. Fails with error
      * E if an unhandled error occurs during message processing, or with Closed if the actor is closed while its behavior is mid-message and
      * does not resolve to a final value.
      *
      * @return
      *   The actor's final result of type B
      */
    def await(using Frame): B < (Async & Abort[Closed | E]) = fiber.get

    /** Closes the actor's mailbox, preventing it from receiving any new messages.
      *
      * When called, this method:
      *   - Prevents new messages from being sent to the actor
      *   - Returns any messages that were queued but not yet processed
      *   - Does not interrupt the processing of the current message if one is being handled
      *
      * The returned messages are complete: a send that was accepted is among them, and one that was refused never reached the mailbox.
      * Delivering that guarantee costs a suspension, because a send that began before this close can still be committing when it runs.
      *
      * An actor started with a `deadLetters` subject also routes the returned messages there. That routing does not depend on this caller
      * receiving them: an interrupt that discards the returned messages leaves the routed ones in place.
      *
      * @return
      *   A Maybe containing a sequence of any messages that were in the mailbox if the close is successful
      */
    def close(using Frame): Maybe[Seq[A]] < Async

    /** Closes the actor's mailbox, discarding any messages that were queued but not yet processed.
      *
      * The `Sync`-only counterpart to `close`, for callers that do not read the unprocessed messages. An actor started with a `deadLetters`
      * subject still routes them there.
      */
    def closeDiscard(using Frame): Unit < Sync

end Actor

object Actor:

    /** Per-actor registry of in-flight `ask` reply promises, used to keep `ask` strand-safe without leaking.
      *
      * Each `ask` registers its own reply promise here before awaiting and removes it once the reply resolves (the recipient replied, the
      * actor terminated, or the caller was interrupted), so the set is bounded by concurrently in-flight asks and never grows with the
      * actor's lifetime. A single termination sweep (installed once on the consumer fiber, not per ask) fails every still-registered reply
      * with `Closed` so no caller is stranded when the actor ends without replying. Completion is first-wins: a reply already completed by
      * the recipient ignores the sweep, and a reply the sweep fails ignores a late recipient.
      *
      * The `terminated` flag closes the add-after-termination race. A reply registered after the sweep snapshot would otherwise never be
      * failed: `Subject.ask` enqueues the request before this registry is even consulted, so a request can be accepted, the actor can
      * terminate and sweep, and only then does the reply get registered. The flag, set before the sweep iterates, lets such a late
      * registration fail its own reply immediately. Either the sweep sees the freshly added reply, or the registration self-fails.
      */
    final private[kyo] class PendingReplies:
        private val waiters = new CopyOnWriteArraySet[Promise[Any, Abort[Closed]]]
        // Unsafe: a plain synchronous flag, read/written from the Sync-only termination callback that
        // cannot suspend. Mirrors Channel's internal AtomicBoolean.Unsafe flags; no effect is observable.
        private val terminated: AtomicBoolean.Unsafe =
            import AllowUnsafe.embrace.danger
            AtomicBoolean.Unsafe.init(false)

        def size: Int = waiters.size

        def snapshot: Chunk[Promise[Any, Abort[Closed]]] =
            // toArray erases the element type; the set's declared type makes the cast safe
            Chunk.from(waiters.toArray()).asInstanceOf[Chunk[Promise[Any, Abort[Closed]]]]

        /** Fails every still-registered reply with `Closed`. Called once when the actor's consumer fiber ends. */
        def terminate(using frame: Frame)(using AllowUnsafe): Unit =
            terminated.set(true)
            // Unsafe: runs inside the fiber's Sync-only onComplete callback, which cannot suspend; each
            // completeDiscard is idempotent (first-wins) and the COWArraySet snapshot (toArray) is safe to iterate.
            val snapshot = waiters.toArray()
            var i        = 0
            while i < snapshot.length do
                // toArray erases element type; cast is safe given waiters' declared type
                snapshot(i).asInstanceOf[Promise[Any, Abort[Closed]]].unsafe.completeDiscard(Result.fail(Closed("Actor", frame)))
                i += 1
            end while
        end terminate

        /** Awaits a reply, completing even if the actor terminates first, with no per-ask accumulation.
          *
          * Registers the reply promise, runs `send`, then awaits `reply`. The termination sweep fails any still-registered reply with
          * `Closed`, so `reply.get` resolves whether the recipient replied or the actor ended first; `onTerminated` then interprets the
          * `Closed` (the bare subject collapses to `Closed`; `Actor.ask` refines to `E`/panic via the actor fiber). The reply is removed
          * from the registry when the await resolves, success or failure.
          *
          * @param reply
          *   The reply promise the recipient completes; the sweep fails it with `Closed` if the actor ends first
          * @param send
          *   The send action that enqueues the request; run after the reply is registered
          * @param onTerminated
          *   The continuation invoked when the actor ends before the reply arrives
          */
        def awaitReply[C, E](reply: Promise[C, Abort[Closed]], send: => Unit < (Async & Abort[Closed]))(
            onTerminated: => C < (Async & Abort[Closed | E])
        )(using frame: Frame): C < (Async & Abort[Closed | E]) =
            val entry                 = reply.asInstanceOf[Promise[Any, Abort[Closed]]]
            val register: Unit < Sync =
                Sync.Unsafe.defer {
                    discard(waiters.add(entry))
                    // Close the add-after-termination race: if the sweep already set the flag, fail our own
                    // reply so the terminated branch fires instead of awaiting a reply that never comes.
                    // Either the sweep sees this freshly added reply, or we self-fail. completeDiscard is
                    // first-wins, so a recipient that already replied is unaffected.
                    if terminated.get() then entry.unsafe.completeDiscard(Result.fail(Closed("Actor", frame)))
                    else ()
                }
            val awaited: C < (Async & Abort[Closed | E]) =
                Sync.ensure(Sync.defer(discard(waiters.remove(entry)))) {
                    // The sweep (or self-fail) turns a missing reply into a `Closed` failure on the reply
                    // promise; route only that `Closed` to `onTerminated`, leaving a caller interrupt
                    // (a panic) to propagate untouched.
                    Abort.recover[Closed](_ => onTerminated)(reply.get)
                }
            register.andThen(send).andThen(awaited)
        end awaitReply
    end PendingReplies

    /** The mailbox of an actor started with a dead-letter destination: the channel plus the routing of the messages still queued in it when
      * it closes.
      *
      * Several paths can close a mailbox: `Actor.close`, `Actor.closeDiscard`, the end of the consumer fiber, and the enclosing scope. The
      * channel hands its backlog to exactly one of them, so every path closes through this class and whichever wins routes the backlog,
      * once. An actor without a destination has no instance of this class and uses its channel directly.
      *
      * @param channel
      *   The channel holding the queued messages. Only the actor's consumer fiber takes from it
      * @param route
      *   Offers the messages left in the channel when it closes to the destination
      * @param routed
      *   Completed once the backlog has been offered
      */
    final private class DeadLetterMailbox[A](val channel: Channel[A], route: Seq[A] => Unit < Sync, routed: Promise[Unit, Any]):

        def close(using Frame): Maybe[Seq[A]] < Async =
            closeAndRoute.map(_.get)

        def closeDiscard(using Frame): Unit < Sync =
            closeAndRoute.unit

        /** Closes the mailbox and waits until its backlog has been routed, also when another path closed it first. */
        def release(using Frame): Unit < Async =
            closeAndRoute.andThen(routed.get)

        private def closeAndRoute(using Frame): Fiber[Maybe[Seq[A]], Any] < Sync =
            // Unsafe: the close and the registration of the routing share one step, so an interrupt cannot land between them and drop the
            // backlog. `uninterruptible` keeps an interrupted `close` caller from failing the promise the channel delivers the backlog to.
            Sync.Unsafe.defer {
                channel.unsafe.close().uninterruptible().map { backlog =>
                    // Ensured, so that `release` cannot wait forever on a routing that failed.
                    backlog.foreach(messages => Sync.Unsafe.evalOrThrow(Sync.ensure(routed.completeUnitDiscard)(route(messages))))
                    backlog
                }.safe
            }
    end DeadLetterMailbox

    private object DeadLetterMailbox:

        /** Creates a mailbox that routes its backlog to `deadLetters` under the context regions live here.
          *
          * The routing runs wherever the channel hands over its backlog: a finalizer, or whichever fiber completes the close. The kernel
          * evaluates both on a stack of their own, so a `Local` bound around the actor would read as its default there. The context is
          * captured once, at creation, as `Scope.Finalizer.init` does for its drain.
          */
        def init[A](capacity: Int, deadLetters: Subject[A])(using Frame): DeadLetterMailbox[A] < (Scope & Sync) =
            val crossing = summon[Isolate[Any, Sync, Any]].crossing
            crossing.capture { context =>
                // Released through this class rather than through Channel.init's own finalizer, which would drop the backlog if it closed the
                // channel first.
                Scope.acquireRelease {
                    for
                        channel <- Channel.initUnscoped[A](capacity, Access.MultiProducerSingleConsumer)
                        routed  <- Promise.init[Unit, Any]
                    yield new DeadLetterMailbox[A](channel, messages => crossing.run(context, offerAll(deadLetters, messages)), routed)
                }(_.release)
            }
        end init

        /** Offers each message with `trySend`, so routing is a `Sync` step that a finalizer can run and that a full destination cannot stall.
          */
        private def offerAll[A](deadLetters: Subject[A], messages: Seq[A])(using Frame): Unit < Sync =
            Kyo.foreachDiscard(messages) { message =>
                Abort.run[Closed](Sync.defer(deadLetters.trySend(message))).map {
                    case Result.Panic(ex) => Log.error("Actor dead letter delivery failed", ex)
                    case _                => Kyo.unit // Best effort: a full or closed destination does not receive the message
                }
            }
    end DeadLetterMailbox

    /** Default mailbox capacity for actors.
      *
      * This value can be configured through the system property "kyo.actor.capacity.default". If not specified, it defaults to 128
      * messages.
      */
    val defaultCapacity =
        import AllowUnsafe.embrace.danger
        given Frame = Frame.internal
        Sync.Unsafe.evalOrThrow(System.property[Int]("kyo.actor.capacity.default", 128))
    end defaultCapacity

    /** The execution context for actor behaviors, providing the essential capabilities for actor-based concurrency.
      *
      * Actor.Context is a combination of five foundational effect types that together create the environment in which actor behaviors
      * operate:
      *
      *   - [[Poll]]: Allows receiving and processing messages from the actor's mailbox. Used by `receiveAll`, `receiveMax`, and
      *     `receiveLoop` methods.
      *   - [[Env[Subject[A]]]]: Provides access to the actor's own subject, enabling self-reference and communication with itself. Used by
      *     `self` and `selfWith` methods.
      *   - [[Abort[Closed]]]: Supports handling of mailbox closure situations with the specialized Closed error type. Triggered when
      *     `close` is called on the actor.
      *   - [[Scope]]: Enables proper management and cleanup of acquired resources. Used within the actor implementation for mailbox cleanup
      *     and for maintaining actor hierarchies where child actors are automatically cleaned up when their parent completes or fails.
      *   - [[Async]]: Provides asynchronous execution capabilities. Used to run the actor's processing loop concurrently.
      *
      * @tparam A
      *   The type of messages this actor context can process
      */
    opaque type Context[A] <: Poll[A] & Env[Subject[A]] & Abort[Closed] & Scope & Async =
        Poll[A] & Env[Subject[A]] & Abort[Closed] & Scope & Async

    /** Retrieves the current actor's Subject from the environment.
      *
      * This method is designed be called within an Actor.run body, where the type parameter A matches the Poll message type of that Actor.
      *
      * @tparam A
      *   The type of messages the Subject can receive - should match the Actor's Poll type
      * @return
      *   A Subject[A] representing the current actor's message interface
      */
    def self[A](using Frame, Tag[Subject[A]]): Subject[A] < Context[A] =
        Env.get

    /** Retrieves the current actor's Subject from the environment and applies a function to it.
      *
      * This method is designed to be called within an Actor.run body, providing a convenient way to access the actor's Subject and perform
      * operations on it in a single call.
      *
      * @param f
      *   A function that takes the actor's Subject and returns a value of type B with effects S
      * @tparam A
      *   The type of messages the Subject can receive - should match the Actor's Poll type
      * @return
      *   The result of applying function f to the actor's Subject
      */
    def selfWith[A](using Frame)[B, S](f: Subject[A] => B < S)(using Tag[Subject[A]]): B < (Context[A] & S) =
        Env.use(f)

    /** Sends a message to the actor designated as the current subject in the environment.
      *
      * This method is designed be called within an Actor.run body and to re-enqueue messages for later processing by the actor itself.
      *
      * @param msg
      *   The message to re-enqueue
      * @tparam A
      *   The type of the message
      * @return
      *   An effect representing the message enqueuing
      */
    def reenqueue[A](msg: A)(using Frame, Tag[Subject[A]]): Unit < Context[A] =
        Env.use[Subject[A]](_.send(msg))

    /** Subscribes the current actor to a Hub, funneling each published event into the actor's own mailbox.
      *
      * Uses the default listener buffer size (`Hub.DefaultBufferSize`) and accepts all events. Delegates to the canonical
      * `subscribe(hub, bufferSize, filter)(adapt)`, which describes the pump mechanics and the single-consumer guarantee.
      *
      * @param hub
      *   The Hub to subscribe to
      * @param adapt
      *   Maps a hub event to the actor's message type
      * @tparam A
      *   The actor's message type
      * @tparam E
      *   The hub's event type
      */
    def subscribe[A](using Frame, Tag[Subject[A]])[E](hub: Hub[E])(adapt: E => A): Unit < Context[A] =
        subscribe(hub, Hub.DefaultBufferSize, (_: E) => true)(adapt)

    /** Subscribes the current actor to a Hub with a custom listener buffer size.
      *
      * Behaves identically to `subscribe(hub)(adapt)` but creates the listener with the given `bufferSize` instead of the default.
      *
      * @param hub
      *   The Hub to subscribe to
      * @param bufferSize
      *   The capacity of the listener's private buffer
      * @param adapt
      *   Maps a hub event to the actor's message type
      * @tparam A
      *   The actor's message type
      * @tparam E
      *   The hub's event type
      */
    def subscribe[A](using Frame, Tag[Subject[A]])[E](hub: Hub[E], bufferSize: Int)(adapt: E => A): Unit < Context[A] =
        subscribe(hub, bufferSize, (_: E) => true)(adapt)

    /** Subscribes the current actor to a Hub, delivering only events that satisfy `filter`.
      *
      * Behaves identically to `subscribe(hub)(adapt)` but creates the listener with a filter predicate applied at the hub level, so
      * non-matching events are discarded before reaching the listener's buffer. Note: when `E` is `Int`, `subscribe(hub, n)` selects the
      * `bufferSize` overload, so pass the filter as a lambda to reach this one.
      *
      * @param hub
      *   The Hub to subscribe to
      * @param filter
      *   Predicate applied to each hub event; only matching events are forwarded
      * @param adapt
      *   Maps a hub event to the actor's message type
      * @tparam A
      *   The actor's message type
      * @tparam E
      *   The hub's event type
      */
    def subscribe[A](using Frame, Tag[Subject[A]])[E](hub: Hub[E], filter: E => Boolean)(adapt: E => A): Unit < Context[A] =
        subscribe(hub, Hub.DefaultBufferSize, filter)(adapt)

    /** Subscribes the current actor to a Hub with a custom buffer size and filter predicate.
      *
      * This is the canonical overload: all other `subscribe` variants delegate here. A Scope-managed listener is created with `bufferSize`
      * and `filter`; an enqueue-only pump fiber forwards each matching event, mapped through `adapt`, into the actor via its subject. The
      * pump is a producer only: the actor keeps a single consumer, so serialized mailbox processing is unchanged. The pump stops when the
      * hub/listener or the actor's mailbox closes.
      *
      * @param hub
      *   The Hub to subscribe to
      * @param bufferSize
      *   The capacity of the listener's private buffer
      * @param filter
      *   Predicate applied to each hub event; only matching events are forwarded
      * @param adapt
      *   Maps a hub event to the actor's message type
      * @tparam A
      *   The actor's message type
      * @tparam E
      *   The hub's event type
      */
    def subscribe[A](using
        Frame,
        Tag[Subject[A]]
    )[E](hub: Hub[E], bufferSize: Int, filter: E => Boolean)(adapt: E => A): Unit < Context[A] =
        for
            self     <- Actor.self[A]
            listener <- hub.listen(bufferSize, filter)
            _        <- Fiber.init {
                Loop.foreach {
                    Abort.run[Closed](listener.take).map {
                        case Result.Success(event) =>
                            Abort.run[Closed](self.send(adapt(event))).map {
                                case Result.Success(_) => Loop.continue
                                case Result.Failure(_) => Loop.done      // mailbox closed: stop cleanly
                                case Result.Panic(e)   => Abort.panic(e) // surface real failures
                            }
                        case Result.Failure(_) => Loop.done      // hub/listener closed: stop cleanly
                        case Result.Panic(e)   => Abort.panic(e) // surface real failures
                    }
                }
            }
        yield ()

    /** Receives and processes a single message from the actor's mailbox.
      *
      * This method polls for the next available message and applies the provided processing function. Message processing is done
      * sequentially, ensuring only one message is handled at a time. The result of the processing function is discarded.
      *
      * @param f
      *   The function to process each received message
      * @tparam A
      *   The type of messages being received
      */
    def receiveAll[A](using Frame)[S](f: A => Any < S)(using Tag[Poll[A]]): Unit < (Context[A] & S) =
        Poll.values[A](f)

    /** Receives and processes up to n messages from the actor's mailbox.
      *
      * This method polls for messages and applies the provided processing function to each one, up to the specified limit. Message
      * processing is done sequentially. The result of the processing function is discarded.
      *
      * @param max
      *   The maximum number of messages to process
      * @param f
      *   The function to process each received message
      * @tparam A
      *   The type of messages being received
      */
    def receiveMax[A](max: Int)[S](f: A => Any < S)(using Frame, Tag[Poll[A]]): Unit < (Context[A] & S) =
        Poll.values[A](max)(f)

    /** Receives and processes messages from the actor's mailbox in a loop until a termination condition is met.
      *
      * This method continuously polls for messages and applies the provided processing function to each one. The function returns a
      * Loop.Outcome that determines whether to continue processing more messages or stop.
      *
      * To control the loop:
      *   - Return `Loop.continue` to process the next message
      *   - Return `Loop.done` to stop processing and complete the receive loop
      *
      * Use this when you need fine-grained control over message processing termination conditions beyond what receiveAll or receiveMax
      * provide.
      *
      * @param f
      *   A function that processes each received message and returns a Loop.Outcome indicating whether to continue or stop
      * @tparam A
      *   The type of messages being received
      * @return
      *   An effect representing the message processing loop
      */
    def receiveLoop[A](using Frame)[S](f: A => Loop.Outcome[Unit, Unit] < S)(using Tag[Poll[A]]): Unit < (Context[A] & S) =
        Loop.foreach {
            Poll.one[A].map {
                case Absent     => Loop.done
                case Present(v) => f(v)
            }
        }

    /** Receives and processes messages from the actor's mailbox in a loop with a single state value.
      *
      * This method continuously polls for messages and applies the provided processing function to each one, maintaining a state value
      * between iterations. The function returns a Loop.Outcome that determines whether to continue processing more messages with an updated
      * state or stop with a final result.
      *
      * To control the loop:
      *   - Return `Loop.continue(newState)` to continue processing with an updated state
      *   - Return `Loop.done(finalState)` to stop processing and return the final state
      *
      * When the loop completes, the final state value is returned as the result.
      *
      * @param initialState
      *   The initial state value to use for the first message
      * @param f
      *   A function that processes each received message with the current state and returns a Loop.Outcome
      * @tparam A
      *   The type of messages being received
      * @return
      *   The final state value after the loop completes
      */
    def receiveLoop[A](
        using Frame
    )[State, S](state: State)(
        f: (A, State) => Loop.Outcome[State, State] < S
    )(using Tag[Poll[A]]): State < (Context[A] & S) =
        Loop(state) { state =>
            Poll.one[A].map {
                case Absent     => Loop.done(state)
                case Present(v) => f(v, state)
            }
        }

    /** Receives and processes messages from the actor's mailbox in a loop with two state values.
      *
      * This method continuously polls for messages and applies the provided processing function to each one, maintaining two state values
      * between iterations. The function returns a Loop.Outcome that determines whether to continue processing more messages with updated
      * states or stop with a final result.
      *
      * To control the loop:
      *   - Return `Loop.continue(newState1, newState2)` to continue processing with updated states
      *   - Return `Loop.done((finalState1, finalState2))` to stop processing and return the final states
      *
      * When the loop completes, the final state values are returned as a tuple.
      *
      * @param state1
      *   The first initial state value
      * @param state2
      *   The second initial state value
      * @param f
      *   A function that processes each received message with the current states and returns a Loop.Outcome
      * @tparam A
      *   The type of messages being received
      * @return
      *   A tuple containing the final state values after the loop completes
      */
    def receiveLoop[A](
        using Frame
    )[State1, State2, S](state1: State1, state2: State2)(
        f: (A, State1, State2) => Loop.Outcome2[State1, State2, (State1, State2)] < S
    )(using Tag[Poll[A]]): (State1, State2) < (Context[A] & S) =
        Loop(state1, state2) { (s1, s2) =>
            Poll.one[A].map {
                case Absent     => Loop.done((s1, s2))
                case Present(v) => f(v, s1, s2)
            }
        }

    /** Receives and processes messages from the actor's mailbox in a loop with three state values.
      *
      * This method continuously polls for messages and applies the provided processing function to each one, maintaining three state values
      * between iterations. The function returns a Loop.Outcome that determines whether to continue processing more messages with updated
      * states or stop with a final result.
      *
      * To control the loop:
      *   - Return `Loop.continue(newState1, newState2, newState3)` to continue processing with updated states
      *   - Return `Loop.done((finalState1, finalState2, finalState3))` to stop processing and return the final states
      *
      * When the loop completes, the final state values are returned as a tuple.
      *
      * @param state1
      *   The first initial state value
      * @param state2
      *   The second initial state value
      * @param state3
      *   The third initial state value
      * @param f
      *   A function that processes each received message with the current states and returns a Loop.Outcome
      * @tparam A
      *   The type of messages being received
      * @return
      *   A tuple containing the final state values after the loop completes
      */
    def receiveLoop[A](
        using Frame
    )[State1, State2, State3, S](state1: State1, state2: State2, state3: State3)(
        f: (A, State1, State2, State3) => Loop.Outcome3[State1, State2, State3, (State1, State2, State3)] < S
    )(using Tag[Poll[A]]): (State1, State2, State3) < (Context[A] & S) =
        Loop(state1, state2, state3) { (s1, s2, s3) =>
            Poll.one[A].map {
                case Absent     => Loop.done((s1, s2, s3))
                case Present(v) => f(v, s1, s2, s3)
            }
        }

    /** Receives and processes messages from the actor's mailbox in a loop with four state values.
      *
      * This method continuously polls for messages and applies the provided processing function to each one, maintaining four state values
      * between iterations. The function returns a Loop.Outcome that determines whether to continue processing more messages with updated
      * states or stop with a final result.
      *
      * To control the loop:
      *   - Return `Loop.continue(newState1, newState2, newState3, newState4)` to continue processing with updated states
      *   - Return `Loop.done((finalState1, finalState2, finalState3, finalState4))` to stop processing and return the final states
      *
      * When the loop completes, the final state values are returned as a tuple.
      *
      * @param state1
      *   The first initial state value
      * @param state2
      *   The second initial state value
      * @param state3
      *   The third initial state value
      * @param state4
      *   The fourth initial state value
      * @param f
      *   A function that processes each received message with the current states and returns a Loop.Outcome
      * @tparam A
      *   The type of messages being received
      * @return
      *   A tuple containing the final state values after the loop completes
      */
    def receiveLoop[A](
        using Frame
    )[State1, State2, State3, State4, S](state1: State1, state2: State2, state3: State3, state4: State4)(
        f: (A, State1, State2, State3, State4) => Loop.Outcome4[State1, State2, State3, State4, (State1, State2, State3, State4)] < S
    )(using Tag[Poll[A]]): (State1, State2, State3, State4) < (Context[A] & S) =
        Loop(state1, state2, state3, state4) { (s1, s2, s3, s4) =>
            Poll.one[A].map {
                case Absent     => Loop.done((s1, s2, s3, s4))
                case Present(v) => f(v, s1, s2, s3, s4)
            }
        }

    /** Envelope for a framework-owned request/reply actor created with `respond`.
      *
      * @param request
      *   The request payload
      * @param replyTo
      *   The reply Subject the framework sends the handler's result to
      */
    final case class Ask[Req, Resp](request: Req, replyTo: Subject[Resp])

    /** Runs the actor as a uniform request/reply function `Req => Resp`.
      *
      * The framework sends the handler's returned value as the reply, so a forgotten reply cannot strand a caller. The actor processes one
      * request at a time in FIFO order. A handler failure of type E or a panic terminates the actor; an in-flight caller observes it through
      * the lifecycle-aware [[Actor.ask]]. Model expected per-request errors in `Resp` (for example a `Result`) rather than aborting.
      *
      * @param handler
      *   Produces the reply for each request
      * @tparam Req
      *   The request type
      * @tparam Resp
      *   The single reply type for the whole actor
      */
    def respond[Req, Resp](using
        Frame
    )[S](handler: Req => Resp < S)(
        using Tag[Poll[Ask[Req, Resp]]]
    ): Unit < (Context[Ask[Req, Resp]] & S) =
        receiveLoop[Ask[Req, Resp]](msg => handler(msg.request).map(resp => msg.replyTo.send(resp).andThen(Loop.continue)))

    /** Runs the actor as a stateful request/reply loop, threading `State` across requests.
      *
      * The stateful analogue of `respond`: the handler receives each request with the current state and returns the reply plus the next
      * state; the framework sends the reply (so it cannot be forgotten) and continues with the next state. This gives the request/reply loop
      * local state and access to effects between requests without reaching for `Var`. The actor processes one request at a time in FIFO order
      * and runs until its mailbox closes. For early termination or to observe a final result, use [[receiveLoop]] with a manual reply via the
      * request's `replyTo`. A handler failure of type E or a panic terminates the actor; an in-flight caller observes it through the
      * lifecycle-aware [[Actor.ask]]. Model expected per-request errors in `Resp` (for example a `Result`) rather than aborting.
      *
      * @param state
      *   The initial state value to use for the first request
      * @param handler
      *   Produces the reply and the next state for each request from the request payload and the current state
      * @tparam Req
      *   The request type
      * @tparam Resp
      *   The single reply type for the whole actor
      * @tparam State
      *   The type of state threaded between requests
      * @return
      *   The final threaded `State`, the state after the last processed request, yielded when the mailbox closes
      */
    def respondLoop[Req, Resp, State](using
        Frame
    )[S](state: State)(
        handler: (Req, State) => (Resp, State) < S
    )(using Tag[Poll[Ask[Req, Resp]]]): State < (Context[Ask[Req, Resp]] & S) =
        receiveLoop[Ask[Req, Resp]](state) { (msg, st) =>
            handler(msg.request, st).map { case (resp, next) =>
                msg.replyTo.send(resp).andThen(Loop.continue(next))
            }
        }

    /** Creates and starts a new actor with default capacity from a message processing behavior.
      *
      * This is a convenience method that calls `run(defaultCapacity)(behavior)`. It creates an actor with the default mailbox capacity as
      * specified by `defaultCapacity`.
      *
      * @param behavior
      *   The behavior defining how messages are processed
      * @tparam E
      *   The type of errors that can occur
      * @tparam A
      *   The type of messages accepted
      * @tparam B
      *   The type of result produced
      * @tparam S
      *   Additional context effects required by the behavior
      * @return
      *   A new Actor instance in an async effect
      */
    def run[E, A: Tag, B, S](
        using Isolate[S, Sync, Any]
    )(behavior: B < (Context[A] & Abort[E] & S))(
        using
        Tag[Poll[A]],
        Tag[Emit[A]],
        Tag[Subject[A]],
        Frame
    ): Actor[E, A, B] < (Scope & Async & S) =
        run(defaultCapacity)(behavior)

    /** Creates and starts new actor from a message processing behavior.
      *
      * The behavior defines how messages are processed and can utilize several effects:
      *   - Poll[A]: For receiving messages from the actor's mailbox
      *   - Env[Subject[A]]: For accessing self-reference to send messages to self via Actor.reenqueue
      *   - Abort[E]: For handling potential errors during message processing
      *   - S: For any additional context effects needed by the behavior
      *
      * Message processing continues until either:
      *   - The behavior completes normally, producing a final result
      *   - The behavior explicitly stops polling for messages
      *   - An unhandled error of type E occurs during message processing
      *   - The actor's mailbox is closed
      *
      * Messages are processed sequentially in FIFO order, with the behavior having full control over when to receive the next message
      * through polling.
      *
      * @param capacity
      *   The maximum number of messages queued in the mailbox before `send` suspends its caller
      * @param behavior
      *   The behavior defining how messages are processed
      * @tparam E
      *   The type of errors that can occur
      * @tparam A
      *   The type of messages accepted
      * @tparam B
      *   The type of result produced
      * @tparam Ctx
      *   Additional context effects required by the behavior
      * @return
      *   A new Actor instance in an async effect
      */
    def run[E, A: Tag, B, S](
        using Isolate[S, Sync, Any]
    )(capacity: Int)(behavior: B < (Context[A] & Abort[E] & S))(
        using
        Tag[Poll[A]],
        Tag[Emit[A]],
        Tag[Subject[A]],
        Frame
    ): Actor[E, A, B] < (Scope & Async & S) =
        run(capacity, Subject.noop[A])(behavior)

    /** Creates and starts a new actor that routes the messages it leaves unprocessed to another subject.
      *
      * Messages are processed as described in `run(capacity)(behavior)`.
      *
      * Messages still queued when the actor ends are routed to `deadLetters`, in the order they were queued, however it ends: a close, a
      * result produced before the mailbox is empty, a failure of type E, a panic, an interrupt, or the end of the enclosing scope. Two kinds
      * of message are not routed: the one the actor had already taken from its mailbox, and one sent after the mailbox closed, which fails
      * its sender with `Closed`.
      *
      * Routing is best effort and never waits. Each message is offered with `trySend`, so a destination that is full or closed does not
      * receive it. Use a destination with room for the whole backlog, such as an unbounded queue, when every message matters.
      *
      * @param capacity
      *   The maximum number of messages queued in the mailbox before `send` suspends its caller
      * @param deadLetters
      *   Receives the messages left unprocessed when the actor ends. `Subject.noop` routes nothing
      * @param behavior
      *   The behavior defining how messages are processed
      * @tparam E
      *   The type of errors that can occur
      * @tparam A
      *   The type of messages accepted
      * @tparam B
      *   The type of result produced
      * @tparam S
      *   Additional context effects required by the behavior
      * @return
      *   A new Actor instance in an async effect
      */
    // The `Isolate` clause follows the parameters rather than leading them as in the overloads above: with both leading, the compiler
    // resolves `run(capacity, deadLetters)` to `run(behavior)` by adapting the two arguments into a tuple.
    def run[E, A: Tag, B, S](capacity: Int, deadLetters: Subject[A])(
        using Isolate[S, Sync, Any]
    )(behavior: B < (Context[A] & Abort[E] & S))(
        using
        Tag[Poll[A]],
        Tag[Emit[A]],
        Tag[Subject[A]],
        Frame
    ): Actor[E, A, B] < (Scope & Async & S) =
        // Create a bounded channel to serve as the actor's mailbox. Only an actor with a destination pays for the routing state.
        if deadLetters eq Subject.noop[A] then
            Channel.init[A](capacity, Access.MultiProducerSingleConsumer).map(start(_, Absent)(behavior))
        else
            DeadLetterMailbox.init(capacity, deadLetters).map(routing => start(routing.channel, Present(routing))(behavior))

    /** Starts the consumer of an already created mailbox. Every close goes through `routing` when there is one. */
    private def start[E, A: Tag, B, S](mailbox: Channel[A], routing: Maybe[DeadLetterMailbox[A]])(
        using Isolate[S, Sync, Any]
    )(behavior: B < (Context[A] & Abort[E] & S))(
        using
        Tag[Poll[A]],
        Tag[Emit[A]],
        Tag[Subject[A]],
        Frame
    ): Actor[E, A, B] < (Scope & Async & S) =
        def closeMailbox(using Frame): Unit < Sync = routing.fold(mailbox.closeDiscard)(_.closeDiscard)
        for
            pending <-
                // Per-actor registry of in-flight ask reply promises; entries are removed as each ask resolves
                // so the set is bounded by concurrent in-flight asks, never by the actor's lifetime. Suspended
                // because PendingReplies holds mutable state (a CopyOnWriteArraySet and an AtomicBoolean).
                Sync.defer(new PendingReplies)
            _subject =
                // Create the actor's message interface (Subject)
                // Messages sent through this subject are queued in the mailbox; the termination sweep fails
                // any outstanding reply with Closed, so an ask caller is never stranded
                new Subject[A]:
                    def send(message: A)(using Frame): Unit < (Async & Abort[Closed])      = mailbox.put(message)
                    def trySend(message: A)(using Frame): Boolean < (Sync & Abort[Closed]) = mailbox.offer(message)
                    override private[kyo] def awaitReply[C](reply: Promise[C, Any])(using frame: Frame): C < (Async & Abort[Closed]) =
                        // Subject.ask has already sent, so no send action here. The bare subject contract only
                        // distinguishes "replied" from "recipient closed": the sweep failing our reply (the
                        // onTerminated branch) reads as Closed.
                        pending.awaitReply[C, Closed](reply.asInstanceOf[Promise[C, Abort[Closed]]], Kyo.unit) {
                            Abort.fail(Closed("Actor", frame))
                        }
            _consumer <-
                Loop(behavior) { b =>
                    Poll.runFirst(b).map {
                        case Left(r) =>
                            Loop.done(r)
                        case Right(cont) =>
                            // A graceful mailbox close signals end-of-stream: feed Absent so the behavior's poll
                            // resolves to its natural completion (the loop combinators yield their final state),
                            // rather than aborting the actor with Closed. A present message continues the loop.
                            Abort.run[Closed](mailbox.take).map {
                                case Result.Success(v) => Loop.continue(cont(Maybe(v)))
                                case Result.Failure(_) => Loop.continue(cont(Absent))
                                case Result.Panic(e)   => Abort.panic(e)
                            }
                    }
                }.handle(
                    Sync.ensure(closeMailbox), // Close the mailbox when the behavior ends, ahead of the resources it used
                    Env.run(_subject),         // Provide the actor's Subject to the environment so it can be accessed via Actor.self
                    Scope.run,                 // Close used resources
                    // Outermost, so a fiber interrupted before `Scope.run` reaches the behavior still routes its backlog, and does so before
                    // it completes
                    consumer => routing.fold(consumer)(mailbox => Sync.ensure(mailbox.closeDiscard)(consumer)),
                    Fiber.init // Start the actor's processing loop in an async context
                )
            _ <-
                // Single termination hook (installed once, not per ask): sweep the pending registry so every outstanding ask completes
                // when the actor's consumer fiber ends. A plain mailbox is closed here too, for a fiber interrupted before it reached the
                // finalizer above; one with a destination is already closed by then.
                _consumer.onComplete { _ =>
                    // Unsafe: one step for the close and the sweep, so the end of a plain actor evaluates no more suspensions than before.
                    Sync.Unsafe.defer {
                        if routing.isEmpty && !mailbox.unsafe.closed() then discard(mailbox.unsafe.close())
                        pending.terminate
                    }
                }
        yield new Actor[E, A, B](_subject, _consumer, pending):
            def close(using Frame)        = routing.fold(mailbox.close)(_.close)
            def closeDiscard(using Frame) = closeMailbox
        end for
    end start

    /** Interface for sending messages to a recipient.
      *
      * A Subject represents any entity that can receive messages. While commonly used with actors, it can be used with any
      * message-processing system.
      *
      * @tparam A
      *   The type of messages that can be sent
      */
    sealed abstract class Subject[A]:

        /** Sends a message to the recipient.
          *
          * This method guarantees delivery of the message if the recipient is available, potentially by asynchronously blocking until the
          * message can be processed. It represents a "reliable send" operation that will wait as needed to ensure delivery.
          *
          * Depending on the implementation, the message might be processed synchronously or asynchronously. In actor systems, messages are
          * typically queued in a mailbox and processed in FIFO order.
          *
          * @param message
          *   The message to send
          * @return
          *   An async effect representing the sending of the message
          */
        def send(message: A)(using Frame): Unit < (Async & Abort[Closed])

        /** Attempts to send a message to the recipient without blocking.
          *
          * This is a non-blocking alternative to `send`. It immediately returns a boolean indicating whether the message was successfully
          * delivered. If the recipient cannot immediately accept the message (e.g., due to capacity constraints), this method returns false
          * rather than waiting.
          *
          * This method is useful when you want to avoid blocking the current fiber when the recipient cannot immediately accept the message.
          *
          * @param message
          *   The message to send
          * @return
          *   true if the message was successfully sent, false if the recipient couldn't accept it immediately
          */
        def trySend(message: A)(using Frame): Boolean < (Sync & Abort[Closed])

        /** Awaits the reply for an `ask`. Default: wait for the reply promise.
          *
          * The actor mailbox subject overrides this to also complete when the actor terminates without replying, so a caller is never
          * stranded. A bare sink (channel, queue, hub, promise, custom) has no recipient-terminated signal, so the default simply waits.
          */
        private[kyo] def awaitReply[B](reply: Promise[B, Any])(using Frame): B < (Async & Abort[Closed]) =
            reply.get

        /** Sends a message and waits for a response.
          *
          * This method implements the request-response pattern by automatically creating a temporary reply channel. It's useful when you
          * need to get a response back after sending a message.
          *
          * For example, with a message type like:
          *
          * case class GetData(id: Int, replyTo: Subject[ResponseData])
          *
          * You can use:
          *
          * subject.ask(GetData(123, _))
          *
          * The returned type (ResponseData) is determined by the reply channel type in the message.
          *
          * @param f
          *   A function that takes a reply Subject[B] and returns the message to send
          * @tparam B
          *   The type of response expected
          * @return
          *   The response of type B
          */
        def ask[B](f: Subject[B] => A)(using Frame): B < (Async & Abort[Closed]) =
            Promise.init[B, Any].map(promise => send(f(Subject.init(promise))).andThen(awaitReply(promise)))

        /** Adapts this sink to accept a different message type.
          *
          * `Subject` is a write-only sink, so it is contravariant in its message type: `contramap` adapts the input through `f`. There is no
          * lawful `map`, because producing a sink that accepts `B` would require `B => A`, not `A => B` (`send` returns no value to map over).
          *
          * The result is a send-only view: `ask` on it uses the default reply-wait, not a lifecycle-aware one, so use the original handle
          * when you need a strand-safe `ask`.
          *
          * @param f
          *   Maps a `B` to this sink's message type `A`
          * @tparam B
          *   The message type of the adapted sink
          */
        def contramap[B](f: B => A): Subject[B] =
            Subject.init(
                send = b => this.send(f(b)),
                trySend = b => this.trySend(f(b))
            )

    end Subject

    object Subject:

        private val _noop =
            init(
                send = _ => (),
                trySend = _ => false
            )

        /** Creates a no-operation Subject that discards all messages.
          *
          * This Subject implementation ignores any messages sent to it and performs no action. It can be useful for testing, as a
          * placeholder, or when you need to explicitly discard messages.
          *
          * @tparam A
          *   The type of messages this Subject can receive (and discard)
          * @return
          *   A Subject[A] that discards all messages
          */
        def noop[A]: Subject[A] = _noop.asInstanceOf[Subject[A]]

        /** Creates a Subject that completes a Promise with each received message.
          *
          * This method creates a Subject that will attempt to complete the provided Promise with any message it receives. The Promise is
          * completed with a successful Result containing the message.
          *
          * Important: Only the first message sent to this Subject will successfully complete the Promise. Any subsequent messages will
          * result in an `Abort[Closed]` effect, indicating that the Subject is closed (since the Promise can only be completed once).
          *
          * @param promise
          *   The Promise to complete when messages are received
          * @tparam E
          *   The error type of the Promise
          * @tparam A
          *   The type of messages this Subject can receive
          * @return
          *   A Subject[A] that completes the Promise with the first received message and aborts with Closed for subsequent messages
          */
        def init[A](promise: Promise[A, Any])(using frame: Frame): Subject[A] =
            def tryComplete(r: A) =
                Abort.unless(promise.complete(Result.succeed(r)))(Closed("Subject", frame))
            init(
                send = tryComplete,
                trySend = tryComplete(_).andThen(true)
            )
        end init

        /** Creates a Subject that puts received messages into a Channel.
          *
          * This method creates a Subject that will put any message it receives into the provided Channel. The `send` operation uses the
          * Channel's blocking `put` method, while `trySend` uses the non-blocking `offer` method.
          *
          * @param channel
          *   The Channel to put messages into
          * @tparam A
          *   The type of messages this Subject can receive
          * @return
          *   A Subject[A] that puts received messages into the Channel
          */
        def init[A](channel: Channel[A]): Subject[A] =
            init(
                send = channel.put,
                trySend = channel.offer
            )

        /** Creates a Subject that adds received messages to an Unbounded Queue.
          *
          * This method creates a Subject that will add any message it receives into the provided Unbounded Queue. The `send` operation uses
          * the Queue's `add` method, while `trySend` also uses `add` and always returns true since unbounded queues never reject messages.
          *
          * @param queue
          *   The Unbounded Queue to add messages into
          * @tparam A
          *   The type of messages this Subject can receive
          * @return
          *   A Subject[A] that adds received messages into the Unbounded Queue
          */
        def init[A](queue: Queue.Unbounded[A]): Subject[A] =
            init(
                send = queue.add,
                trySend = queue.add(_).andThen(true)
            )

        /** Creates a Subject that publishes received messages to a Hub.
          *
          * The `send` operation uses the Hub's blocking `put`, while `trySend` uses the non-blocking `offer`. This is the publish side of
          * actor pub/sub: any number of listeners created with `hub.listen` observe each published message.
          *
          * @param hub
          *   The Hub to publish messages to
          * @tparam A
          *   The type of messages this Subject can receive
          * @return
          *   A Subject[A] that publishes received messages to the Hub
          */
        def init[A](hub: Hub[A]): Subject[A] =
            init(
                send = hub.put,
                trySend = hub.offer
            )

        /** Creates a custom Subject by directly specifying its send and trySend behaviors.
          *
          * This is a lower-level constructor that allows direct implementation of a Subject's behavior through its send and trySend
          * operations. It's primarily intended for implementing custom Subject types with specific message handling logic.
          *
          * @param send
          *   The implementation of send, handling reliable message delivery
          * @param trySend
          *   The implementation of trySend, handling non-blocking message delivery attempts
          * @tparam A
          *   The type of messages this Subject can receive
          * @return
          *   A new Subject with the specified behavior
          */
        inline def init[A](
            inline send: Frame ?=> A => Unit < (Async & Abort[Closed]),
            inline trySend: Frame ?=> A => Boolean < (Sync & Abort[Closed])
        ): Subject[A] =
            _init(send, trySend)

        @nowarn("msg=anonymous")
        // Indirection to avoid parameter shaddowing
        private inline def _init[A](
            inline _send: Frame ?=> A => Unit < (Async & Abort[Closed]),
            inline _trySend: Frame ?=> A => Boolean < (Sync & Abort[Closed])
        ): Subject[A] =
            new Subject[A]:
                def send(message: A)(using Frame)    = _send(message)
                def trySend(message: A)(using Frame) = _trySend(message)

    end Subject

end Actor
