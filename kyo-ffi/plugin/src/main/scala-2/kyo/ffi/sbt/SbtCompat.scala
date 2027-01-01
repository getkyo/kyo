package kyo.ffi.sbt

import java.io.File
import sbt.*

private[sbt] object SbtCompat {
    implicit class DefCompatOps(private val d: sbt.Def.type) extends AnyVal {
        def uncached[A](a: A): A = a
    }

    def classpathFiles(cp: Def.Initialize[Task[Seq[Attributed[File]]]]): Def.Initialize[Task[Seq[File]]] =
        Def.task(cp.value.map(_.data))

    def runTask[T](key: TaskKey[T], state: State): Option[(State, Either[Incomplete, T])] =
        Project.runTask(key, state).map {
            case (next, Value(v)) => (next, Right(v))
            case (next, Inc(inc)) => (next, Left(inc))
        }

    def toList[A](it: java.util.Iterator[A]): List[A] = {
        val buf = scala.collection.mutable.ListBuffer.empty[A]
        while (it.hasNext) buf += it.next()
        buf.toList
    }
}
