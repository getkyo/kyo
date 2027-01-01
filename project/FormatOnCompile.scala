import org.scalafmt.sbt.ConcurrentRestrictionTags
import org.scalafmt.sbt.ScalafmtPlugin
import org.scalafmt.sbt.ScalafmtPlugin.autoImport.*
import sbt.*
import sbt.Keys.*

/** Formats every project's sources before they compile, outside CI, and fails the compile on a source scalafmt rejects.
  *
  * sbt-scalafmt's own `scalafmtOnCompile` formats without failing: a source scalafmt cannot format only logs that it
  * failed for N sources, the compile goes on, and the plugin's tracker records the file as processed, so neither a
  * later compile nor `scalafmtCheck` looks at it again until it changes. A source the configured dialect cannot parse (Scala 3
  * syntax in a module `.scalafmt.conf` formats as Scala 2) then compiles and passes the local check, and fails only CI's
  * `scalafmtAll`. Formatting through `scalafmt` throws instead, and a run that throws records nothing.
  *
  * One scalafmt task runs at a time ([[restriction]]): a module's platform projects share source directories, so two of them
  * formatting the same file at once let one read the other's half-written output and reject it.
  *
  * CI formats nothing on compile: its scalafmt workflow (`scalafmtAll` and a dirty-tree check) is the enforcement there.
  */
object FormatOnCompile extends AutoPlugin {

    override def trigger  = allRequirements
    override def requires = ScalafmtPlugin

    /** The build sets `Global / concurrentRestrictions` wholesale, after every plugin's `globalSettings`, so it lists this rather than
      * the plugin appending it. Allows up to 4 concurrent scalafmt tasks across distinct modules while guaranteeing at most one scalafmt
      * task runs at a time per cross-project root directory (whose platform rows share `shared/src/...`).
      */
    private val DirTagPrefix = "scalafmt-dir:"

    val restriction: Tags.Rule = Tags.customLimit { tags =>
        tags.getOrElse(ConcurrentRestrictionTags.Scalafmt, 0) <= 4 &&
        tags.forall { case (tag, count) => !tag.name.startsWith(DirTagPrefix) || count <= 1 }
    }

    override def buildSettings: Seq[Setting[?]] = Seq(
        scalafmtLogOnEachError := true
    )

    // In CI, skip overriding `sources` altogether so the build pays zero overhead across
    // 332 subprojects and keeps `sources` natively cached by sbt 2.
    override def projectSettings: Seq[Setting[?]] =
        if (sys.env.contains("CI")) Seq(scalafmtOnCompile := false)
        else
            Seq(
                scalafmtOnCompile := false,
                tagByModuleDir(Compile),
                tagByModuleDir(Test),
                Compile / sources := Def.uncached((Compile / sources).dependsOn(Compile / scalafmt).value),
                Test / sources    := Def.uncached((Test / sources).dependsOn(Test / scalafmt).value)
            )

    private def tagByModuleDir(config: Configuration): Setting[Task[Unit]] =
        Def.setting(
            (config / scalafmt).scopedKey,
            (config / scalafmt).zipWith(baseDirectory)((task, dir) => task.tag(dirTag(dir)))
        )

    private val platformDirs = Set("jvm", "js", "native", "wasm")

    private def dirTag(base: File): Tags.Tag = {
        val root =
            if (platformDirs.contains(base.getName.stripPrefix("."))) Option(base.getParentFile).getOrElse(base)
            else base
        Tags.Tag(DirTagPrefix + root.getCanonicalPath)
    }
}
