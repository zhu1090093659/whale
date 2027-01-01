import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// CI passes the release key and build number through the environment; a local build has neither and stays unsigned.
fun env(name: String): String? = providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }
val releaseKeystore = env("WHALE_KEYSTORE_FILE")

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// No Firebase classes, components or configuration resources in a standalone APK.
val withFcm = file("google-services.json").isFile
if (withFcm) apply(plugin = "com.google.gms.google-services")

android {
    sourceSets.getByName("main").java.srcDir(if (withFcm) "src/fcm/java" else "src/local/java")
    if (withFcm) {
        for (variant in listOf("debug", "release")) {
            sourceSets.getByName(variant).manifest.srcFile("src/fcm/AndroidManifest.xml")
        }
    }
    namespace = "dev.dsh.whale"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.dsh.whale"
        minSdk = 31
        targetSdk = 35
        versionCode = env("WHALE_VERSION_CODE")?.toInt() ?: 1
        versionName = env("WHALE_VERSION_NAME") ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    if (releaseKeystore != null) signingConfigs.create("release") {
        storeFile = file(releaseKeystore)
        storePassword = env("WHALE_KEYSTORE_PASSWORD")
        keyAlias = env("WHALE_KEY_ALIAS")
        keyPassword = env("WHALE_KEY_PASSWORD") ?: storePassword
    }

    buildTypes {
        debug {
            versionNameSuffix = "-debug"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            freeCompilerArgs.addAll("-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    project.providers.environmentVariable("ROBOLECTRIC_DEPENDENCY_DIR").orNull?.let { depsDir ->
        systemProperty("robolectric.dependency.dir", depsDir)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // Outline glyphs shared by every screen (ISC). R8 keeps only the ones WhaleIcons names.
    implementation("com.composables:icons-lucide-android:1.1.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    // Keep Biometric on the same AppCompat baseline without relying on transitive store SDKs.
    constraints {
        implementation("androidx.appcompat:appcompat:1.6.1")
        implementation("androidx.fragment:fragment:1.3.6")
    }
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.glance:glance-material3:1.1.1")
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("com.google.zxing:core:3.5.3")
    if (withFcm) {
        implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
        implementation("com.google.firebase:firebase-messaging")
        implementation("com.google.android.gms:play-services-base:18.5.0")
        implementation("com.google.android.gms:play-services-tasks:18.2.0")
    }
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Direct media-free ICE/DTLS/SCTP path. WebRTC is only a W1 alternate carrier, never the pairing trust root.
    implementation("io.github.webrtc-sdk:android:137.7151.05")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
