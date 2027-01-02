package kyo.test.sbt

import sbt.*

private[sbt] object SbtCompat:
    val platformCrossVersion: Def.Initialize[CrossVersion] =
        Def.setting(CrossVersion.binary)
end SbtCompat
