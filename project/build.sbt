// Wire the in-tree `sbt-kyo-test` plugin into the meta-build so that build.sbt
// can call `.enablePlugins(kyo.test.sbt.KyoTestPlugin)` directly. The
// plugin is also declared as a regular `sbt-kyo-test` project in the
// root build.sbt for external publication. ScalaJSPlugin and
// ScalaNativePlugin (referenced by the JS/Native companions) come
// from `project/plugins.sbt`.
Compile / unmanagedSourceDirectories +=
    baseDirectory.value.getParentFile / "kyo-test" / "sbt" / "src" / "main" / "scala"

// Wire the in-tree `kyo-doctest-plugin` plugin into the meta-build so build.sbt
// can reference `KyoDoctestPlugin` + its setting keys without resolving the
// plugin from ivy. Eliminates the chicken-and-egg of "plugin must be published
// to load the build that publishes the plugin."
Compile / unmanagedSourceDirectories ++= {
    val src = baseDirectory.value.getParentFile / "kyo-doctest" / "plugin" / "src" / "main"
    Seq(src / "scala", src / "scala-3")
}

// The doctest formatter calls scalafmt-core in-process, at the version .scalafmt.conf pins, since scalafmt refuses a config
// naming another version. It cannot fetch one at run time: the scalafmt-dynamic-core sbt-scalafmt brings has no downloader.
libraryDependencies += "org.scalameta" %% "scalafmt-core" % {
    val conf = IO.read(baseDirectory.value.getParentFile / ".scalafmt.conf")
    """(?m)^\s*version\s*=\s*"?([^"\s]+)"?""".r.findFirstMatchIn(conf).map(_.group(1))
        .getOrElse(sys.error("no version in .scalafmt.conf"))
}
