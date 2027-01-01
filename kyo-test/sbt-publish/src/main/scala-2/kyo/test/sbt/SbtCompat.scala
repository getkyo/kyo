package kyo.test.sbt

import org.portablescala.sbtplatformdeps.PlatformDepsPlugin
import sbt.*

private[sbt] object SbtCompat {
    val platformCrossVersion: Def.Initialize[CrossVersion] =
        PlatformDepsPlugin.autoImport.platformDepsCrossVersion
}
