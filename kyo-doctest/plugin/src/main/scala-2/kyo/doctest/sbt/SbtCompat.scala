package kyo.doctest.sbt

import java.io.File
import sbt.*

private[sbt] object SbtCompat {
    implicit class DefCompatOps(private val d: sbt.Def.type) extends AnyVal {
        def uncached[A](a: A): A = a
    }

    def classpathFiles(cp: Def.Initialize[Task[Seq[Attributed[File]]]]): Def.Initialize[Task[Seq[File]]] =
        Def.task(cp.value.map(_.data))
}
