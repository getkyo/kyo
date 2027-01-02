package kyo.ffi.sbt

import java.io.File
import sbt.*
import sbt.Keys.*

private[sbt] object SbtCompat:
    def classpathFiles(cp: Def.Initialize[Task[Classpath]]): Def.Initialize[Task[Seq[File]]] =
        Def.task {
            Def.uncached {
                val conv = fileConverter.value
                cp.value.map(a => conv.toPath(a.data).toFile)
            }
        }

    def runTask[T](key: TaskKey[T], state: State): Option[(State, Either[Incomplete, T])] =
        Project.extract(state).runTaskUnhandled(key, state).map {
            case (next, Result.Value(v)) => (next, Right(v))
            case (next, Result.Inc(inc)) => (next, Left(inc))
        }

    def toList[A](it: java.util.Iterator[A]): List[A] =
        val buf = scala.collection.mutable.ListBuffer.empty[A]
        while it.hasNext do buf += it.next()
        buf.toList
    end toList
end SbtCompat
