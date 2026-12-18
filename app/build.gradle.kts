import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import com.android.build.api.artifact.SingleArtifact
import groovy.json.JsonOutput
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.androidx.baselineprofile)
    alias(libs.plugins.ksp)
    // Applied below only when a Firebase config is present, so a checkout without one builds.
    alias(libs.plugins.google.services) apply false
}

val firebaseConfig = file("google-services.json")
if (firebaseConfig.exists()) {
    apply(plugin = libs.plugins.google.services.get().pluginId)
    tasks.configureEach {
        if (name == "processNonMinifiedReleaseGoogleServices" || name == "processBenchmarkReleaseGoogleServices") {
            enabled = false
        }
    }
} else {
    logger.lifecycle("google-services.json missing: push notifications will be inert in this build")
}

val buildId = providers.environmentVariable("MANTICORD_BUILD_ID").orElse("local")
val headCommit = providers.exec {
    workingDir(rootDir)
    commandLine("git", "rev-parse", "--verify", "HEAD")
}.standardOutput.asText.get().trim().lowercase()
val commitHash = providers.environmentVariable("MANTICORD_COMMIT_SHA").orElse(headCommit).get().lowercase()
require(Regex("[0-9a-f]{40}").matches(commitHash) && commitHash == headCommit) {
    "MANTICORD_COMMIT_SHA must be the full SHA of the checked-out HEAD"
}
val commitTimestamp = providers.exec {
    workingDir(rootDir)
    commandLine("git", "show", "--no-patch", "--format=%ct", commitHash)
}.standardOutput.asText.get().trim().toLong()
// Commit time, not CI run order or wall clock, keeps local and CI APKs on the same scale.
val updateVersionCode = (commitTimestamp - 1_577_836_800L).also {
    require(it in 1L..Int.MAX_VALUE.toLong()) { "Commit timestamp is outside the Android versionCode range" }
}.toInt()
val releaseAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
val releaseRequested = gradle.startParameter.taskNames.any { it.substringAfterLast(':').contains("Release") }

android {
    namespace = "com.discord"
    // The engine opens the Krisp models with openFd, which only works on stored entries.
    // Fonts are stored too: a deflated font is inflated and copied on every getFont at startup.
    androidResources {
        noCompress += listOf("kw", "ttf", "otf")
    }
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "dev.mantikafasi.manticord"
        minSdk = 23
        targetSdk = 36
        versionCode = updateVersionCode
        versionName = "1.0"
        resValue("string", "manticord_build_label", "Dev ${buildId.get()} ${commitHash.take(8)}")
        buildConfigField("String", "UPDATE_COMMIT_SHA", JsonOutput.toJson(commitHash))
        buildConfigField("long", "UPDATE_COMMIT_TIMESTAMP", "${commitTimestamp}L")
        buildConfigField("String", "UPDATE_BUILD_ID", JsonOutput.toJson(buildId.get()))

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("manticord") {
            // Public development identity: consistent installs, not production trust.
            storeFile = file("manticord-dev.keystore")
            storePassword = "manticord"
            keyAlias = "manticord"
            keyPassword = "manticord"
        }
    }

    sourceSets {
        // Checked-in protoc output: no protobuf Gradle plugin supports this AGP yet, so the
        // generated Java is vendored alongside the .proto it came from. See src/main/proto.
        getByName("main").java.directories.add("src/main/generated-proto")
    }

    packaging {
        jniLibs.keepDebugSymbols += "**/*.so"
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("manticord")
        }
        release {
            lint {
                checkReleaseBuilds = false
            }
            signingConfig = signingConfigs.getByName("manticord")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
        resValues = true
        viewBinding = true
    }
    bundle {
        language.enableSplit = false
    }
    lint {
        // A framework call newer than minSdk crashes older phones the first time it runs; one in
        // App.onCreate (PriorityQueue(Comparator), API 26) made the app unlaunchable on Android 7.
        // Core library desugaring is taken into account, so only calls it does not cover are flagged.
        // Run with `scripts/build.sh :app:lintDebug :plugin-api:lintDebug`; CI runs it before the debug build.
        checkOnly += setOf("NewApi")
        fatal += "NewApi"
        // Tests never ship, and analyzing them was most of lint's time on CI.
        ignoreTestSources = true
    }
    testOptions {
        // Android framework stubs return defaults instead of throwing, so plain JUnit tests can
        // construct framework types (e.g. View) when only the surrounding Kotlin logic is asserted.
        unitTests.isReturnDefaultValues = true
        execution = "ANDROIDX_TEST_ORCHESTRATOR"
        animationsDisabled = true
    }

    splits {
        abi {
            // Release builds publish one APK per architecture beside the universal one, so a phone
            // downloads only its own native libraries (about 30% smaller than the universal APK).
            // Debug builds keep the single app-debug.apk that CI artifacts and installs expect.
            isEnable = releaseRequested
            reset()
            include(*releaseAbis.toTypedArray())
            isUniversalApk = true
        }
    }
}

androidComponents {
    // Baseline-profile generation installs these beside the real app instead of over it, so it can
    // run on a daily-use device without touching that install's data. Their package is not in
    // google-services.json, so they build as a checkout without Firebase config does.
    onVariants(selector().withBuildType("nonMinifiedRelease")) { variant ->
        variant.applicationId.set("dev.mantikafasi.manticord.benchmark")
    }
    onVariants(selector().withBuildType("benchmarkRelease")) { variant ->
        variant.applicationId.set("dev.mantikafasi.manticord.benchmark")
    }
    onVariants(selector().withBuildType("release")) { variant ->
        val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
        val artifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
        val manifestFile = layout.buildDirectory.file("outputs/update/${variant.name}/update-manifest.json")
        val sourceSha = commitHash
        val sourceTimestamp = commitTimestamp
        val expectedVersionCode = updateVersionCode
        val expectedApkCount = releaseAbis.size + 1
        tasks.register("generateReleaseUpdateManifest") {
            group = "build"
            description = "Generate updater metadata for the exact signed universal release APK"
            dependsOn("assembleRelease")
            inputs.dir(apkDirectory)
            inputs.property("commitSha", sourceSha)
            inputs.property("commitTimestamp", sourceTimestamp)
            inputs.property("versionCode", expectedVersionCode)
            outputs.file(manifestFile)
            doLast {
                val directory = apkDirectory.get().asFile.canonicalFile
                val artifacts = requireNotNull(artifactsLoader.load(apkDirectory.get())) {
                    "Release APK output metadata is missing"
                }
                // The per-architecture splits share the universal APK's build identity; the Worker
                // takes their digests from the release assets themselves.
                require(artifacts.elements.size == expectedApkCount) {
                    "Expected the universal APK and one APK per architecture; build with a Release task"
                }
                val output = artifacts.elements.single { element -> element.filters.isEmpty() }
                val apk = File(output.outputFile).canonicalFile
                require(apk.parentFile == directory && apk.name == "app-universal-release.apk" && apk.isFile) {
                    "Expected exactly one produced app-universal-release.apk"
                }
                require(artifacts.applicationId == "dev.mantikafasi.manticord" &&
                    output.versionCode == expectedVersionCode && !output.versionName.isNullOrBlank()) {
                    "Release APK metadata does not match this build"
                }
                val digest = MessageDigest.getInstance("SHA-256")
                apk.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var count = input.read(buffer)
                    while (count != -1) {
                        digest.update(buffer, 0, count)
                        count = input.read(buffer)
                    }
                }
                val manifest = linkedMapOf(
                    "commitSha" to sourceSha,
                    "commitTimestamp" to sourceTimestamp,
                    "versionCode" to output.versionCode,
                    "versionName" to output.versionName,
                    "sha256" to digest.digest().joinToString("") { "%02x".format(it) },
                    "size" to apk.length(),
                    "packageName" to artifacts.applicationId,
                )
                manifestFile.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText(JsonOutput.toJson(manifest) + "\n")
                }
            }
        }
    }
}

// The AAR's SamplesReadyCallback runs *after* nativeDataIsRecorded. Intercept the actual
// AudioRecord read instead, leaving WebRTC's mute, timestamps and JNI buffer lifetime intact.
// Only transform our pinned dependency, never the shared library or screen-share playback.
abstract class PrepareVoiceRuntime : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val original: RegularFileProperty
    @get:OutputFile abstract val runtime: RegularFileProperty

    @TaskAction
    fun prepare() {
        val recorder = "org/webrtc/audio/WebRtcAudioRecord"
        val manager = "org/webrtc/audio/WebRtcAudioManager"
        val bridge = "com/discord/rtcconnection/mediaengine/MicCapture"
        val hooks = mutableListOf<String>()
        fun instrument(bytes: ByteArray): ByteArray {
            val reader = ClassReader(bytes)
            val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
            reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
                ): MethodVisitor {
                    val target = super.visitMethod(access, name, descriptor, signature, exceptions)
                    return object : MethodVisitor(Opcodes.ASM9, target) {
                        override fun visitMethodInsn(op: Int, owner: String, method: String, desc: String, itf: Boolean) {
                            when {
                                name == "isLowLatencyInputSupported" && owner == manager &&
                                    method == "isLowLatencyOutputSupported" && desc == "(Landroid/content/Context;)Z" -> {
                                    // Prefer Java input over OpenSL input. Leave low-latency playback alone.
                                    hooks.add(name)
                                    visitInsn(Opcodes.POP)
                                    visitInsn(Opcodes.ICONST_0)
                                }
                                name == "initRecording" && owner == recorder &&
                                    method == "createAudioRecordOnMOrHigher" && desc == "(IIIII)Landroid/media/AudioRecord;" -> {
                                    hooks.add(name)
                                    visitVarInsn(Opcodes.ALOAD, 0)
                                    visitFieldInsn(Opcodes.GETFIELD, recorder, "audioManager", "Landroid/media/AudioManager;")
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, bridge, "create",
                                        "(IIIIILandroid/media/AudioManager;)Landroid/media/AudioRecord;", false)
                                }
                                name == "run" && owner == "android/media/AudioRecord" &&
                                    method == "read" && desc == "(Ljava/nio/ByteBuffer;I)I" -> {
                                    hooks.add(name)
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, bridge, "read",
                                        "(Landroid/media/AudioRecord;Ljava/nio/ByteBuffer;I)I", false)
                                }
                                else -> super.visitMethodInsn(op, owner, method, desc, itf)
                            }
                        }
                    }
                }
            }, 0)
            return writer.toByteArray()
        }

        val targets = setOf("$recorder.class", "$recorder\$AudioRecordThread.class", "$manager.class")
        val output = rewrite(original.get().asFile.readBytes()) { file, bytes ->
            if (file != "classes.jar") bytes else rewrite(bytes) { entry, code ->
                if (entry in targets) instrument(code) else code
            }
        }
        check(hooks.sorted() == listOf("initRecording", "isLowLatencyInputSupported", "run")) {
            "WebRTC capture changed. Review microphone hooks before building: $hooks"
        }
        runtime.get().asFile.writeBytes(output)
    }

    private fun rewrite(bytes: ByteArray, transform: (String, ByteArray) -> ByteArray): ByteArray {
        val result = ByteArrayOutputStream()
        ZipInputStream(bytes.inputStream()).use { input ->
            ZipOutputStream(result).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    output.putNextEntry(ZipEntry(entry.name).apply { time = 0 })
                    output.write(transform(entry.name, input.readBytes()))
                    output.closeEntry()
                }
            }
        }
        return result.toByteArray()
    }
}

val prepareVoiceRuntime = tasks.register<PrepareVoiceRuntime>("prepareVoiceRuntime") {
    original.set(layout.projectDirectory.file("../third_party/webrtc-discord-333.5/webrtc-discord-333.5.aar"))
    runtime.set(layout.buildDirectory.file("voice-runtime/webrtc.aar"))
}

dependencies {
    implementation(project(":plugin-api"))
    compileOnly(libs.infer.annotation)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(libs.streamsupport.cfuture)
    implementation(libs.apng)
    implementation(libs.photoeditor)
    implementation(libs.androidsvg)
    implementation(libs.billing)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.dynamicanimation)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.exoplayer.core)
    implementation(libs.exoplayer.ui)
    implementation(libs.camerakit)
    implementation(libs.cameraview)
    implementation(libs.colorpicker)
    implementation(libs.flexbox)
    implementation(libs.flexinput) {
        exclude(group = "com.camerakit", module = "camerakit")
        exclude(group = "com.camerakit", module = "jpegkit")
    }
    implementation(libs.fresco)
    implementation(libs.fresco.drawee.span)
    implementation(libs.fresco.vito.source)
    implementation(libs.fresco.vito.options)
    implementation(libs.fresco.vito.core)
    implementation(libs.fresco.vito.core.java.impl)
    implementation(libs.fresco.vito.provider)
    implementation(libs.fresco.vito.view)
    compileOnly(libs.fresco.middleware)
    implementation(libs.fresco.animated.gif)
    implementation(libs.fresco.animated.webp)
    implementation(libs.fresco.animated.base)
    implementation(libs.firebase.messaging)
    implementation(libs.protobuf.java)
    implementation(libs.gson)
    implementation(libs.kronos.android)
    implementation(libs.kryo)
    ksp(project(":cache-codegen"))
    implementation(libs.lottie)
    implementation(libs.material)
    implementation(libs.okhttp)
    implementation(libs.okio)
    implementation(libs.persistent.cookie.jar)
    implementation(libs.play.services.ads.identifier)
    implementation(libs.retrofit)
    implementation(libs.retrofit.adapter.rxjava)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.rxjava)
    implementation(libs.rxandroid)
    implementation(libs.realtime.blur.view)
    implementation(libs.simpleast)
    implementation(libs.ucrop)
    implementation(libs.androidndkgif)
    implementation(files(prepareVoiceRuntime.flatMap { it.runtime }))
    implementation(libs.zxing.scanner) {
        exclude(group = "com.android.support")
    }
    implementation(variantOf(libs.zstd) { artifactType("aar") })
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestUtil(libs.androidx.test.orchestrator)
    baselineProfile(project(":baselineprofile"))
    //debugImplementation(libs.leakcanary)
}


