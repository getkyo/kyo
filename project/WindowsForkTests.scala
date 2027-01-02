package sbt

import java.io.File
import java.util.ArrayList
import sbt.Keys.*
import sbt.internal.IncrementalTest
import sbt.internal.SysProp
import sbt.internal.TestStatusReporter
import sbt.internal.WorkerConnection
import sbt.internal.WorkerExchange
import sbt.internal.WorkerProxy
import sbt.internal.util.MessageOnlyException
import sbt.internal.util.Terminal
import sbt.internal.util.Util
import sbt.internal.util.complete.DefaultParsers.*
import sbt.internal.util.complete.Parser
import sbt.internal.worker1.FilePath
import sbt.internal.worker1.ForkTestMain
import sbt.internal.worker1.RunInfo
import sbt.internal.worker1.TestInfo
import sbt.internal.worker1.WorkerMain
import sbt.plugins.JvmPlugin
import sbt.protocol.testing.TestResult
import sbt.std.TaskExtra
import sbt.testing.AnnotatedFingerprint
import sbt.testing.Fingerprint
import sbt.testing.Framework
import sbt.testing.Runner
import sbt.testing.SubclassFingerprint
import sbt.testing.TaskDef
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Properties
import scala.util.Random
import xsbti.FileConverter
import xsbti.HashedVirtualFileRef

/** Workaround for upstream sbt 2.1.3/2.1.4 Windows AF_UNIX race (sbt/sbt#10215).
  *
  * For non-persistent forked test groups on JDK 16+, sbt 2's `WorkerExchange.withWorker` connects
  * to `WorkerMain` over a Unix domain socket (`WorkerConnection.Ipc`). `WorkerMain.ipcWork`
  * flushes the final JSON-RPC response line and returns immediately to `WorkerMain.main`, which
  * calls `System.exit(0)` without closing the `SocketChannel`. On Windows (`afunix.sys`), process
  * exit with an unclosed AF_UNIX socket resets the connection (`WSAECONNRESET`), dropping unread
  * buffered bytes in the parent sbt process so `React.notifyExit` fails the run with
  * `"Forked test process exited with code 0 before the test run completed"`.
  *
  * Active on Windows (or on any OS when `-Dkyo.test.tcpFork=true` is set for verification). Routes
  * `Tests.SubProcess` groups through a dedicated non-pooled `WorkerExchange.startWorker(...,
  * WorkerConnection.Tcp, persistent = true)` JVM. Under TCP + `--persistent_worker`,
  * `WorkerMain.socketWork` blocks on `inScanner.hasNextLine()` after flushing the JSON-RPC
  * response, guaranteeing sbt reads every event and the final response before sending `"bye"` and
  * awaiting graceful JVM exit (preserving JVM shutdown hooks such as `SharedChrome` and
  * `TestHttpServer`). Non-forked groups (`Tests.InProcess`: JS, Native, Wasm) delegate directly to
  * `Defaults.allTestGroupsTask`.
  */
object WindowsForkTests extends AutoPlugin {

    override def requires: Plugins = JvmPlugin
    override def trigger           = allRequirements

    val isEnabled: Boolean =
        Properties.isWin || sys.props.get("kyo.test.tcpFork").contains("true")

    private val requestIds = new Random()

    private val gracefulExitTimeoutMs: Long = 30_000L

    override def projectSettings: Seq[Def.Setting[?]] =
        if (!isEnabled) Nil
        else
            inConfig(Test)(
                Seq(
                    executeTests := Def.uncached(
                        Def.taskDyn {
                            import sbt.TupleSyntax.*
                            val fpm   = testForkedParallelism.value
                            val pw    = testPersistentWorker.value
                            val pwMax = Tags.effectiveLimit(concurrentRestrictions.value, Tags.ForkedTestGroup, 12)
                            (
                                test / streams,
                                loadedTestFrameworks,
                                testLoader,
                                test / testGrouping,
                                test / testExecution,
                                test / fullClasspath,
                                testForkedParallel.toTaskable,
                                test / javaOptions,
                                classLoaderLayeringStrategy,
                                thisProject,
                                fileConverter
                            ).flatMapN { (s, lt, tl, gp, ex, cp, fp, jo, clls, thisProj, c) =>
                                allTestGroupsTask(
                                    s,
                                    lt,
                                    tl,
                                    gp,
                                    ex,
                                    cp,
                                    fp,
                                    fpm,
                                    jo,
                                    clls,
                                    s"${Util.quoteIfNotScalaId(thisProj.id)} / ",
                                    c,
                                    pw,
                                    pwMax
                                )
                            }
                        }.value
                    ),
                    testSelected := {
                        try inputTests(testSelected).evaluated
                        finally closeClassLoader(testLoader.value)
                    },
                    testOnly := {
                        try inputTests(testSelected).evaluated
                        finally closeClassLoader(testLoader.value)
                    },
                    testQuick := {
                        try inputTests(testQuick).evaluated
                        finally closeClassLoader(testLoader.value)
                    }
                )
            )

    private def closeClassLoader(cl: ClassLoader): Unit =
        cl match {
            case c: AutoCloseable => c.close()
            case _                => ()
        }

    private def distinctParser(exs: Set[String], raw: Boolean): Parser[Seq[String]] = {
        val nonDash      = NotSpace.filter(_ != "--", _ => "<test>")
        val base         = token(Space) ~> token(nonDash, "<test>")
        val withExamples =
            if (exs.isEmpty) base
            else token(Space) ~> token(nonDash.examples(exs, check = false), "<test>")
        val single = if (raw) withExamples else base
        single.*
    }

    private def testOnlyParserWithOption: (State, Seq[String]) => Parser[(Seq[String], Seq[String], Seq[Tests.AdhocOption])] = {
        (_, defined) =>
            val selectTests = distinctParser(defined.toSet, raw = true)
            val options     = (token(Space) ~> token("--") ~> spaceDelimited("<option>")) ?? Nil
            val adhocOption = (token(Space) ~> Tests.AdhocOption.parser).?
            (adhocOption ~ selectTests ~ adhocOption ~ options).map { case (((opt1, sel), opt2), args) =>
                (sel, args, opt1.toList ::: opt2.toList)
            }
    }

    private def inputTests(key: InputKey[?]): Def.Initialize[InputTask[TestResult]] =
        inputTests0.mapReferenced(Def.mapScope(_.rescope(key.key)))

    private def wrapTestResultTask(
        testTask: Task[Tests.Output],
        digests: Map[String, sbt.util.Digest],
        cacheConfig: sbt.util.BuildWideCacheConfiguration,
        scopedStr: String,
        selected: Seq[String],
        frameworkOptions: Seq[String],
        cacheTestResult: Boolean,
        statusReporters: Seq[TestStatusReporter],
        taskName: String,
        adhocOptions: Seq[Tests.AdhocOption],
        trl: TestResultLogger,
        s: TaskStreams
    ): Def.Initialize[Task[TestResult]] =
        Def.value(testTask.map { output =>
            val cached = IncrementalTest.cachedTestNames(
                digests,
                cacheConfig,
                scopedStr,
                output.events.keySet,
                selected,
                frameworkOptions,
                cacheTestResult
            )
            statusReporters.foreach(_.restoreReports(cached))
            TestSummary.append(taskName, output, cached, adhocOptions.toVector)
            try {
                trl.run(s.log, output, taskName, cached)
                output.overall match {
                    case TestResult.Error | TestResult.Failed =>
                        throw new TestsFailedException(taskName, Some(output))
                    case _ => ()
                }
                output.overall
            } catch {
                case e: TestsFailedException if e.taskName.isEmpty =>
                    throw new TestsFailedException(taskName, e.testOutput)
            }
        })

    private lazy val inputTests0: Def.Initialize[InputTask[TestResult]] = {
        val parser = loadForParser(definedTestNames)((s, i) => testOnlyParserWithOption(s, i.getOrElse(Nil)))
        Def.inputTaskDyn {
            val (selected, frameworkOptions, adhocOptions) = parser.parsed
            val s                                          = streams.value
            val filter                                     = testFilter.value
            val config                                     = testExecution.value
            val st                                         = state.value
            val lt                                         = loadedTestFrameworks.value
            val tl                                         = testLoader.value
            val gp                                         = testGrouping.value
            val cp                                         = fullClasspath.value
            val fp                                         = testForkedParallel.value
            val fpm                                        = testForkedParallelism.value
            val jo                                         = javaOptions.value
            val clls                                       = classLoaderLayeringStrategy.value
            val thisProj                                   = thisProject.value
            val c                                          = fileConverter.value
            val pw                                         = testPersistentWorker.value
            val pwMax                                      = Tags.effectiveLimit(concurrentRestrictions.value, Tags.ForkedTestGroup, 12)
            val scopedKey                                  = resolvedScoped.value
            val trl                                        = testResultLogger.value
            val digests                                    = definedTestDigests.value
            val cacheConfig                                = Def.cacheConfiguration.value
            val scopedStr                                  = Def.resolvedScopedStr.value

            val cacheTestResult = adhocOptions.collectFirst {
                case Tests.AdhocOption.CacheTestResult(enabled) => enabled
            }.getOrElse(SysProp.cacheTestResult)

            val modifiedOpts =
                Tests.ExplicitlyRequestedNames(selected) +:
                    Tests.Filters(IncrementalTest.withCacheTestResult(cacheTestResult)(filter(selected ++ frameworkOptions))) +:
                    Tests.Argument(frameworkOptions*) +:
                    config.options

            modifiedOpts.foreach {
                case Tests.Listeners(listeners) =>
                    listeners.foreach {
                        case r: TestStatusReporter =>
                            r.setCacheTestResult(cacheTestResult)
                            if (frameworkOptions.nonEmpty) r.setArguments(frameworkOptions)
                        case _ => ()
                    }
                case _ => ()
            }

            val statusReporters = modifiedOpts.flatMap {
                case Tests.Listeners(listeners) =>
                    listeners.collect { case r: TestStatusReporter => r }
                case _ => Nil
            }

            val newConfig = config.copy(options = modifiedOpts)
            val testTask  = allTestGroupsTask(
                s,
                lt,
                tl,
                gp,
                newConfig,
                cp,
                fp,
                fpm,
                jo,
                clls,
                s"${Util.quoteIfNotScalaId(thisProj.id)} / ",
                c,
                pw,
                pwMax
            )
            val taskName = Project.showContextKey(st).show(scopedKey)

            wrapTestResultTask(
                testTask = testTask,
                digests = digests,
                cacheConfig = cacheConfig,
                scopedStr = scopedStr,
                selected = selected,
                frameworkOptions = frameworkOptions,
                cacheTestResult = cacheTestResult,
                statusReporters = statusReporters,
                taskName = taskName,
                adhocOptions = adhocOptions,
                trl = trl,
                s = s
            )
        }
    }

    private def matchesFingerprint(a: Fingerprint, b: Fingerprint): Boolean =
        (a, b) match {
            case (s1: SubclassFingerprint, s2: SubclassFingerprint) =>
                s1.isModule == s2.isModule && s1.superclassName == s2.superclassName
            case (a1: AnnotatedFingerprint, a2: AnnotatedFingerprint) =>
                a1.isModule == a2.isModule && a1.annotationName == a2.annotationName
            case _ => false
        }

    private def allTestGroupsTask(
        s: TaskStreams,
        frameworks: Map[TestFramework, Framework],
        loader: ClassLoader,
        groups: Seq[Tests.Group],
        config: Tests.Execution,
        cp: Classpath,
        forkedParallel: Boolean,
        forkedParallelism: Option[Int],
        javaOpts: Seq[String],
        strategy: ClassLoaderLayeringStrategy,
        projectPrefix: String,
        converter: FileConverter,
        persistentWorker: Boolean,
        persistentWorkerMax: Int
    ): Task[Tests.Output] =
        if (!groups.exists(_.runPolicy.isInstanceOf[Tests.SubProcess]))
            Defaults.allTestGroupsTask(
                s,
                frameworks,
                loader,
                groups,
                config,
                cp,
                forkedParallel,
                forkedParallelism,
                javaOpts,
                strategy,
                projectPrefix,
                converter,
                persistentWorker,
                persistentWorkerMax
            )
        else {
            val groupOptions   = groups.map(g => g -> Tests.processOptions(config, g.tests.toVector, s.log)).toMap
            val allTests       = groupOptions.values.flatMap(_.tests)
            val usedFrameworks = frameworks.filter { case (_, fw) =>
                allTests.exists(t => fw.fingerprints.exists(fp => matchesFingerprint(fp, t.fingerprint)))
            }
            val runners      = Defaults.createTestRunners(usedFrameworks, loader, config)
            val hasExclusive = config.tags.exists(_._1 == Tags.ExclusiveTestGroup)
            val groupTags    = if (hasExclusive) Vector.empty else config.tags

            val tasks = groups.map { group =>
                group.runPolicy match {
                    case Tests.SubProcess(forkOptions) =>
                        s.log.debug(s"Forking tests (Windows TCP worker) - target JVM: $forkOptions")
                        val forkExec = config.copy(
                            parallel = config.parallel && forkedParallel,
                            tags = groupTags
                        )
                        val tags = Vector(Tags.ForkedTestGroup -> 1) ++ groupTags ++ group.tags
                        runForkedGroup(
                            runners = runners,
                            options = groupOptions(group),
                            config = forkExec,
                            classpath = Attributed.data(cp),
                            converter = converter,
                            forkOptions = forkOptions,
                            log = s.log,
                            forkedParallelism = forkedParallelism,
                            isClassLoaderLayered = strategy != ClassLoaderLayeringStrategy.Raw,
                            tags = tags
                        )
                    case Tests.InProcess =>
                        if (javaOpts.nonEmpty) s.log.warn("javaOptions will be ignored, fork is set to false")
                        Tests(
                            frameworks,
                            loader,
                            runners,
                            groupOptions(group),
                            config.copy(tags = groupTags ++ group.tags),
                            s.log
                        )
                }
            }

            val folded  = Tests.foldTasks(tasks, config.parallel)
            val wrapped =
                if (hasExclusive)
                    TaskExtra.nop.tagw((config.tags :+ (Tags.Span -> 1))*).flatMap(_ => folded)
                else folded

            wrapped.map { out =>
                val summaries = runners.map { case (tf, r) =>
                    Tests.Summary(frameworks(tf).name, r.done())
                }
                out.copy(summaries = summaries)
            }
        }

    private def forkFingerprint(fp: Fingerprint): Fingerprint =
        fp match {
            case s: SubclassFingerprint  => new ForkTestMain.SubclassFingerscan(s)
            case a: AnnotatedFingerprint => new ForkTestMain.AnnotatedFingerscan(a)
            case other                   => sys.error(s"Unknown fingerprint type: ${other.getClass}")
        }

    private def runForkedGroup(
        runners: Map[TestFramework, Runner],
        options: Tests.ProcessedOptions,
        config: Tests.Execution,
        classpath: Seq[HashedVirtualFileRef],
        converter: FileConverter,
        forkOptions: ForkOptions,
        log: Logger,
        forkedParallelism: Option[Int],
        isClassLoaderLayered: Boolean,
        tags: Seq[(Tags.Tag, Int)]
    ): Task[Tests.Output] = {
        val loader = getClass.getClassLoader
        if (options.tests.isEmpty)
            TaskExtra.constant(Tests.Output(TestResult.Passed, Map.empty, Iterable.empty))
        else {
            def all(work: Seq[ClassLoader => Unit]): Seq[Task[Unit]] =
                work.map(f => TaskExtra.task(f(loader)).tagw((config.tags ++ tags)*))

            val main = mainTestTask(
                runners = runners,
                options = options,
                classpath = classpath,
                converter = converter,
                forkOptions = forkOptions,
                log = log,
                parallel = config.parallel,
                forkedParallelism = forkedParallelism,
                isClassLoaderLayered = isClassLoaderLayered
            ).tagw((config.tags ++ tags)*)

            main
                .dependsOn(all(options.setup)*)
                .flatMap { out =>
                    TaskExtra.joinTasks(all(options.cleanup)).join.map(_ => out)
                }
        }
    }

    private def mainTestTask(
        runners: Map[TestFramework, Runner],
        options: Tests.ProcessedOptions,
        classpath: Seq[HashedVirtualFileRef],
        converter: FileConverter,
        forkOptions: ForkOptions,
        log: Logger,
        parallel: Boolean,
        forkedParallelism: Option[Int],
        isClassLoaderLayered: Boolean
    ): Task[Tests.Output] = TaskExtra.task {
        val testsListeners = options.testListeners.collect { case l: TestsListener => l }
        val results        = mutable.Map.empty[String, SuiteResult]
        val id             = requestIds.nextLong()
        val taskDefs       = options.tests.map { td =>
            new TaskDef(td.name, forkFingerprint(td.fingerprint), td.explicitlySpecified, td.selectors)
        }
        val testRunners = runners.toSeq.map { case (tf, runner) =>
            new TestInfo.TestRunner(
                new ArrayList(tf.implClassNames.asJava),
                new ArrayList(runner.args.toList.asJava),
                new ArrayList(runner.remoteArgs.toList.asJava)
            )
        }
        val gson    = WorkerMain.mkGson()
        val cpPaths = classpath.map { ref =>
            val p = converter.toPath(ref)
            new FilePath(p.toUri, ref.contentHashStr)
        }
        val cpFiles    = classpath.map(ref => converter.toPath(ref).toFile)
        val jvmRunInfo = new RunInfo.JvmRunInfo(
            new ArrayList[String](),
            if (isClassLoaderLayered) new ArrayList(cpPaths.asJava) else new ArrayList[FilePath](),
            "",
            false
        )
        val testInfo = new TestInfo(
            true,
            jvmRunInfo,
            null,
            Terminal.isAnsiSupported,
            parallel,
            forkedParallelism.map(Int.box).orNull,
            new ArrayList(taskDefs.asJava),
            new ArrayList(testRunners.asJava)
        )

        testsListeners.foreach(_.doInit())
        val workerCp: Seq[File] = if (isClassLoaderLayered) Nil else cpFiles
        val worker              = WorkerExchange.startWorker(forkOptions, workerCp, WorkerConnection.Tcp, true)
        val output              =
            try {
                val react = new React(id, log, options.testListeners, results, worker.process)
                WorkerExchange.registerListener(react)
                try {
                    val params = gson.toJson(testInfo, testInfo.getClass)
                    val req    = s"""{ "jsonrpc": "2.0", "method": "test", "params": $params, "id": $id }"""
                    worker.println(req)
                    if (react.blockForResponse() != 0)
                        throw new MessageOnlyException("Forked test harness failed")
                    Tests.Output(Tests.overall(results.values.map(_.result)), results.toMap, Iterable.empty)
                } finally {
                    WorkerExchange.unregisterListener(react)
                }
            } finally {
                shutdownGracefully(worker)
            }
        testsListeners.foreach(_.doComplete(output.overall))
        output
    }

    private def shutdownGracefully(worker: WorkerProxy): Unit =
        try {
            if (worker.process.isAlive()) {
                try worker.println("""{ "jsonrpc": "2.0", "method": "bye", "params": {}, "id": 0 }""")
                catch { case _: Throwable => () }
                val waiter = new Thread(
                    () => {
                        try {
                            worker.blockForExitCode()
                            ()
                        } catch {
                            case _: Throwable => ()
                        }
                    },
                    "kyo-windows-fork-exit-waiter"
                )
                waiter.setDaemon(true)
                waiter.start()
                try waiter.join(gracefulExitTimeoutMs)
                catch { case _: InterruptedException => Thread.currentThread().interrupt() }
                if (worker.process.isAlive()) {
                    try worker.process.destroy()
                    catch { case _: Throwable => () }
                }
            }
        } finally {
            try worker.close()
            catch { case _: Throwable => () }
        }
}
