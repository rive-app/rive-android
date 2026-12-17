import app.rive.gradle.ExtractNativeSymbolsTask
import app.rive.gradle.VerifyNativeReleaseTask
import com.android.build.api.artifact.SingleArtifact
import com.palantir.gradle.gitversion.VersionDetails
import groovy.lang.Closure
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.jetbrains.dokka.gradle.DokkaTask

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.allopen)
    alias(libs.plugins.dokka)
    alias(libs.plugins.dropshots)
    alias(libs.plugins.git.version)
    alias(libs.plugins.maven.publish)
}

// Bridge to the Git Version Details Groovy plugin.
val versionDetails: Closure<VersionDetails> by extra
val details = versionDetails()
val publishGroupId = "app.rive"
val publishVersion: String = details.lastTag
val publishArtifactId = "rive-android"

// Enable removing miniaudio to reduce binary size
val audioEnabled = !project.hasProperty("noAudio")
// Enable removing scripting to reduce binary size
val scriptingEnabled = !project.hasProperty("noScripting")
// Enable ASAN support when debugging
val asanEnabled = project.hasProperty("asan")

android {
    compileSdk = 36
    ndkVersion = libs.versions.ndk.get()
    namespace = "app.rive.runtime.kotlin"

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = libs.versions.composeCompiler.get()
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    defaultConfig {
        minSdk = 21
        targetSdk = 36

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                // Used during PR matrix builds to build each architecture as a separate job
                // Also useful for local testing
                if (project.hasProperty("abiFilters")) {
                    // Take a comma-separated string from the project property,
                    // split it into a list, and trim whitespace from each item
                    val abiList =
                        project.property("abiFilters").toString().split(',').map { it.trim() }
                    abiFilters += abiList
                } else {
                    // Default to building all when no property is passed
                    abiFilters += listOf("x86", "x86_64", "armeabi-v7a", "arm64-v8a")
                }
                arguments +=
                    listOf(
                        "-DCMAKE_VERBOSE_MAKEFILE=1",
                        "-DRIVE_ANDROID_ROOT=${rootProject.projectDir.absolutePath}",
                        "-DANDROID_ALLOW_UNDEFINED_SYMBOLS=ON",
                        "-DANDROID_CPP_FEATURES=no-exceptions no-rtti",
                        "-DANDROID_STL=c++_shared",
                        // Support for 16kb page sizes, necessary for NDK r27
                        // Can remove when upgrading to r28+
                        // https://developer.android.com/guide/practices/page-sizes#compile-r27
                        "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                        // Toggle miniaudio
                        "-DWITH_RIVE_AUDIO=${if (audioEnabled) "ON" else "OFF"}",
                        // Toggle scripting
                        "-DWITH_SCRIPTING=${if (scriptingEnabled) "ON" else "OFF"}",
                        // Needed for ASAN support (if enabled)
                        // See https://developer.android.com/ndk/guides/asan#building
                        // and https://developer.android.com/ndk/guides/cmake#android_arm_mode
                        "-DANDROID_ARM_MODE=${if (asanEnabled) "arm" else "thumb"}",
                        // Enable ASAN if requested
                        "-DENABLE_ASAN=${if (asanEnabled) "ON" else "OFF"}",
                    )
            }
        }
    }

    val javaVersion = JavaVersion.VERSION_11
    compileOptions {
        sourceCompatibility = javaVersion
        targetCompatibility = javaVersion
    }
    kotlinOptions {
        jvmTarget = javaVersion.toString()
        // This module implements its own experimental semantics, focus, and deferred rendering
        // APIs, and its own implementation APIs. The markers remain on the published declarations
        // and are still enforced for downstream consumers.
        freeCompilerArgs += listOf(
            "-opt-in=app.rive.ExperimentalRiveSemantics",
            "-opt-in=app.rive.ExperimentalRiveFocus",
            "-opt-in=app.rive.ExperimentalDeferredRendering",
            "-opt-in=app.rive.RiveImplementationApi",
            // Compiles interface members with bodies to JVM default methods, keeping DefaultImpls
            // for clients built against older versions. Without it, a member added with a body
            // (such as FontFallbackStrategy's getFont with languages) is abstract to Java
            // implementers and throws AbstractMethodError on ones compiled before it existed.
            "-Xjvm-default=all-compatibility",
        )
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val aar = variant.artifacts.get(SingleArtifact.AAR)
        val ndkDirectory = sdkComponents.ndkDirectory
        val nativeTools = ndkDirectory.map { ndk ->
            ndk.asFile.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty()
                .map { it.resolve("bin") }
                .single { it.resolve("llvm-readelf").isFile || it.resolve("llvm-readelf.exe").isFile }
        }
        val readelfFile = nativeTools.map { bin ->
            bin.resolve("llvm-readelf").takeIf { it.isFile } ?: bin.resolve("llvm-readelf.exe")
        }
        val releaseAbis =
            providers.gradleProperty("abiFilters")
                .map { value -> value.split(',').map { it.trim() } }
                .orElse(listOf("x86", "x86_64", "armeabi-v7a", "arm64-v8a"))
        val verifyNativeRelease = tasks.register<VerifyNativeReleaseTask>("verifyReleaseNativeLibraries") {
            group = "verification"
            description =
                "Checks stripping, JNI exports, and ELF TLS relocations in the release AAR."
            this.aar.set(aar)
            abis.set(releaseAbis.map { it.toSet() })
            readelf.fileProvider(readelfFile)
        }
        val extractNativeSymbols = tasks.register<ExtractNativeSymbolsTask>("extractReleaseNativeSymbols") {
            group = "build"
            description = "Extracts debug companions matching the packaged release native libraries."
            dependsOn(verifyNativeRelease)
            mergedLibraries.set(variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS))
            this.aar.set(aar)
            readelf.fileProvider(readelfFile)
            objcopy.fileProvider(nativeTools.map { bin ->
                bin.resolve("llvm-objcopy").takeIf { it.isFile } ?: bin.resolve("llvm-objcopy.exe")
            })
            abis.set(releaseAbis.map { it.toSet() })
            releaseVersion.set(publishVersion)
            ndkVersion.set(android.ndkVersion)
            outputDirectory.set(layout.buildDirectory.dir("intermediates/native-symbols/${variant.name}"))
        }
        val nativeSymbolsZip = tasks.register<Zip>("nativeSymbolsZip") {
            group = "build"
            description = "Packages matching Rive and libc++ debug companions for release."
            from(extractNativeSymbols.flatMap { it.outputDirectory })
            destinationDirectory.set(layout.buildDirectory.dir("outputs/native-symbols"))
            archiveBaseName.set(publishArtifactId)
            archiveVersion.set(publishVersion)
            archiveClassifier.set("native-symbols")
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
        // Attach a classifier artifact so ordinary AAR consumers do not download the symbols.
        publishing.publications.withType<MavenPublication>().configureEach {
            artifact(nativeSymbolsZip)
        }
        // Guard the actual publication tasks, including Vanniktech's Central staging repository.
        tasks.withType<AbstractPublishToMaven>().configureEach {
            dependsOn(verifyNativeRelease)
        }
    }
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)

    implementation(composeBom)
    implementation(libs.android.volley)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.customview)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.startup.runtime)
    // Required until minSdk >= 23
    // https://github.com/KeepSafe/ReLinker?tab=readme-ov-file#who-needs-relinker
    implementation(libs.relinker)

    // Used by Compose previews and UI tests
    debugImplementation(composeBom)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    // Used to debug Compose recompositions
    debugImplementation(libs.rebugger)

    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.mockk.agent)
    testImplementation(libs.mockk.android)

    androidTestImplementation(composeBom)
    androidTestImplementation(libs.androidx.activity.compose)
    androidTestImplementation(libs.androidx.compose.foundation.layout)
    androidTestImplementation(libs.androidx.compose.material3)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.test.ext.junit.ktx)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotlin.test.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}

allOpen {
    // Allows mocking for classes without opening them for release builds
    annotation("androidx.annotation.OpenForTesting")
}

// Clean up native build and generated files
tasks.named<Delete>("clean") {
    delete(
        layout.projectDirectory.dir(".cxx"),
        layout.projectDirectory.dir("src/main/cpp/dependencies"),
        layout.projectDirectory.dir("src/main/cpp/out"),
    )
}

// HTML output is published to api.rive.app/android/<version>/. Dokka emits a
// browsable site (nested index.html files), which is what the S3/CloudFront
// hosting expects — GFM markdown is not servable as a site.
tasks.named<DokkaTask>("dokkaHtml") {
    // Module display name shown as the docs title/header
    moduleName.set("Rive Android")
    dokkaSourceSets.named("main") {
        noAndroidSdkLink.set(false)
        reportUndocumented.set(true)
    }
    outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
}

mavenPublishing {
    // `true` will automatically publish the artifact to Maven Central Portal.
    publishToMavenCentral(true)
    signAllPublications()
    coordinates(publishGroupId, publishArtifactId, publishVersion)

    // Mostly self-explanatory metadata
    pom {
        name.set(publishArtifactId)
        description.set(
            "Rive is an agent-native 2D and 3D engine for games, apps, and interactive UI. " +
                "Build with your coding agent through the Rive CLI, or by hand in the Rive " +
                "Editor, on the same files. Open-source runtimes, no royalties or runtime fees. " +
                "Rive files play natively on every major platform."
        )
        url.set("https://rive.app")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://github.com/rive-app/rive-android/blob/master/LICENSE")
            }
        }

        developers {
            developer {
                id.set("erikuggeldahl")
                name.set("Erik Uggeldahl")
                email.set("erik@rive.app")
                roles.set(listOf("Android DevRel"))
            }
            developer {
                id.set("wisemuji")
                name.set("Suhyeon Kim")
                email.set("suhyeon@rive.app")
                roles.set(listOf("Android DevRel"))
            }
            developer {
                id.set("luigi-rosso")
                name.set("Luigi Rosso")
                email.set("luigi@rive.app")
                roles.set(listOf("Founder", "CTO"))
            }
            developer {
                id.set("umberto-sonnino")
                name.set("Umberto Sonnino")
                email.set("umberto@rive.app")
                roles.set(listOf("Original Author"))
            }
            developer {
                id.set("mjtalbot")
                name.set("Maxwell Talbot")
                roles.set(listOf("Original Contributor"))
            }
        }

        // Version control info
        scm {
            connection.set("scm:git:git@github.com:rive-app/rive-android.git")
            developerConnection.set("scm:git:ssh://git@github.com:rive-app/rive-android.git")
            url.set("https://github.com/rive-app/rive-android/")
        }
    }
}
