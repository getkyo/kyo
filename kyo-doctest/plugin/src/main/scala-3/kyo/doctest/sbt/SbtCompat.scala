package kyo.doctest.sbt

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
end SbtCompat
