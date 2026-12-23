import scala.util.matching.Regex
import Regex.Groups
import scala.sys.process.*
import java.nio.file.{ Files, Paths }
import java.io.File
import scala.scalanative.build.NativeConfig
import org.typelevel.scalacoptions.{ ScalacOption, ScalacOptions }
import org.typelevel.scalacoptions.ScalaVersion
import org.typelevel.scalacoptions.ScalaVersion.V3_0_0
import scala.Ordering.Implicits.*
import scala.jdk.CollectionConverters.*

Global / onChangedBuildSource := ReloadOnSourceChanges

scalaVersion := "3.10.1"

lazy val root = project
  .in(file("."))
  .aggregate(scalals.jvm, scalals.native)
  .settings(
    name := "scalals",
    organization := "com.github.avdv",
    crossPaths := false,
    outputPath ~= (p => p + "_root"),
    publishM2 / skip := false,
    publish := {},
    publishLocal := {},
    Compile / packageSrc / publishArtifact := false,
    Compile / packageDoc / publishArtifact := false,
  )

val sharedSettings = Seq(
  publish / skip := true,
  tpolecatDevModeOptions ++= Set(
    ScalacOption("-rewrite", _ => true),
    ScalacOptions.newSyntax,
    ScalacOptions.scala3Source("3.4-migration", _ >= ScalaVersion.V3_4_0),
  ),
)

def generateConstants(base: File): File =
  base.mkdirs()
  val outputFile = base / "constants.scala"
  val cc = sys.env.getOrElse("CC", "clang")
  val output = scala.io.Source.fromString(s"$cc -E -P jvm/src/main/c/constants.scala.c".!!)
  val definition = "_(S_[^ ]+) = ((?:0[xX])?[0-9]+)".r
  val shift = "[(] *((?:0[xX])?[0-9]+) *>> *((?:0[xX])?[0-9]+) *[)]".r

  def evalShifts(s: String): String =
    val replaced = shift.replaceAllIn(
      s,
      _ match
        case Groups(CNumber(lhs), CNumber(rhs)) => (lhs >> rhs).toString,
    )
    if replaced == s then s
    else evalShifts(replaced)
  end evalShifts

  val constants = for
    line <- output.getLines()
    case Groups(name, CNumber(value)) <- definition.findFirstMatchIn(evalShifts(line))
  yield f"val $name%s: Int = $value%#x"

  io.IO.write(
    outputFile,
    s"""package de.bley.scalals
       |
       |object UnixConstants {
       |  ${constants.mkString("\n  ")}
       |}
       |""".stripMargin,
  )
  outputFile
end generateConstants

lazy val targetTriplet = settingKey[Option[String]]("describes target platform for native compilation")

lazy val scalals =
  // select supported platforms
  crossProject(JVMPlatform, NativePlatform)
    .crossType(CrossType.Full)
    .in(file("."))
    .enablePlugins(BuildInfoPlugin)
    .settings(sharedSettings)
    .settings(
      buildInfoKeys := Seq[BuildInfoKey](name, version, scalaVersion, sbtVersion),
      buildInfoPackage := "de.bley.scalals",
      libraryDependencies ++= Seq(
        "com.github.scopt" %% "scopt" % "4.2.0",
        "org.scalameta" %% "munit" % "1.3.7" % Test,
      ),
    )
    // configure JVM settings
    .jvmEnablePlugins(GraalVMNativeImagePlugin)
    .jvmSettings(
      Compile / sourceGenerators += Def.task {
        Seq(generateConstants((Compile / sourceManaged).value / "de" / "bley" / "scalals"))
      }.taskValue,
      Compile / run / fork := true,
      Compile / run / javaOptions += "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
      Compile / packageSrc / mappings := {
        val conv = fileConverter.value
        (Compile / packageSrc / mappings).value.map { case mapping @ (from, to) =>
          if from.name == "Core.scala" && conv.toPath(from).iterator.asScala.contains(Paths.get("shared")) then
            from -> to.replace("Core.scala", "CoreShared.scala")
          else mapping
        }
      },
      graalVMNativeImageOptions ++= Seq(
        "--no-fallback",
        "-H:-CheckToolchain",
        "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
        s"-H:ReflectionConfigurationFiles=${(baseDirectory.value / "graal-config.json").absolutePath}",
      ),
    )
    // configure Scala-Native settings
    .nativeSettings(
      targetTriplet := None,
      libraryDependencies += "io.github.cquiroz" %% "scala-java-time" % "2.11.0",
      nativeConfig := Def.uncached {
        val config = nativeConfig.value
        val nixCFlagsCompile = for
          flags <- sys.env.get("NIX_CFLAGS_COMPILE").toList
          flag <- flags.split(" +") if flag.nonEmpty
        yield flag

        val nixCFlagsLink = for
          flags <- sys.env.get("NIX_CFLAGS_LINK").toList
          flag <- flags.split(" +") if flag.nonEmpty
        yield flag

        config
          // FIXME remove -fno-sanitize=undefined for scala-native > 0.5.14
          //       (see https://github.com/scala-native/scala-native/issues/5858)
          .withCompileOptions("-Wall" :: nixCFlagsCompile ++ config.compileOptions :+ "-fno-sanitize=undefined")
          .withBaseName {
            val target = targetTriplet.value.fold("") { t =>
              val Array(arch, _, os, _) = t.split("-", 4)
              s"-$os-$arch"
            }
            "scalals" + target
          }
          // FIXME remove -fno-sanitize=undefined for scala-native > 0.5.14
          //       (see https://github.com/scala-native/scala-native/issues/5858)
          .withLinkingOptions(nixCFlagsLink :+ "-fno-sanitize=undefined")
          .withMultithreading(Some(false))
          .withTargetTriple(targetTriplet.value)
      },
    )
