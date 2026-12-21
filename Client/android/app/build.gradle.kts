import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Never pick up signing credentials from the checkout by convention.
val signingProperties = providers.gradleProperty("chirpSigningProperties")
    .orElse(providers.environmentVariable("CHIRP_SIGNING_PROPERTIES"))
    .orNull?.takeIf { it.isNotBlank() }?.let { rootProject.file(it) }

// Keep the day and night paintings identical on both platforms. Package only the
// two current panoramas, never the rest of the asset catalog or its metadata.
val tideAssets = layout.buildDirectory.dir("generated/tide-assets")
val prepareTide = tasks.register<Sync>("prepareTide") {
    val source = rootProject.file("../apple/Shared/Brand.xcassets/ChirpTidePanorama.imageset")
    for (name in listOf("ChirpTidePanorama.jpg", "ChirpTidePanorama-dark.jpg")) {
        val painting = source.resolve(name)
        inputs.file(painting)
        from(painting) { into("artwork") }
    }
    val windowsArt = rootProject.file("../windows/Chirp/Assets/Art")
    for (name in listOf("Coast.jpg", "Gulls.png", "SettingsGulls.png")) {
        val painting = windowsArt.resolve(name)
        inputs.file(painting)
        from(painting) { into("artwork") }
    }
    into(tideAssets)
}

// Keep stable asset names even in shrunk APKs. Only the invitation is shared with Apple.
val soundAssets = layout.buildDirectory.dir("generated/room-sounds")
val prepareRoomSounds = tasks.register<Sync>("prepareRoomSounds") {
    for (language in listOf("CN", "EN")) {
        for (name in listOf("Join", "Left", "Warning", "SecurityRestored")) {
            val clip = rootProject.file("../VoiceFiles/$language/$name$language.mp3")
            inputs.file(clip)
            from(clip) { into("sounds/$language") }
        }
    }
    val invitation = rootProject.file("../apple/Shared/Resources/Sounds/VerificationNeeded.m4a")
    inputs.file(invitation)
    from(invitation) { into("sounds"); rename { "verification_needed.m4a" } }
    into(soundAssets)
}

val rnnoiseDirectory = layout.buildDirectory.dir("generated/rnnoise")
val rnnoiseAssets = layout.buildDirectory.dir("generated/rnnoise-assets")
val prepareRNNoise = tasks.register<Exec>("prepareRNNoise") {
    val repository = rootProject.projectDir.resolve("../..")
    inputs.files(repository.resolve("scripts/prepare-rnnoise.py"),
        repository.resolve("Client/apple/Patches/rnnoise-model-loading.patch"),
        repository.resolve("Client/apple/Patches/rnnoise-0.2-apple/os_support.h"),
        repository.resolve("Client/apple/Audio/Sources/ChirpAudio/RNNoise-LICENSE.txt"))
    outputs.dir(rnnoiseDirectory)
    outputs.dir(rnnoiseAssets)
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
        repository.resolve("scripts/prepare-rnnoise.py"),
        "--output", rnnoiseDirectory.get().asFile)
    doLast {
        copy {
            from(repository.resolve("Client/apple/Audio/Sources/ChirpAudio/RNNoise-LICENSE.txt"))
            into(rnnoiseAssets.get().dir("licenses"))
        }
    }
}
val webrtcLicenses = layout.buildDirectory.dir("generated/webrtc-licenses")
val prepareLicenses = tasks.register<Sync>("prepareLicenses") {
    for (name in listOf("LICENSE", "PATENTS")) {
        val notice = file("src/main/cpp/webrtc/$name")
        inputs.file(notice)
        from(notice) { into("licenses/webrtc") }
    }
    into(webrtcLicenses)
}
tasks.configureEach {
    if (name == "preBuild") dependsOn(prepareTide, prepareRoomSounds)
    if (name == "preBuild") dependsOn(prepareLicenses)
    if (name == "preBuild" || name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(prepareRNNoise)
}

android {
    namespace = "cn.youzifeile.chirp"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "cn.youzifeile.chirp.android"
        minSdk = 35
        targetSdk = 37
        // Android upgrades use versionCode. Chirp displays and reports the build within each versionName.
        versionCode = 51
        versionName = "2026.12.22"
        buildConfigField("int", "CLIENT_BUILD", "11")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild.cmake.arguments += "-DCHIRP_RNNOISE_DIR=${rnnoiseDirectory.get().asFile}"
    }

    sourceSets["main"].assets.directories.add("../../apple/MLS/Sources/ChirpMLS/Resources")
    sourceSets["main"].assets.directories.add(rnnoiseAssets.get().asFile.absolutePath)
    sourceSets["main"].assets.directories.add(tideAssets.get().asFile.absolutePath)
    sourceSets["main"].assets.directories.add(soundAssets.get().asFile.absolutePath)
    sourceSets["main"].assets.directories.add(webrtcLicenses.get().asFile.absolutePath)
    androidResources.noCompress += listOf("mp3", "m4a")
    val identityVectors = rootProject.file("../../internal/identity/testdata").absolutePath
    sourceSets["test"].resources.directories.add(identityVectors)
    sourceSets["test"].resources.directories.add(rootProject.file("../../internal/group/testdata").absolutePath)
    sourceSets["test"].resources.directories.add(rootProject.file("../../internal/testv6/testdata").absolutePath)
    sourceSets["androidTest"].assets.directories.add(identityVectors)

    signingConfigs {
        signingProperties?.let { config ->
            val props = Properties().apply { config.inputStream().use { load(it) } }
            fun required(name: String) = requireNotNull(props.getProperty(name)?.takeIf { it.isNotEmpty() }) {
                "Missing Android signing property $name"
            }
            create("release") {
                storeFile = config.parentFile.resolve(required("storeFile"))
                storeType = required("storeType")
                storePassword = required("storePassword")
                keyAlias = required("keyAlias")
                keyPassword = required("keyPassword")
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // Local emulator tests also need x86_64.
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            ndk { abiFilters += "arm64-v8a" }
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    // The in-app language picker must work offline, including App Bundle installs.
    bundle { language { enableSplit = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}

dependencies {
    // Keep inherited runtime and test libraries on compatible stable releases.
    constraints {
        implementation(libs.collection.ktx)
        implementation(libs.savedstate.core)
        implementation(libs.savedstate.compose)
        implementation(libs.savedstate.ktx)
        implementation(libs.navigationevent.core)
        implementation(libs.navigationevent.compose)
        implementation(libs.autofill)
        implementation(libs.graphics.path)
        implementation(libs.camera.viewfinder)
        implementation(libs.appcompat)
        implementation(libs.customview)
        implementation(libs.drawerlayout)
        implementation(libs.fragment)
        implementation(libs.loader)
        implementation(libs.viewpager)
        implementation(libs.vector.animated)
        implementation(libs.media3.muxer)
        implementation(libs.emoji)
        implementation(libs.poolingcontainer)
        implementation(libs.window)
        implementation(libs.atomicfu)
        implementation(libs.guava)
        implementation(libs.auto.value.annotations)
        testImplementation(libs.hamcrest.core)
        androidTestImplementation(libs.hamcrest.core)
        androidTestImplementation(libs.hamcrest.library)
        androidTestImplementation(libs.test.junit)
    }
    implementation(platform(libs.kotlin.bom))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.graphics.shapes)
    implementation(libs.compose.material)

    implementation(libs.activity.compose)
    implementation(libs.adaptive.core)
    implementation(libs.core)
    implementation(libs.datastore)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.telecom)
    implementation(libs.coroutines)
    implementation(libs.serialization)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing)
    implementation(libs.okhttp) { version { strictly(libs.versions.okhttp.get()) } }
    implementation(libs.okio)
    implementation(project(":livekit"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.test.junit)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.rules)
    androidTestImplementation(libs.espresso.core)
    debugImplementation(libs.compose.test.manifest)
}
