import com.android.build.gradle.LibraryExtension
import java.util.Locale
import org.gradle.api.tasks.compile.JavaCompile

plugins {
    id("com.android.library")
}

android {
    namespace = "me.trinitrix.mirax.wfdhelper"
    compileSdk = 36

    defaultConfig {
        minSdk = 34
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
        resValues = false
    }

    androidResources {
        enable = false
    }
}

val packageHelperJar = tasks.register("packageHelperJar") {
    group = "build"
    description = "Package standalone mirax-helper.jar dex for adb shell app_process"
    outputs.file(layout.buildDirectory.file("outputs/helper/mirax-helper.jar"))

    doLast {
        val compileReleaseJava = tasks.named<JavaCompile>("compileReleaseJavaWithJavac").get()
        val androidExt = project.extensions.getByType<LibraryExtension>()
        val sdkDir = androidExt.sdkDirectory
        val androidJar = File(sdkDir, "platforms/android-${androidExt.compileSdk}/android.jar")
        val osIsWindows = System.getProperty("os.name").lowercase(Locale.ROOT).contains("windows")
        val d8 = File(
            sdkDir,
            "build-tools/${androidExt.buildToolsVersion}/" + if (osIsWindows) "d8.bat" else "d8",
        )
        if (!androidJar.isFile) {
            throw GradleException("Missing android.jar: ${androidJar.absolutePath}")
        }
        if (!d8.isFile) {
            throw GradleException("Missing d8: ${d8.absolutePath}")
        }
        val classesDir = compileReleaseJava.destinationDirectory.get().asFile
        val classFiles = project
            .fileTree(classesDir) {
                include("me/trinitrix/mirax/**/*.class")
            }.files
            .sortedBy { it.absolutePath }
        if (classFiles.isEmpty()) {
            throw GradleException("No helper classes found under ${classesDir.absolutePath}")
        }
        val outJar = layout.buildDirectory.file("outputs/helper/mirax-helper.jar").get().asFile
        outJar.parentFile.mkdirs()
        if (outJar.exists()) {
            outJar.delete()
        }
        val command = mutableListOf(
            d8.absolutePath,
            "--min-api",
            "30",
            "--lib",
            androidJar.absolutePath,
            "--output",
            outJar.absolutePath,
        )
        command.addAll(classFiles.map { it.absolutePath })
        val exitCode = ProcessBuilder(command).directory(projectDir).inheritIO().start().waitFor()
        if (exitCode != 0) {
            throw GradleException("d8 failed ($exitCode)")
        }
    }
}

afterEvaluate {
    val compileReleaseJava = tasks.named<JavaCompile>("compileReleaseJavaWithJavac")
    packageHelperJar.configure {
        dependsOn(compileReleaseJava)
        inputs.files(
            compileReleaseJava.map {
                it.destinationDirectory.asFileTree.matching {
                    include("me/trinitrix/mirax/**/*.class")
                }
            },
        )
    }
}
