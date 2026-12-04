// HeyTV app module. M1 = CinemaHQ accessibility driver + command router + MCP/HTTP control server.
// M2 = "hey tv" wake word (sherpa-onnx open-vocabulary KWS) + Silero VAD + Whisper Unchained STT,
// using the same sherpa-onnx 2.0.3 AAR/model bootstrap as GymCoach (SHA-256 verified downloads).
import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
}

abstract class EnsureSherpaAssetsTask : DefaultTask() {
    @get:OutputFile
    abstract val aarFile: RegularFileProperty

    @get:OutputDirectory
    abstract val kwsDir: DirectoryProperty

    @get:OutputFile
    abstract val vadFile: RegularFileProperty

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02X".format(it) }
    }

    private fun downloadAndVerify(url: String, dest: File, expectedSha256: String) {
        if (dest.exists() && sha256Hex(dest).equals(expectedSha256, ignoreCase = true)) {
            return
        }
        dest.parentFile.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        logger.lifecycle("Downloading $url -> ${dest.name}")
        URI(url).toURL().openStream().use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        val actual = sha256Hex(tmp)
        check(actual.equals(expectedSha256, ignoreCase = true)) {
            tmp.delete()
            "SHA-256 mismatch for $url: expected $expectedSha256, got $actual"
        }
        if (dest.exists()) dest.delete()
        check(tmp.renameTo(dest)) { "Could not move $tmp to $dest" }
    }

    @TaskAction
    fun run() {
        val targetAar = aarFile.get().asFile
        val targetKwsDir = kwsDir.get().asFile
        val targetVad = vadFile.get().asFile

        downloadAndVerify(
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-static-link-onnxruntime-2.0.3.aar",
            dest = targetAar,
            expectedSha256 = "7744A3A8F08F017D59C2D8ED8D9B700345561F5ABE9F4E06DC6EAEF3A0B977B4",
        )
        downloadAndVerify(
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
            dest = targetVad,
            expectedSha256 = "9E2449E1087496D8D4CABA907F23E0BD3F78D91FA552479BB9C23AC09CBB1FD6",
        )
        // The "-mobile" build of this model crashes in onnxruntime ('/downsample/Reshape_1') on the
        // first decode, on device and on desktop. The standard build works, so use that. The marker
        // file forces a re-download when the source changes.
        val kwsSource = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
        val marker = File(targetKwsDir, "SOURCE")
        val requiredKws = listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt")
        val upToDate = marker.exists() && marker.readText().trim() == kwsSource
        if (!upToDate || requiredKws.any { !File(targetKwsDir, it).exists() }) {
            val tarFile = File(temporaryDir, "$kwsSource.tar.bz2")
            downloadAndVerify(
                url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$kwsSource.tar.bz2",
                dest = tarFile,
                expectedSha256 = "F170013B4716E41B62B9BFD809687C207CEF798EF9BC6534D524E17AF9B6561A",
            )
            val extractDir = File(temporaryDir, "kws-extract").apply { deleteRecursively(); mkdirs() }
            val proc = ProcessBuilder("tar", "-xjf", tarFile.absolutePath, "-C", extractDir.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "tar extraction failed: $out" }
            val unpacked = File(extractDir, kwsSource)
            targetKwsDir.mkdirs()
            File(unpacked, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").copyTo(File(targetKwsDir, "encoder.int8.onnx"), overwrite = true)
            File(unpacked, "decoder-epoch-12-avg-2-chunk-16-left-64.onnx").copyTo(File(targetKwsDir, "decoder.onnx"), overwrite = true)
            File(unpacked, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx").copyTo(File(targetKwsDir, "joiner.int8.onnx"), overwrite = true)
            File(unpacked, "tokens.txt").copyTo(File(targetKwsDir, "tokens.txt"), overwrite = true)
            marker.writeText(kwsSource)
        }
    }
}

val ensureSherpaAssets by tasks.registering(EnsureSherpaAssetsTask::class) {
    description = "Downloads and SHA-256 verifies sherpa-onnx AAR, Zipformer KWS model, and Silero VAD model."
    aarFile.set(layout.projectDirectory.file("libs/sherpa-onnx-static-link-onnxruntime-2.0.3.aar"))
    kwsDir.set(layout.projectDirectory.dir("src/main/assets/sherpa/kws"))
    vadFile.set(layout.projectDirectory.file("src/main/assets/sherpa/vad/silero_vad.onnx"))
}

tasks.named("preBuild") {
    dependsOn(ensureSherpaAssets)
}

android {
    namespace = "dev.shirazi.heytv"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "dev.shirazi.heytv"
        // Target box is "a slightly older phone": Android 10+ covers it.
        minSdk = 29
        targetSdk = 36
        versionCode = 4
        versionName = "0.4.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
            // x86_64 for the avd_api33 emulator prototype; skip with -PphoneOnly.
            if (!providers.gradleProperty("phoneOnly").isPresent) abiFilters += "x86_64"
        }
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    androidResources {
        // sherpa-onnx maps model assets directly through AAssetManager.
        noCompress += listOf("onnx", "ort", "txt", "wav")
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.3.aar"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.nanohttpd)
    // ADB client (mobile.dev, Apache-2.0): HeyTV connects to its own box's network ADB to press real
    // remote keys and force-stop apps on Android < 13, where accessibility services can't.
    implementation("dev.mobile:dadb:2.0.0")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}
