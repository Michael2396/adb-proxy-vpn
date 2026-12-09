// App module: how to build the APK.
plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.michael2396.adbproxyvpn"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.michael2396.adbproxyvpn"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        // Build for arm64-v8a only: we have no other .so files.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // libtun2proxy.so is in src/main/jniLibs/arm64-v8a/ -
    // this is the default folder, AGP packs it into the APK with no extra setup.
}

// Without libtun2proxy.so the APK builds, but crashes on the phone when the VPN starts
// (UnsatisfiedLinkError). We catch this at build time, with a hint.
tasks.named("preBuild") {
    doFirst {
        val so = file("src/main/jniLibs/arm64-v8a/libtun2proxy.so")
        if (!so.exists()) {
            throw GradleException("Missing ${so.relativeTo(rootDir)}: run scripts/build-tun2proxy.sh first")
        }
    }
}

dependencies {
    // Unit tests on the JVM, without a phone: ./gradlew :app:testDebugUnitTest
    testImplementation("junit:junit:4.13.2")
}
