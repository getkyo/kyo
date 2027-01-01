package kyo.website

import java.nio.file.Files
import java.nio.file.Paths
import kyo.*

/** Tests for `WebsiteMain` CLI: arg parsing and smoke emit. */
class WebsiteMainTest extends WebsiteTest:

    // ---- Helpers ----

    private def findRepoRoot(): java.nio.file.Path =
        var dir = Paths.get(java.lang.System.getProperty("user.dir")).toAbsolutePath
        while dir != null && !Files.exists(dir.resolve("build.sbt")) do
            dir = dir.getParent
        if dir == null then throw new RuntimeException("repo root not found")
        dir
    end findRepoRoot

    private def deleteDir(d: java.nio.file.Path): Unit =
        if Files.exists(d) then
            scala.util.Using.resource(Files.walk(d)) { stream =>
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
            }

    private def tmpDir(using Frame): Path < (Sync & Scope) =
        Scope.acquireRelease(
            Sync.defer(Files.createTempDirectory("kyo-main-test"))
        )(d => Sync.defer(deleteDir(d))).map(d => Path(d.toString))

    private def stubBundleDir(using Frame): Path < (Sync & Scope) =
        Scope.acquireRelease(
            Sync.defer {
                val d = Files.createTempDirectory("kyo-main-bundle")
                Files.writeString(d.resolve("main.js"), "// stub")
                Files.writeString(d.resolve("main.js.map"), "{}")
                d
            }
        )(d => Sync.defer(deleteDir(d))).map(d => Path(d.toString))

    private def readFile(path: Path)(using Frame): String < (Sync & Abort[WebsiteException]) =
        Abort.run[FileSystemException](Path.runReadOnly(path.read)).map {
            case Result.Success(s) => s
            case Result.Failure(e) => Abort.fail(WebsiteEmitException(path.toString, e))
            case p: Result.Panic   => Abort.error(p)
        }

    private def fileExists(path: Path)(using Frame): Boolean < (Sync & Abort[WebsiteException]) =
        Abort.run[FileSystemException](Path.runReadOnly(path.exists)).map {
            case Result.Success(b) => b
            case Result.Failure(e) => Abort.fail(WebsiteEmitException(path.toString, e))
            case p: Result.Panic   => Abort.error(p)
        }

    // ---- Test 11: CLI smoke emit writes index.html ----

    "CLI smoke: emit via WebsiteGenerator writes complete artifact" in {
        for
            out       <- tmpDir
            bundleDir <- stubBundleDir
            repoRoot = Path(findRepoRoot().toString)
            _ <- WebsiteGenerator.emit(
                Chunk.empty[WebsiteContent],
                out,
                WebsiteGenerator.Config(repoRoot, bundleDir)
            )
            html  <- readFile(out / "index.html")
            json  <- readFile(out / "versions.json")
            cname <- readFile(out / "CNAME")
        yield
            assert(html.contains("<!DOCTYPE html>"), "index.html must be a complete document")
            assert(html.contains("data-section=\"hero\""), "hero section must be present")
            assert(json == "[]", "empty content yields empty versions.json")
            assert(cname.trim == "getkyo.io", "CNAME must be getkyo.io")
        end for
    }

    // ---- sitemap.xml and robots.txt are always written, even for empty content ----

    "sitemap.xml and robots.txt always written, even for empty content" in {
        for
            out       <- tmpDir
            bundleDir <- stubBundleDir
            repoRoot = Path(findRepoRoot().toString)
            _ <- WebsiteGenerator.emit(
                Chunk.empty[WebsiteContent],
                out,
                WebsiteGenerator.Config(repoRoot, bundleDir)
            )
            sitemapExists <- fileExists(out / "sitemap.xml")
            robotsExists  <- fileExists(out / "robots.txt")
            sitemap       <- readFile(out / "sitemap.xml")
        yield
            assert(sitemapExists, "sitemap.xml must be written")
            assert(robotsExists, "robots.txt must be written")
            // The root is always indexable, so even empty content lists "/".
            assert(sitemap.contains("<loc>https://getkyo.io/</loc>"), s"empty-content sitemap must list the root: $sitemap")
        end for
    }

    // ---- Test 12: --out flag is parsed correctly ----

    "emit to the specified output directory" in {
        for
            out       <- tmpDir
            bundleDir <- stubBundleDir
            repoRoot = Path(findRepoRoot().toString)
            _ <- WebsiteGenerator.emit(
                Chunk.empty[WebsiteContent],
                out,
                WebsiteGenerator.Config(repoRoot, bundleDir)
            )
            exists <- fileExists(out / "index.html")
        yield assert(exists, s"output must be written to the specified directory: $out")
        end for
    }

    "parseOut parses --out flag directly" in {
        assert(WebsiteMain.parseOut(Chunk("--out", "/x")) == "/x")
        assert(WebsiteMain.parseOut(Chunk("--bundle-dir", "/b")) == "/tmp/kyo-site")
        assert(WebsiteMain.flagValue(Chunk("--out", "/x"), "--out") == Present("/x"))
        assert(WebsiteMain.flagValue(Chunk("--out", "/x"), "--missing") == Absent)
        assert(WebsiteMain.flagValue(Chunk("--content", "/c"), "--content") == Present("/c"))
    }

    /** Create a `--content` forward-append directory holding one subdirectory per `tag`, each with a
      * minimal `README.md` (no `## Modules`, so `WebsiteContent.fromRepo` degrades to empty groups). The
      * subdirectories are created in the given `tags` order; the real filesystem listing order is
      * arbitrary, so this exercises the order-independence of the append path.
      */
    private def contentDirWithTags(tags: Seq[String])(using Frame): String < Sync =
        Sync.defer {
            val root = Files.createTempDirectory("kyo-content-tags")
            tags.foreach { tag =>
                val tagDir = Files.createDirectory(root.resolve(tag))
                Files.writeString(tagDir.resolve("README.md"), s"# Kyo $tag\n\n## Introduction\n\nDocs for $tag.\n")
            }
            root.toString
        }

    private def latestTagOf(content: Chunk[WebsiteContent]): Maybe[String] =
        Maybe.fromOption(content.find(_.version.latest).map(_.version.tag))

    private def repoRootStr: String = findRepoRoot().toString

    // A fixed current version injected into parseContent so the tests are deterministic regardless of
    // the live repo's tags (which change with every release). The tag value is a chosen fixture, not a
    // claim about the live repo; the live git read is exercised separately below.
    private val currentV = WebsiteVersion("v1.0.0-RC2", "1.0.0-RC2", latest = true)

    // ---- Version selection: pure logic, then the live-git wiring ----

    "currentVersionFrom picks the newest tag by git timestamp, flagged latest, label drops the v" in {
        // A newer pre-release (later timestamp) beats an older stable, which is the point of dating tags
        // by git creation time. Fixed input, so this never depends on the live repo's tags.
        val timestamps = Map("v0.19.0" -> 100L, "v1.0.0-RC1" -> 150L, "v1.0.0-RC2" -> 200L)
        val v          = WebsiteMain.currentVersionFrom(timestamps)
        assert(v.tag == "v1.0.0-RC2", s"newest tag by timestamp must win, got ${v.tag}")
        assert(v.label == "1.0.0-RC2", s"label drops the leading v, got ${v.label}")
        assert(v.latest, "the current version must be flagged latest")
    }

    "currentVersionFrom falls back to the 'current' label when no release tags exist" in {
        val v = WebsiteMain.currentVersionFrom(Map.empty)
        assert(v.tag == "current", s"empty tag set must fall back to 'current', got ${v.tag}")
        assert(v.label == "current", s"fallback label must be 'current', got ${v.label}")
        assert(v.latest, "the fallback version must be flagged latest")
    }

    "currentVersion wires the live git read to the newest tag it reports, flagged latest" in {
        // The expectation is derived from the SAME live tag source rather than a hardcoded tag, so the
        // test stays correct as the repo gains new release tags (it must not break when a release is cut).
        for
            timestamps <- WebsiteMain.tagTimestamps(repoRootStr)
            v          <- WebsiteMain.currentVersion(repoRootStr)
        yield
            val expectedTag = WebsiteVersion.pickLatestByTimestamp(Chunk.from(timestamps.keys), timestamps) match
                case Present(tag) => tag
                case Absent       => "current"
            assert(v.tag == expectedTag, s"currentVersion must report the newest live tag $expectedTag, got ${v.tag}")
            assert(v.label == v.tag.stripPrefix("v"), s"label drops the leading v, got ${v.label}")
            assert(v.latest, "the current version must be flagged latest")
        end for
    }

    "parseContent with no --content renders ONE current version from the live repo, flagged latest" in {
        for
            content <- WebsiteMain.parseContent(Chunk.empty[String], repoRootStr, currentV)
        yield
            assert(content.size == 1, s"forward-only render yields exactly the current version, got ${content.size}")
            val current = content.head
            assert(current.version.latest, "the lone version must be flagged latest")
            assert(current.version.tag == currentV.tag, s"current version tag must be the injected version, got ${current.version.tag}")
            // The live root README has a ## Modules table, so the current version carries real module groups.
            val slugs = current.groups.flatMap(_.modules).map(_.slug).toSeq.toSet
            assert(current.groups.nonEmpty, "the live README ## Modules table must yield non-empty groups")
            assert(slugs.contains("kyo-core"), s"live modules must include kyo-core, got $slugs")
            assert(slugs.contains("kyo-http"), s"live modules must include kyo-http, got $slugs")
            assert(slugs.contains("kyo-schema"), s"live modules must include kyo-schema, got $slugs")
            assert(slugs.contains("kyo-actor"), s"live modules must include kyo-actor, got $slugs")
        end for
    }

    "parseContent appends --content snapshots oldest-first, current version last and latest" in {
        for
            // Forward-append two PAST snapshots; the live current version is always appended last.
            dir     <- contentDirWithTags(Seq("v0.19.0", "v0.9.3"))
            content <- WebsiteMain.parseContent(Chunk("--content", dir), repoRootStr, currentV)
        yield
            val order = content.map(_.version.tag)
            // Appended snapshots come first (oldest-first by semantic version), the current version last.
            assert(order == Chunk("v0.9.3", "v0.19.0", currentV.tag), s"snapshots oldest-first then current last, got $order")
            assert(latestTagOf(content) == Present(currentV.tag), s"only the current version is latest, got ${latestTagOf(content)}")
            assert(content.count(_.version.latest) == 1, "exactly one version is flagged latest")
        end for
    }

    "parseContent drops a non-version snapshot dir and a snapshot duplicating the current version" in {
        for
            // backup-foo/test/not-a-version are non-version dirs; the v1.0.0-RC2 snapshot duplicates the
            // injected current version, so it is dropped.
            dir     <- contentDirWithTags(Seq("v0.19.0", "v1.0.0-RC2", "backup-foo", "test", "not-a-version"))
            content <- WebsiteMain.parseContent(Chunk("--content", dir), repoRootStr, currentV)
        yield
            val tags = content.map(_.version.tag).toSeq
            // Only the v0.19.0 snapshot survives as an append; the current version (v1.0.0-RC2) is the
            // live render, never duplicated from the snapshot dir.
            assert(tags == Seq("v0.19.0", currentV.tag), s"only the non-duplicate release snapshot + current survive, got $tags")
            assert(content.count(_.version.tag == currentV.tag) == 1, "the current version must appear exactly once (not duplicated)")
            assert(latestTagOf(content) == Present(currentV.tag), s"current version is latest, got ${latestTagOf(content)}")
        end for
    }

    "tagTimestamps maps real release tags and excludes non-version tags" in {
        for
            ts <- WebsiteMain.tagTimestamps(repoRootStr)
        yield
            assert(ts.nonEmpty, "the kyo repo has dated release tags, so the map must be non-empty")
            assert(ts.contains("v1.0.0-RC2"), s"v1.0.0-RC2 must carry a timestamp: ${ts.keySet}")
            assert(ts.contains("v0.19.0"), s"v0.19.0 must carry a timestamp: ${ts.keySet}")
            // v1.0.0-RC2 was created after the older stable v0.19.0 (both are permanent tags, so this
            // ordering holds regardless of any newer release tags added later).
            assert(ts("v1.0.0-RC2") > ts("v0.19.0"), "v1.0.0-RC2 must be newer than v0.19.0 by git date")
            // Non-release tags (backup-*, test, ...) are never version tags, so they never appear.
            assert(!ts.keys.exists(k => WebsiteVersion.parse(k).isEmpty), s"only parseable release tags may appear: ${ts.keySet}")
        end for
    }

    "parseRepoRoot discovers the build.sbt ancestor when --repo-root absent" in {
        for
            result <- WebsiteMain.parseRepoRoot(Chunk.empty[String])
            exists <- fileExists(Path(result) / "build.sbt")
        yield
            assert(result.nonEmpty, s"discovered repo root must be non-empty")
            assert(exists, s"parseRepoRoot must return a directory containing build.sbt, got: $result")
        end for
    }

    "parseRepoRoot honors an explicit --repo-root flag verbatim" in {
        for
            result <- WebsiteMain.parseRepoRoot(Chunk("--repo-root", "/explicit/root"))
        yield assert(result == "/explicit/root", s"flag value must win verbatim, got: $result")
        end for
    }

    "parseBundleDir honors an explicit --bundle-dir flag verbatim, no discovery" in {
        for
            result <- WebsiteMain.parseBundleDir(Chunk("--bundle-dir", "/explicit/bundle"), "/any/root")
        yield assert(result == "/explicit/bundle", s"flag value must win verbatim, got: $result")
        end for
    }

    "discoverBundleDir finds the sbt 2 target/out/sjs1 bundle and skips non-directory scala-* entries" in {
        Sync.defer {
            val repoRoot  = Files.createTempDirectory("kyo-main-discover-sbt2")
            val targetDir = repoRoot.resolve("target/out/sjs1")
            java.nio.file.Files.createDirectories(targetDir)
            java.nio.file.Files.writeString(targetDir.resolve("scala-3.x"), "not a directory")
            val optDir = targetDir.resolve("scala-3.y/kyo-website-bundle/kyo-website-bundle-opt")
            java.nio.file.Files.createDirectories(optDir)
            java.nio.file.Files.writeString(optDir.resolve("main.js"), "// bundle")
            repoRoot.toString
        }.flatMap { repoRoot =>
            WebsiteMain.parseBundleDir(Chunk.empty[String], repoRoot)
        }.map { result =>
            assert(result.endsWith("kyo-website-bundle-opt"), s"must select the -opt dir, got: $result")
            assert(!result.contains("scala-3.x"), s"must not select the non-directory scala-3.x file, got: $result")
        }
    }

    /** Build a synthetic target/ tree containing:
      *   - a regular FILE named `scala-3.x` (must be silently skipped, not passed to `.list`)
      *   - a real directory `scala-3.y/kyo-website-bundle-opt/` holding `main.js`
      * `discoverBundleDir` must skip the file and select the `-opt/main.js` directory.
      */
    "discoverBundleDir skips a non-directory scala-* entry and selects the -opt/main.js dir" in {
        Sync.defer {
            val repoRoot  = Files.createTempDirectory("kyo-main-discover")
            val targetDir = repoRoot.resolve("kyo-website-bundle/js/target")
            java.nio.file.Files.createDirectories(targetDir)
            // A regular file named scala-3.x: must be skipped, not passed to .list
            java.nio.file.Files.writeString(targetDir.resolve("scala-3.x"), "not a directory")
            // A real scala-3.y/kyo-website-bundle-opt/ directory holding main.js
            val optDir = targetDir.resolve("scala-3.y/kyo-website-bundle-opt")
            java.nio.file.Files.createDirectories(optDir)
            java.nio.file.Files.writeString(optDir.resolve("main.js"), "// bundle")
            repoRoot.toString
        }.flatMap { repoRoot =>
            WebsiteMain.parseBundleDir(Chunk.empty[String], repoRoot)
        }.map { result =>
            assert(result.endsWith("kyo-website-bundle-opt"), s"must select the -opt dir, got: $result")
            assert(!result.contains("scala-3.x"), s"must not select the non-directory scala-3.x file, got: $result")
        }
    }

    /** With no `--bundle-dir` and no linked bundle, discovery fails and names the directory it searched.
      *
      * Covers both shapes a missing bundle takes: no `target/` at all (never linked), and a `target/`
      * whose `scala-*` directories hold only a `-fastopt` link. Returning a guessed path instead would
      * defer the failure to asset copying, where it no longer says which directory was searched.
      */
    "discoverBundleDir fails naming the searched target directory when no bundle is linked" in {
        def discover(repoRoot: java.nio.file.Path)(using Frame): Result[WebsiteException, String] < Sync =
            Abort.run[WebsiteException](WebsiteMain.parseBundleDir(Chunk.empty[String], repoRoot.toString))

        def assertNotFound(result: Result[WebsiteException, String], repoRoot: java.nio.file.Path): Unit =
            val expected = repoRoot.resolve("target").resolve("out").resolve("sjs1")
            result match
                case Result.Failure(WebsiteBundleNotFoundException(searched)) =>
                    // Compared as paths, not as strings: `searched` is a kyo Path, which renders with `/` everywhere, while a
                    // java.nio path renders with the platform separator, so the strings differ on Windows for the same directory.
                    assert(searched.toJava.equals(expected), s"must name the searched target directory $expected, got: $searched")
                case other =>
                    assert(false, s"expected WebsiteBundleNotFoundException for $expected, got: $other")
            end match
        end assertNotFound

        Sync.defer {
            val neverLinked = Files.createTempDirectory("kyo-main-no-target")
            val fastOptOnly = Files.createTempDirectory("kyo-main-fastopt-only")
            val fastOptDir  = fastOptOnly.resolve("kyo-website-bundle/js/target/scala-3.y/kyo-website-bundle-fastopt")
            java.nio.file.Files.createDirectories(fastOptDir)
            java.nio.file.Files.writeString(fastOptDir.resolve("main.js"), "// dev bundle")
            (neverLinked, fastOptOnly)
        }.flatMap { (neverLinked, fastOptOnly) =>
            for
                missing  <- discover(neverLinked)
                fastOnly <- discover(fastOptOnly)
            yield
                assertNotFound(missing, neverLinked)
                assertNotFound(fastOnly, fastOptOnly)
        }
    }

end WebsiteMainTest
