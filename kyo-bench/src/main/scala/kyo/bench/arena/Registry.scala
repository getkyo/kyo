package kyo.bench.arena

import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import scala.jdk.CollectionConverters.*

object Registry:

    def classes(): Seq[Class[? <: ArenaBench[?]]] =
        findClasses(this.getClass.getPackage.getName)
            .map(_.asSubclass(classOf[ArenaBench[?]]))
            .sortBy(_.getSimpleName())

    def instantiate(cls: Class[? <: ArenaBench[?]]): ArenaBench[?] =
        cls.getConstructors.find(_.getParameterCount == 0) match
            case Some(ctor) =>
                try ctor.newInstance().asInstanceOf[ArenaBench[?]]
                catch case e: InvocationTargetException => throw e.getCause
            case None =>
                kyo.bug(s"Class ${cls.getSimpleName} does not have an empty constructor")
    end instantiate

    private def isBenchClass(fileName: String): Boolean =
        fileName.endsWith("Bench.class") && fileName != "ArenaBench.class"

    private def findClasses(packageName: String): Seq[Class[?]] =
        val codeSource              = Path.of(getClass.getProtectionDomain.getCodeSource.getLocation.toURI)
        val packagePrefix           = packageName.replace('.', '/') + "/"
        val classFiles: Seq[String] =
            if Files.isDirectory(codeSource) then
                val packageDir = Path.of(codeSource.resolve(packagePrefix).toString.replace("test-", ""))
                val entries    = Files.list(packageDir)
                try
                    entries.iterator().asScala
                        .map(_.getFileName.toString)
                        .filter(isBenchClass)
                        .toVector
                finally entries.close()
                end try
            else
                val zip = new ZipFile(codeSource.toFile)
                try
                    zip.entries().asScala
                        .filterNot(_.isDirectory)
                        .map(_.getName)
                        .collect {
                            case name if name.startsWith(packagePrefix) =>
                                name.substring(packagePrefix.length)
                        }
                        .filter(rel => !rel.contains('/') && isBenchClass(rel))
                        .toVector
                finally zip.close()
                end try
        classFiles.map(fileName => getClass(fileName, packageName))
    end findClasses

    private def getClass(className: String, packageName: String): Class[?] =
        Class.forName(packageName + "." + className.substring(0, className.lastIndexOf('.')))

end Registry
