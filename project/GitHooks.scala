import java.io.File
import sbt.Logger
import scala.sys.process.*
import scala.util.Try

/** Points the repository's `core.hooksPath` at `scripts/hooks` when the build loads, so the pre-push format check runs with no setup step.
  *
  * `core.hooksPath` lives in the repository's common config, which every worktree shares, and a relative path resolves against the top of
  * the working tree a hook runs in, so one setting serves the main checkout and every worktree. Only an unset path or one naming the default
  * `hooks` directory is replaced: a path set to anything else was chosen deliberately, so it is left alone with a warning that the format
  * hook is not active.
  */
object GitHooks {

    val repoHooks = "scripts/hooks"

    def enable(root: File, log: Logger): Unit =
        if (new File(root, repoHooks).isDirectory && !alreadyConfigured(root)) {
            def git(args: String*): Option[String] =
                Try(Process("git" +: args, root).!!(ProcessLogger(_ => ()))).toOption.map(_.trim)
            git("rev-parse", "--git-common-dir").foreach { commonDir =>
                val common       = canonical(root, commonDir)
                val defaultHooks = new File(common, "hooks").getCanonicalFile
                git("config", "--get", "core.hooksPath") match {
                    case Some(`repoHooks`)                                   => ()
                    case Some(path) if canonical(root, path) != defaultHooks =>
                        log.warn(
                            s"core.hooksPath is $path, so the pre-push format check in $repoHooks is not active. " +
                                s"Run scripts/format.sh --check --changed before pushing."
                        )
                    case _ =>
                        if (git("config", "core.hooksPath", repoHooks).isDefined)
                            log.info(s"Set core.hooksPath to $repoHooks: pushes now run the format check.")
                }
            }
        }

    // Fast path: read the repository's common git config directly instead of spawning `git`
    // subprocesses on every sbt load once `core.hooksPath = scripts/hooks` is already set.
    private def alreadyConfigured(root: File): Boolean =
        Try {
            val dotGit = new File(root, ".git")
            val gitDir =
                if (dotGit.isDirectory) Some(dotGit)
                else if (dotGit.isFile) {
                    val line = sbt.IO.read(dotGit).trim
                    if (line.startsWith("gitdir:")) Some(canonical(root, line.drop("gitdir:".length).trim))
                    else None
                } else None
            gitDir.exists { dir =>
                val commonDirFile = new File(dir, "commondir")
                val commonDir     =
                    if (commonDirFile.isFile) canonical(dir, sbt.IO.read(commonDirFile).trim)
                    else dir
                val configFile = new File(commonDir, "config")
                if (!configFile.isFile) false
                else {
                    var inCore = false
                    sbt.IO.readLines(configFile).exists { raw =>
                        val line = raw.trim
                        if (line.startsWith("[")) {
                            inCore = line.equalsIgnoreCase("[core]")
                            false
                        } else if (inCore && line.startsWith("hooksPath")) {
                            val eq = line.indexOf('=')
                            eq >= 0 && line.substring(eq + 1).trim == repoHooks
                        } else false
                    }
                }
            }
        }.getOrElse(false)

    private def canonical(root: File, path: String): File = {
        val file = new File(path)
        (if (file.isAbsolute) file else new File(root, path)).getCanonicalFile
    }
}
