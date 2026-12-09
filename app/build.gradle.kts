// Модуль приложения: как собирать APK.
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
        // Собираем только под arm64-v8a: других .so у нас нет.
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
    // libtun2proxy.so лежит в src/main/jniLibs/arm64-v8a/ —
    // это папка по умолчанию, AGP упакует её в APK без доп. настроек.
}

// Без libtun2proxy.so APK собирается, но падает на телефоне при запуске VPN
// (UnsatisfiedLinkError). Ловим это на сборке, с подсказкой.
tasks.named("preBuild") {
    doFirst {
        val so = file("src/main/jniLibs/arm64-v8a/libtun2proxy.so")
        if (!so.exists()) {
            throw GradleException("Нет ${so.relativeTo(rootDir)}: сначала запустите scripts/build-tun2proxy.sh")
        }
    }
}
