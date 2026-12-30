import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

group = "com.carlom.klardrop"
version = "1.0-SNAPSHOT"

plugins {
  alias(deps.plugins.kotlin.multiplatform) apply false
  alias(deps.plugins.android.application) apply false
  alias(deps.plugins.android.library) apply false
  alias(deps.plugins.android.kmp.library) apply false
  alias(deps.plugins.jetbrains.compose) apply false
  alias(deps.plugins.compose.compiler) apply false
  alias(deps.plugins.kotlin.serialization) apply false
  alias(deps.plugins.sqldelight) apply false
}

/**
 * `true` when this build should declare the Kotlin/Native linuxArm64 target.
 *
 * Kotlin/Native 2.4 ships no compiler for a linux-aarch64 *host* (supported hosts are
 * linux x64, windows x64, and macOS). On `ubuntu-26.04-arm` the plugin disables
 * linuxArm64, `linkReleaseExecutableLinuxArm64` is SKIPPED, and Gradle still exits 0 —
 * which is how the nightly arm64 tarball lost its engine. The release jobs therefore
 * cross-compile that target from ubuntu-26.04 by passing `-Pklardrop.forceLinuxArm64=true`
 * and installing the aarch64 multiarch headers and libraries. The cinterop `.def` files
 * select those with `compilerOpts.linux_arm64` / `linkerOpts.linux_arm64`, so the cross
 * compile does not index the host's x86_64 headers or link its x86_64 shared objects.
 *
 * An ordinary x64 `./gradlew build` leaves the target off: that build does not install
 * the aarch64 dev packages, and no consumer of it wants the cross compile.
 */
val hostCanBuildLinuxArm64: Boolean =
  findProperty("klardrop.forceLinuxArm64")?.toString() == "true" ||
    !(System.getProperty("os.name") == "Linux" &&
      System.getProperty("os.arch") in setOf("amd64", "x86_64"))

allprojects {
  extra["hostCanBuildLinuxArm64"] = hostCanBuildLinuxArm64
  repositories {
    google()
    mavenCentral()
  }
}

subprojects {

  val javaVersion = JavaVersion.VERSION_21
  val javaTarget = JvmTarget.fromTarget(javaVersion.toString())

  pluginManager.withPlugin("com.android.application") {
    configure<ApplicationExtension> {
      compileOptions {
        sourceCompatibility = javaVersion
        targetCompatibility = javaVersion
      }
    }
  }

  tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions.jvmTarget = javaTarget
  }

  tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = javaVersion.toString()
    targetCompatibility = javaVersion.toString()
  }

  // Temporary: PR CI sets klardrop.iosSimulatorId so iosSimulatorArm64Test runs
  // on one chosen simulator. Unset locally and in other workflows, so Kotlin's
  // default device selection is unchanged. See
  // https://github.com/actions/runner-images/issues/15553
  tasks.withType<KotlinNativeSimulatorTest>().configureEach {
    val pinnedSimulatorId = providers.gradleProperty("klardrop.iosSimulatorId")
    if (pinnedSimulatorId.isPresent) {
      device.set(pinnedSimulatorId)
    }
  }

  // Workaround for Kotlin 2.4.20 swift-export bug:
  // swift-export emits a fatalError @_spi stub plus the default-body implementation for opt-in
  // (@ExperimentalSerializationApi -> @_spi) interface members inside the same extension,
  // causing "invalid redeclaration" Swift compile errors.
  // Removal condition: can be removed when Kotlin fixes this bug in swift-export;
  // check by deleting this post-processing step and building the app.
  //
  // Kotlin 2.5 moved `outputPath` off the Gradle-generated parameters type. It is an
  // extension (`outputDirectory.dir("files")`), so `getOutputPath()` is absent and calling
  // it fails task creation (`iosSimulatorArm64SwiftExport` during the Xcode embed script).
  val swiftExportTaskClass = try {
    @Suppress("UNCHECKED_CAST")
    Class.forName("org.jetbrains.kotlin.gradle.plugin.mpp.apple.swiftexport.tasks.SwiftExportTask") as Class<Task>
  } catch (_: ClassNotFoundException) {
    null
  }
  if (swiftExportTaskClass != null) {
    tasks.withType(swiftExportTaskClass).configureEach {
      val params = javaClass.getMethod("getParameters").invoke(this)
      val outputDir = swiftExportOutputDir(params)
      doLast {
        val dir = outputDir.orNull?.asFile ?: return@doLast
        if (!dir.exists()) return@doLast
        val duplicateSpiStubRegex = Regex(
          """(?s)(\n[ \t]*@_spi\([^)]*\)\n[ \t]*public func [^{]*\{)\n[ \t]*fatalError\("'[^']*' is an @_spi requirement that must be implemented by Swift conformers"\)\n[ \t]*\}(?=\1)"""
        )
        dir.walkTopDown()
          .filter { it.isFile && it.extension == "swift" }
          .forEach { file ->
            val content = file.readText()
            val patched = duplicateSpiStubRegex.replace(content, "")
            if (patched != content) {
              file.writeText(patched)
            }
          }
      }
    }
  }
}

/**
 * Directory of generated Swift sources for a Swift Export task.
 *
 * Kotlin 2.4 exposes this as `SwiftExportTaskParameters.outputPath`. Kotlin 2.5 removed that
 * member; the generated files live at `outputDirectory/files`.
 */
@Suppress("UNCHECKED_CAST")
fun swiftExportOutputDir(params: Any): org.gradle.api.provider.Provider<org.gradle.api.file.Directory> {
  val paramsClass = params.javaClass
  val getOutputPath = paramsClass.methods.find { it.name == "getOutputPath" && it.parameterCount == 0 }
  if (getOutputPath != null) {
    return getOutputPath.invoke(params) as org.gradle.api.provider.Provider<org.gradle.api.file.Directory>
  }
  val outputDirectory = paramsClass.getMethod("getOutputDirectory").invoke(params) as org.gradle.api.file.DirectoryProperty
  return outputDirectory.dir("files")
}

/**
 * Fails `check` when a public ABI dump (api/) mentions an implementation package, and runs the
 * Kotlin ABI check. Used by the modules with committed ABI dumps (:klardrop-common, :presentation).
 */
fun Project.kotlinApiGuard() {
  val apiDumpDir = layout.projectDirectory.dir("api")
  val checkNoLeakedImplementationTypes = tasks.register("checkNoLeakedImplementationTypes") {
    group = "verification"
    description = "Verifies that no forbidden implementation types are exposed in the public ABI dump."
    inputs.dir(apiDumpDir)
    val dumpDir = apiDumpDir.asFile
    val forbidden = listOf(
      "com.squareup.wire",
      "app.cash.sqldelight",
      "com.carlonzo.ukey2",
      "com.google.security",
      "com.google.location.nearby",
      "sharing.nearby",
      "location.nearby",
    )
    doLast {
      if (!dumpDir.exists()) return@doLast
      val offending = mutableListOf<String>()
      dumpDir.walkTopDown().filter { it.isFile }.forEach { file ->
        file.useLines { lines ->
          lines.forEachIndexed { index, line ->
            val normalized = line.replace('/', '.')
            for (pkg in forbidden) {
              if (pkg in normalized) {
                offending.add("${file.relativeTo(dumpDir.parentFile)}:${index + 1} [$pkg]: $line")
                break
              }
            }
          }
        }
      }
      if (offending.isNotEmpty()) {
        throw GradleException("Forbidden package leaks detected in API dumps:\n" + offending.joinToString("\n"))
      }
    }
  }

  pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
    extensions.configure<KotlinMultiplatformExtension> {
      @OptIn(ExperimentalAbiValidation::class)
      abiValidation {
      }
    }
    tasks.named("check") {
      dependsOn("checkKotlinAbi")
      dependsOn(checkNoLeakedImplementationTypes)
    }
  }
}

listOf(":klardrop-common", ":presentation").forEach {
  project(it) {
    kotlinApiGuard()
  }
}
