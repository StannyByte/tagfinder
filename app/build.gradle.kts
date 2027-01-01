plugins {
    id("com.android.application")
    id("com.chaquo.python")
    id("org.jetbrains.kotlin.plugin.compose")
}
// Private/development builds have no public updater endpoint. Set only for an
// explicitly approved public release channel when building the signed APK.
val publicUpdateRepository = providers.gradleProperty("tagFinderPublicUpdateRepo").orElse("").get().trim()
require(publicUpdateRepository.isEmpty() ||
    Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}/[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}").matches(publicUpdateRepository)) {
    "tagFinderPublicUpdateRepo must be an owner/repository slug, not a URL or token"
}

// Explicit isolated emulator-only installer QA. Uses a disposable test
// signer and a different package; never enables GitHub or alters release.
val updaterQa = providers.gradleProperty("tagFinderUpdaterQa").orElse("false").get()=="true"
val updaterQaCode = providers.gradleProperty("tagFinderUpdaterQaCode").orElse("1000").get().toInt()
val updaterQaKey = providers.gradleProperty("tagFinderUpdaterQaKeystore").orNull
require(!updaterQa || (publicUpdateRepository.isEmpty() && updaterQaCode in 1000..9999 &&
    updaterQaKey!=null && file(updaterQaKey).isFile)) {
    "Updater QA requires an empty public channel and an explicit disposable fixture keystore"
}

// Generate only the disposable instrumentation archives under build/, not Git.
val updaterFixtureAssets = layout.buildDirectory.dir("generated/updater-test-assets")
val generateUpdaterTestFixtures = tasks.register<Exec>("generateUpdaterTestFixtures") {
    val script = rootProject.file("scripts/create_updater_test_apks.py")
    inputs.file(script)
    outputs.dir(updaterFixtureAssets)
    doFirst {
        val sdk = providers.environmentVariable("ANDROID_HOME")
            .orElse(providers.environmentVariable("ANDROID_SDK_ROOT")).orNull
            ?: error("Set ANDROID_HOME to generate the synthetic updater test archives")
        val output = updaterFixtureAssets.get().asFile.resolve("update-fixtures")
        project.delete(output)
        val fixtureTools = listOf("37.0.0","36.0.0").firstOrNull {
            file("$sdk/build-tools/$it/aapt2").isFile
        } ?: error("Install Android Build Tools 37.0.0 or 36.0.0")
        commandLine("python3", script.absolutePath, "--sdk", sdk, "--build-tools", fixtureTools, "--output", output.absolutePath)
    }
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("AndroidTestAssets") }.configureEach {
    dependsOn(generateUpdaterTestFixtures)
}

android {
    sourceSets.getByName("androidTest").assets.srcDir(updaterFixtureAssets.get().asFile)
    namespace = "dev.stannybyte.tiledogs"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.stannybyte.tiledogs"
        minSdk = 33
        targetSdk = 37
        buildConfigField("String", "PUBLIC_UPDATE_REPOSITORY", "\"$publicUpdateRepository\"")
        versionCode = 18
        versionName = "0.5.5"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    // Never declare sideload privileges in debug or development APKs.
    if (publicUpdateRepository.isNotEmpty()) {
        sourceSets.getByName("release").manifest.srcFile("src/publicUpdater/AndroidManifest.xml")
    }
    if (updaterQa) {
        sourceSets.getByName("debug").manifest.srcFile("src/publicUpdater/AndroidManifest.xml")
        signingConfigs.create("updaterQa") {
            storeFile = file(requireNotNull(updaterQaKey))
            storePassword = "synthetic-test-only"
            keyAlias = "fixture"
            keyPassword = "synthetic-test-only"
            storeType = "PKCS12"
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = if(updaterQa) ".updaterqa" else ".debug"
            if(updaterQa)signingConfig=signingConfigs.getByName("updaterQa")
        }
        release { isMinifyEnabled = false }
    }
}
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        if(updaterQa) variant.outputs.forEach {
            it.versionCode.set(updaterQaCode)
            it.versionName.set("qa-"+updaterQaCode)
        }
    }
}
chaquopy {
    defaultConfig {
        version = "3.14"
        pip {
            install("aiohttp==3.14.5")
            install("certifi==2026.11.20")
            install("yarl==1.25.1")
            install("multidict==6.9.1")
            install("frozenlist==1.8.0")
            install("attrs==26.1.0")
            install("propcache==0.5.4")
            install("aiohappyeyeballs==2.7.1")
            install("aiosignal==1.4.0")
            install("idna==3.22")
        }
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.08.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("org.maplibre.gl:android-sdk-opengl:13.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
