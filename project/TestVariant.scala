import java.nio.charset.StandardCharsets
import sbt.*
import sbt.Keys.*
import sbt.util.Logger
import scala.util.Failure
import scala.util.Success
import scala.util.Try

object TestVariant {

    private object internal {
        case class Variant(base: String, replacements: Seq[String])

        object Variant {
            def extractFrom(str: String)(implicit log: Logger): Option[Try[Variant]] = {
                val annotation   = """.*@TestVariant\(("[^"]+"(?:,\s*"[^"]+")*)\)""".r
                val valuePattern = """"([^"]+)"""".r

                str match {
                    case annotation(args) =>
                        val values = valuePattern.findAllMatchIn(args).map(_.group(1)).toList
                        values match {
                            case base :: replacements =>
                                Some(Try(Variant(base, replacements)))
                            case _ =>
                                log.error(s"Invalid @TestVariant annotation: $str")
                                Some(Try(sys.error("Invalid @TestVariant annotation")))

                        }
                    case _ => None
                }
            }
        }

        sealed trait Line
        object Line {
            case class Raw(line: String)            extends Line
            case class Variants(lines: Seq[String]) extends Line
        }

        sealed trait Mode
        object Mode {
            case object Continue                     extends Mode
            case class Replace(testVariant: Variant) extends Mode
        }

        case class State(lines: Vector[Line], mode: Mode) {
            def next(line: Line, mode: Mode): State = copy(lines :+ line, mode)
        }

        object State {
            val zero: State = State(Vector.empty, Mode.Continue)
        }
    }

    val generate = Def.task {
        Def.uncached {

            import internal.*

            implicit val log: Logger = streams.value.log
            val files: Seq[File]     = ((Test / unmanagedSources).value).filter(_.name.endsWith(".scala")).sortBy(_.getAbsolutePath)
            val outDir               = (Test / sourceManaged).value / "testVariants"

            var fileCounter = 0

            def nextScalaFile(suffix: String): File = {
                val nn: String = if (fileCounter < 10) "0" + fileCounter else "" + fileCounter
                val file       = outDir / s"generated$nn-$suffix.scala"
                fileCounter = fileCounter + 1
                file
            }

            val generated = files.flatMap { file =>
                val content = IO.read(file, StandardCharsets.UTF_8)

                if (content.contains("@TestVariant")) {
                    log.debug(s"Processing file $file for variants")

                    var expectedSize: Option[Int] = None

                    val processed: State = content.split("\\r?\\n").zipWithIndex.foldLeft(State.zero) {
                        case (state, (str, n)) =>
                            val lineNumber = n + 1

                            val nextMod: Mode = Variant.extractFrom(str) match {
                                case Some(Success(variant)) if expectedSize.isEmpty =>
                                    expectedSize = Some(variant.replacements.size)
                                    Mode.Replace(variant)

                                case Some(Success(variant)) if expectedSize.contains(variant.replacements.size) =>
                                    Mode.Replace(variant)

                                case Some(Success(variant)) =>
                                    log.error(s"in $file:$lineNumber\ninvalid variant $str : ${expectedSize.map(i =>
                                            s"expected size $i, actual size ${variant.replacements.size}"
                                        ).mkString}")
                                    throw sys.error(s"invalid variant $str for $file:$lineNumber")

                                case Some(Failure(exception)) =>
                                    log.error(s"cannot generate variant for $file")
                                    throw exception
                                case None => Mode.Continue
                            }

                            val line: Line = state.mode match {
                                case Mode.Continue             => Line.Raw(str)
                                case Mode.Replace(testVariant) =>
                                    if (str.contains(testVariant.base))
                                        Line.Variants(testVariant.replacements.map(r => str.replace(testVariant.base, r)))
                                    else {
                                        log.error(s"in $file:$lineNumber:\ncannot find '${testVariant.base}' in this line: \n|  $str")
                                        throw sys.error(s"cannot generate variant for $file")
                                    }
                            }

                            state.next(line, nextMod)
                    }

                    val size: Int    = processed.lines.collectFirst { case Line.Variants(xs) => xs.size }.get
                    val testFilename = file.name.replaceAll(".scala$", "")
                    val targets      = (0 until size).map(_ => nextScalaFile(suffix = testFilename))
                    val buffers      = (0 until size).map(_ => new StringBuilder(content.length))

                    // LF explicitly, never println: the platform separator would emit CRLF
                    // variants on Windows, and generated sources must be byte-identical on
                    // every platform.
                    processed.lines.foreach {
                        case Line.Raw(str)        => buffers.foreach(_.append(str).append('\n'))
                        case Line.Variants(lines) =>
                            lines.zip(buffers).foreach { case (str, buf) =>
                                buf.append(str).append('\n')
                            }
                    }

                    targets.zip(buffers).map { case (targetFile, buf) =>
                        VendoredFiles.writeIfChanged(targetFile, buf.toString)
                    }
                } else
                    Nil
            }

            // Remove stale variant files if a @TestVariant source or variant was removed.
            if (outDir.isDirectory) {
                val keep = generated.map(_.getCanonicalFile).toSet
                (outDir * "generated*.scala").get().filterNot(f => keep.contains(f.getCanonicalFile)).foreach(IO.delete)
            }

            generated
        }
    }
}
