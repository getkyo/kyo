package kyo.internal

import java.nio.file.Files
import java.nio.file.Path as JPath
import kyo.*
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Makes an atomic replacement look atomic to the lookups of this process, on a system whose rename is not.
  *
  * Windows can answer "not found" for the target while a rename replaces it, although the target existed before the rename and
  * exists after it. A lookup that reports a miss while a replacement of the same file was running therefore waits for that
  * replacement to end and looks again. A miss that overlapped no such replacement is genuine and returns at once.
  *
  * Windows can also refuse access to a file that a rename is replacing, which is treated the same way.
  *
  * An answer can also be genuine although replacements overlapped it, such as a refusal by the file's permissions. A lookup
  * therefore waits only a few times. Each wait outlasts the replacement that was in the way, so more than one is already rare.
  *
  * Other processes are not covered: their replacements are not known here, and their lookups do not come through here.
  *
  * Replacements form a queue in the order they began. `head` never passes one that is still running, so everything a lookup
  * may have overlapped is reachable from the `head` it read before it started, without a registry that has to be pruned.
  */
final private[kyo] class ReplacesInFlight private (ended: AtomicLong.Unsafe, head: AtomicRef.Unsafe[ReplacesInFlight.Replace]):
    import ReplacesInFlight.*

    /** Runs `attempt`, again if it did not get to the file at `path` while a replacement of that file was running. */
    def lookup[A](path: JPath)(attempt: => A)(missed: A => Boolean)(using AllowUnsafe): A =
        settle(() => (attempt, Absent))((result, target) => missed(result) && reaches(path, target))

    /** Runs `attempt`, which lists `directory`, again if it left out a file that was being replaced. */
    def list(directory: JPath)(attempt: => Chunk[JPath])(using AllowUnsafe): Chunk[JPath] =
        settle(() => (attempt, Absent)) { (entries, target) =>
            // The names come first: they settle nearly every listing without a file call.
            target.getFileName != null && !entries.exists(entry => sameName(entry.getFileName, target.getFileName)) &&
            sameName(canonicalEntry(target.toAbsolutePath.normalize).getParent, canonical(directory.toAbsolutePath.normalize))
        }

    /** Runs `attempt`, which replaces `target` with the file at `source`, as a replacement that lookups wait for.
      *
      * `source` can itself be the target of another replacement, so a miss is settled as in `lookup`, and another replacement of
      * `target` can refuse this one. The wait starts after this replacement has ended, so two moves that each replace the
      * other's source cannot wait for each other.
      */
    def replace[A](source: JPath, target: JPath)(attempt: => A)(missed: A => Boolean)(using AllowUnsafe): A =
        def tracked(): (A, Maybe[Replace]) =
            val own = begin(target)
            try (attempt, Present(own))
            finally end(own)
        end tracked
        settle(() => tracked()) { (result, replaced) =>
            missed(result) && (reaches(source, replaced) || reaches(target, replaced))
        }
    end replace

    /** Runs `attempt`, again while a replacement ran meanwhile whose target `interrupted` it. */
    @tailrec
    private[internal] def settle[A](attempt: () => (A, Maybe[Replace]), waits: Int = MaxWaits)(
        interrupted: (A, JPath) => Boolean
    )(using AllowUnsafe): A =
        // Both are read before the attempt, `ended` first: a replacement that ended in between only counts as an overlap.
        val endedBefore   = ended.get()
        val from          = head.get()
        val (result, own) = attempt()
        if waits > 0 && awaitOverlapping(from, endedBefore, own)(interrupted(result, _)) then
            settle(attempt, waits - 1)(interrupted)
        else result
        end if
    end settle

    /** Waits for a replacement other than `own` that ran after `endedBefore` and `interrupted` the attempt, answering whether
      * there was one.
      */
    private def awaitOverlapping(from: Replace, endedBefore: Long, own: Maybe[Replace])(interrupted: JPath => Boolean)(using
        AllowUnsafe
    ): Boolean =
        // Collected before any is examined, which takes file calls: those that begin from here on cannot explain the result,
        // and following them could go on for as long as files are replaced.
        @tailrec
        def overlapping(current: Maybe[Replace], found: List[Replace]): List[Replace] =
            current match
                case Absent           => found
                case Present(replace) =>
                    val endedAt = replace.endedAt.get()
                    val overlap = (endedAt == Running || endedAt > endedBefore) && !own.exists(_ eq replace)
                    overlapping(replace.next.get(), if overlap then replace :: found else found)
        overlapping(Present(from), Nil).find(replace => interrupted(replace.target)) match
            case Some(replace) =>
                awaitEnd(replace)
                true
            case None => false
        end match
    end awaitOverlapping

    /** The caller is inside a blocking file call, and what it waits for is one rename call on another thread. */
    @tailrec
    private def awaitEnd(replace: Replace)(using AllowUnsafe): Unit =
        if replace.endedAt.get() == Running then
            Thread.`yield`()
            awaitEnd(replace)

    private def begin(target: JPath)(using AllowUnsafe): Replace =
        val replace = Replace.init(target, Running)
        @tailrec
        def append(last: Replace): Unit =
            last.next.get() match
                case Present(next) => append(next)
                case Absent        => if !last.next.compareAndSet(Absent, Present(replace)) then append(last)
        append(head.get())
        replace
    end begin

    private def end(replace: Replace)(using AllowUnsafe): Unit =
        replace.endedAt.set(ended.incrementAndGet())
        @tailrec
        def advance(): Unit =
            val first = head.get()
            if first.endedAt.get() != Running then
                first.next.get() match
                    case Present(next) =>
                        discard(head.compareAndSet(first, next))
                        advance()
                    case Absent => ()
            end if
        end advance
        advance()
    end end

end ReplacesInFlight

private[kyo] object ReplacesInFlight:

    private val Running  = 0L
    private val MaxLinks = 40
    private val MaxWaits = 10

    /** The replacements of this process. */
    val host: ReplacesInFlight =
        // Unsafe: one process-wide queue must exist before any concurrent replacement can race.
        import AllowUnsafe.embrace.danger
        init()
    end host

    def init()(using AllowUnsafe): ReplacesInFlight =
        // The queue starts with an entry that ended before any lookup, so it is never empty.
        val first = Replace.init(java.nio.file.Paths.get(""), 1L)
        new ReplacesInFlight(AtomicLong.Unsafe.init(1L), AtomicRef.Unsafe.init(first))
    end init

    /** @param endedAt
      *   `Running`, then the position of this replacement in the order in which replacements ended
      */
    final private[internal] class Replace(val target: JPath, val endedAt: AtomicLong.Unsafe, val next: AtomicRef.Unsafe[Maybe[Replace]])

    private object Replace:
        def init(target: JPath, endedAt: Long)(using AllowUnsafe): Replace =
            new Replace(target, AtomicLong.Unsafe.init(endedAt), AtomicRef.Unsafe.init(Absent))

    /** Whether looking up `path` looks up the name `target`, by any spelling or link.
      *
      * The name itself may be missing at this moment, so only what is above it is resolved through the file system. Names are
      * compared without case, as Windows does. An answer that is wrongly true costs one more lookup.
      */
    private[internal] def reaches(path: JPath, target: JPath): Boolean =
        val replaced = canonicalEntry(target.toAbsolutePath.normalize)

        @tailrec
        def walk(at: JPath, names: List[JPath], links: Int): Boolean =
            names match
                case Nil          => false
                case name :: rest =>
                    val entry = at.resolve(name)
                    if sameName(entry, replaced) then true
                    else
                        linkTarget(entry) match
                            case Present(to) =>
                                val resolved = at.resolve(to).normalize
                                // Links that never end lead to no file.
                                links > 0 && walk(resolved.getRoot, resolved.iterator.asScala.toList ::: rest, links - 1)
                            case Absent => walk(canonical(entry), rest, links)
                    end if
        end walk

        val absolute = path.toAbsolutePath.normalize
        walk(absolute.getRoot, absolute.iterator.asScala.toList, MaxLinks)
    end reaches

    private def sameName(a: JPath, b: JPath): Boolean = a.toString.equalsIgnoreCase(b.toString)

    private def canonicalEntry(path: JPath): JPath =
        if path.getParent == null then path else canonical(path.getParent).resolve(path.getFileName)

    private def canonical(path: JPath): JPath =
        try path.toRealPath()
        catch case NonFatal(_) => path

    private def linkTarget(path: JPath): Maybe[JPath] =
        try if Files.isSymbolicLink(path) then Present(Files.readSymbolicLink(path)) else Absent
        catch case NonFatal(_) => Absent

end ReplacesInFlight
