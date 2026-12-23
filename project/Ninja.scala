/*
 * Drop this into the `project` directory of your scala-native project (needs version 0.4.9+)
 *
 * Now, you can build your project with ninja: `sbt runNinja`
 *
 * Note: this only compiles the .ll and .c(pp) files to .o files and produces a resulting binary,
 *       the heavy lifting of generating .ll files is still done by the sbt scala-native plugin
 *       especially including re-generating the .ll files each time
 */

package scala.scalanative
package build

import scala.scalanative.build.*
import scala.scalanative.sbtplugin.ScalaNativePlugin.autoImport.*
import scala.scalanative.sbtplugin.Utilities.*
import scala.scalanative.linker.ReachabilityAnalysis

import sbt.*
import CacheImplicits.given
import Keys.*
import java.nio.file.{ Files, Path, Paths }
import scala.scalanative.sbtplugin.ScalaNativePlugin
import scala.sys.process.*
import scala.concurrent.*
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.Duration
import scala.util.chaining.*
import scala.jdk.CollectionConverters.*
import java.nio.file.StandardOpenOption
import java.io.Writer
import java.nio.charset.StandardCharsets.UTF_8
import xsbti.{ FileConverter, HashedVirtualFileRef }

/** Internal utilities to interact with Ninja. */
object Ninja extends AutoPlugin:
  implicit private val sharedScope: scala.scalanative.util.Scope = scala.scalanative.util.Scope.unsafe()

  override def requires = ScalaNativePlugin

  implicit class RichPath(val path: Path) extends AnyVal:
    def abs: String = path.toAbsolutePath.toString

  override def trigger = allRequirements

  object autoImport:
    val ninja = taskKey[HashedVirtualFileRef]("build ninja file")
    val runNinja = taskKey[Unit]("run ninja")
    val ninjaCompileFile = settingKey[Path]("file with ninja build rules")
    val ninjaCompile = taskKey[HashedVirtualFileRef]("generate ninja compile file")

  import autoImport.*

  override lazy val projectSettings = Seq(
    ninja := ninjaTask.value,
    ninjaCompile := ninjaCompileTask.value,
    ninjaCompileFile := target.value.toPath / "compile.ninja",
    runNinja := Def.uncached(runNinjaTask.value),
  )

  lazy val runNinjaTask =
    Def.uncachedTask {
      val conv = fileConverter.value
      Process(Seq("ninja", "-f", conv.toPath(ninja.value).abs)).!
    }

  // we need access to NativeLib which is private to scala.scalanative.
  // so, just use reflection to invoke the methods as a workaround.
  private val nativeLibClass = Class.forName("scala.scalanative.build.NativeLib$")
  private val nativeLibModule = nativeLibClass.getField("MODULE$").get(null)

  /** Name of directory that contains native code: "scala-native" */
  val nativeCodeDir = "scala-native"

  private def makeAccessible(f: java.lang.reflect.Method) =
    f.tap(_.setAccessible(true))

  private val unpackNativeCodeMethod =
    nativeLibClass.getDeclaredMethod("unpackNativeCode", classOf[NativeLib]).pipe(makeAccessible)

  private val findNativePathsMethod =
    nativeLibClass.getDeclaredMethod("findNativePaths", classOf[Path]).pipe(makeAccessible)

  private def unpackNativeCode(nativelib: NativeLib): Path =
    unpackNativeCodeMethod.invoke(nativeLibModule, nativelib).asInstanceOf[Path]

  private def findNativePaths(destPath: Path): Seq[Path] =
    findNativePathsMethod.invoke(nativeLibModule, destPath).asInstanceOf[Seq[Path]]

  private def configureNativeLibrary(
      initialConfig: Config,
      analysis: ReachabilityAnalysis.Result,
      destPath: Path,
      descriptor: Option[Descriptor],
  ): Config =
    configureNativeLibraryMethod
      .invoke(nativeLibModule, initialConfig, analysis, destPath, descriptor)
      .asInstanceOf[Config]

  private def loadDescriptor(path: Path): Option[Descriptor] =
    loadDescriptorMethod.invoke(nativeLibModule, path).asInstanceOf[Option[Descriptor]]

  private val loadDescriptorMethod =
    nativeLibClass
      .getDeclaredMethod(
        "loadDescriptor",
        classOf[Path],
      )
      .pipe(makeAccessible)

  private val configureNativeLibraryMethod =
    nativeLibClass
      .getDeclaredMethod(
        "configureNativeLibrary",
        classOf[Config],
        classOf[ReachabilityAnalysis.Result],
        classOf[Path],
        classOf[Option[?]],
      )
      .pipe(makeAccessible)

  lazy val ninjaCompileTask =
    Def.cachedTask {
      val outfile = ninjaCompileFile.value
      val conv = fileConverter.value
      val logger = streams.value.log.toLogger

      val config =
        val mainClass = (Compile / selectMainClass).value
        val classpath = (Compile / fullClasspath).value.map(a => conv.toPath(a.data))
        val baseDir = crossTarget.value

        scala.scalanative.build.Config.empty
          .withLogger(logger)
          .withMainClass(mainClass)
          .withClassPath(classpath)
          .withCompilerConfig(nativeConfig.value)
          .withBaseDir(baseDir.toPath())
      end config

      val writer = Files.newBufferedWriter(outfile, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE)
      logger.info(s"generating $outfile")

      val fclasspath = NativeLib.filterClasspath(config.classPath)
      val fconfig = config.withClassPath(fclasspath)

      // create optimized code and generate ll
      val entries = ScalaNative.entries(fconfig)

      val result = for
        linked <- ScalaNative.link(fconfig, entries)
        _ = ScalaNative.logLinked(fconfig, linked, "ninja")
        optimized <- ScalaNative.optimize(fconfig, linked)
        codegen <- ScalaNative.codegen(fconfig, optimized)
        generated <- Future.sequence(codegen)
      yield
        // find native libs
        val nativelibs = NativeLib.findNativeLibs(fconfig)

        // compile all libs
        val objectPaths =
          val libObjectPaths = nativelibs
            .map { unpackNativeCode }
            .map { destPath =>
              val paths = findNativePaths(destPath)
              val nativeCodePath = destPath.resolve(nativeCodeDir)
              val descriptor = loadDescriptor(nativeCodePath)
              val projConfig = configureNativeLibrary(config, optimized, nativeCodePath, descriptor)
              val perFileOptions = descriptor.toSeq.flatMap(_.perFileOptions)
              addBuildStatements(writer, projConfig, paths, nativeCodePath, perFileOptions)
            }
            .flatten

          // compile generated ll
          val llObjectPaths = addBuildStatements(writer, fconfig, generated, null, Nil)

          libObjectPaths ++ llObjectPaths
        end objectPaths

        writer.write(addExe(objectPaths))
        writer.write(addDefaultTarget("$program"))
        writer.close()
        conv.toVirtualFile(outfile): HashedVirtualFileRef
      end result
      Await.result(result, Duration.Inf)
    }

  lazy val ninjaTask =
    Def.cachedTask {
      val logger = streams.value.log.toLogger
      val baseDir = crossTarget.value
      val conv = fileConverter.value
      val config =
        val mainClass = (Compile / selectMainClass).value
        val classpath = (Compile / fullClasspath).value.map(a => conv.toPath(a.data))

        scala.scalanative.build.Config.empty
          .withLogger(logger)
          .withBaseDir(baseDir.toPath)
          .withMainClass(mainClass)
          .withClassPath(classpath)
          .withCompilerConfig(nativeConfig.value)
      end config
      val outpath = config.artifactPath
      val ninjaBuild = (target.value / "build.ninja").toPath

      val fclasspath = NativeLib.filterClasspath(config.classPath)
      val fconfig = config.withClassPath(fclasspath)
      val incdir = sourceDirectory.value / "main" / "c" / "include"

      val entries = ScalaNative.entries(fconfig)

      val linkResult = ScalaNative.link(fconfig, entries).map { linked =>
        ScalaNative.logLinked(fconfig, linked, "ninja")

        val writer =
          Files.newBufferedWriter(ninjaBuild, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE)
        logger.info(s"generating $ninjaBuild")

        writer.write(addRules(config, linked, outpath, incdir.toPath))

        writer.write(s"include ${ninjaCompileFile.value}\n\n")
        writer.close()

        conv.toVirtualFile(ninjaBuild): HashedVirtualFileRef
      }

      Await.result(linkResult, Duration.Inf)
    }

  def addExe(objectsPaths: Seq[Path]): String =
    val paths =
      for p <- objectsPaths
      yield p.abs

    s"build $$program: exe ${paths.mkString(" ")}\n\n"

  def addDefaultTarget(name: String): String = s"default $name\n\n"

  def addRules(config: Config, linkerResult: ReachabilityAnalysis.Result, outpath: Path, incdir: Path): String =
    val configFlags =
      val multithreadingEnabled =
        if config.compilerConfig.multithreadingSupport then Seq("-DSCALANATIVE_MULTITHREADING_ENABLED")
        else Nil
      val usingCppExceptions =
        if config.usingCppExceptions then Seq("-DSCALANATIVE_USING_CPP_EXCEPTIONS")
        else Nil
      val allowTargetOverrrides =
        config.compilerConfig.targetTriple.map(_ => s"-Wno-override-module")
      multithreadingEnabled ++ usingCppExceptions ++ allowTargetOverrrides
    end configFlags
    val cflags = opt(config) ++: flto(config) ++: ninja_target(config) ++: configFlags :+ "-fvisibility=hidden"

    val links =
      val srclinks = linkerResult.links.map(_.name)
      val gclinks = config.gc.links
      // We need extra linking dependencies for:
      // * libdl for our vendored libunwind implementation.
      // * libpthread for process APIs and parallel garbage collection.
      // * Dbghelp for windows implementation of unwind libunwind API
      val platformsLinks =
        if config.targetsWindows then Seq("dbghelp")
        else if config.targetsOpenBSD || config.targetsNetBSD then Seq("pthread")
        else Seq("pthread", "dl")
      srclinks ++ gclinks ++ platformsLinks
    end links
    val linkopts = linkOpts(config) ++ links.map("-l" + _)
    val linkflags = flto(config) ++ ninja_target(config) ++ linkOptimize(config)
    val ltoName = lto(config).getOrElse("none")

    s"""|clang = ${config.clang.abs}
        |clangpp = ${config.clangPP.abs}
        |
        |cflags = ${cflags.mkString(" ")}
        |
        |ldflags = ${linkflags.mkString(" ")}
        |ldopts = ${linkopts.mkString(" ")}
        |
        |program = $outpath
        |
        |rule cc
        |  command = $$clang -std=gnu11 $$cflags $$auxflags $$fileflags -isystem $incdir -c $$in -o $$out
        |  description = compile object file (${config.gc.name} gc, $ltoName lto)
        |
        |rule ll
        |  command = $$clang $$cflags -c $$in -o $$out
        |  description = compile ll file (${config.gc.name} gc, $ltoName lto)
        |
        |rule cpp
        |  command = $$clangpp -std=c++11 $$cflags $$auxflags $$fileflags -isystem $incdir -c $$in -o $$out
        |  description = compile c++ file (${config.gc.name} gc, $ltoName lto)
        |
        |rule exe
        |  command = $$clangpp $$ldflags $$in -o $$out $$ldopts
        |  description = link exe (${config.gc.name} gc, $ltoName lto)
        |
        |""".stripMargin
  end addRules

  def addBuildStatements(
      writer: Writer,
      config: Config,
      files: Seq[Path],
      nativeCodePath: Path,
      perFileOptions: Seq[PerFileOptions],
  ): Seq[Path] =
    files.map { path =>
      if path.endsWith("windows/time.c") then
        // FIXME patch time.c and remove all #define's and tzset function
        val lines = for
          line <- scala.io.Source.fromFile(path.toFile).getLines()
          if !line.startsWith("#define") && !line.contains("_tzset")
        yield line

        Files.write(path, lines.toList.asJava, UTF_8)
      end if
      val fileOptions = PerFileOptions.optionsFor(perFileOptions, nativeCodePath, path)
      val inpath = path.abs
      val outpath = inpath + oExt
      val isCpp = inpath.endsWith(cppExt)
      val isLl = inpath.endsWith(llExt)
      val objPath = Paths.get(outpath)

      val rule = if isCpp then "cpp" else if isLl then "ll" else "cc"

      writer.write(s"build $objPath: $rule $inpath\n")

      if fileOptions.nonEmpty then writer.write(s"  fileflags = ${fileOptions.mkString(" ")}\n")

      if config.compileOptions.nonEmpty then
        val filteredOptions = filterCompileOptions(config)
        writer.write(s"  auxflags = ${filteredOptions.mkString(" ")}\n")
      writer.write('\n')

      objPath
    }

  private def isRiscv64(config: Config): Boolean =
    config.compilerConfig.targetTriple.exists(_.contains("riscv64"))

  private def filterCompileOptions(config: Config): Seq[String] =
    if isRiscv64(config) then config.compileOptions.filterNot(_ == "-D__SCALANATIVE_DELIMCC")
    else config.compileOptions

  /** Object file extension: ".o" */
  val oExt = ".o"

  /** C++ file extension: ".cpp" */
  val cppExt = ".cpp"

  /** LLVM intermediate file extension: ".ll" */
  val llExt = ".ll"

  /** List of source patterns used: ".c, .cpp, .S" */
  val srcExtensions = Seq(".c", cppExt, ".S")

  private def linkOpts(config: Config): Seq[String] =
    // Avoid linking libraries (defined after this option) that are not used.
    // scala-native does this for its own link line too, so the flag has to be repeated here.
    val asNeeded =
      if config.targetsWindows || config.targetsMac then Seq.empty
      else Seq("-Wl,--as-needed")

    // Strip symbols from every release binary, not just release-full ones.
    // Debug builds are left untouched so they stay debuggable.
    val strip =
      config.mode match
        case Mode.Debug => Seq.empty
        case _          => Seq("-s")

    config.linkingOptions ++ asNeeded ++ strip ++ {
      config.mode match
        // disable UB sanitizer in debug mode
        case Mode.Debug => Seq("-fno-sanitize=all")
        case _          => Seq.empty
    }
  end linkOpts

  private def lto(config: Config): Option[String] =
    (config.mode, config.LTO) match
      case (Mode.Debug, _)             => None
      case (_: Mode.Release, LTO.None) => None
      case (_: Mode.Release, lto)      => Some(lto.name)

  private def flto(config: Config): Seq[String] =
    lto(config).fold[Seq[String]] {
      Seq()
    } { name => Seq(s"-flto=$name") }

  private def ninja_target(config: Config): Seq[String] =
    config.compilerConfig.targetTriple match
      case Some(tt) => Seq("-target", tt)
      case None     => Seq("-Wno-override-module")

  private def opt(config: Config): Seq[String] =
    config.mode match
      // disable UB sanitizer in debug mode
      case Mode.Debug       => List("-O0", "-fno-sanitize=all")
      case Mode.ReleaseFast => List("-O2", "-Xclang", "-O2")
      case Mode.ReleaseFull => List("-O3", "-Xclang", "-O3")
      case Mode.ReleaseSize => List("-Os", "-Xclang", "-Oz")

  /** Optimisation level passed to the link step. Zig only enables section garbage collection for non-debug link steps,
    * so this must be present in release builds even though it does not affect code generation there.
    */
  private def linkOptimize(config: Config): Seq[String] =
    config.mode match
      case Mode.Debug       => Seq.empty
      case Mode.ReleaseFast => Seq("-O2")
      case Mode.ReleaseFull => Seq("-O3")
      case Mode.ReleaseSize => Seq("-Oz")
end Ninja
