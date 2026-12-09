// Тестовое приложение «чужой uid» (этап 6, пункт 2). В ферму не ставится.
// Проверяет, что пульт content://io.github.michael2396.adbproxyvpn.ctl отказывает любому приложению,
// кроме adb shell и root. Запуск: scripts/test-foreign-uid.sh <SERIAL>.
plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.michael2396.adbproxyvpn.uidtest"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.michael2396.adbproxyvpn.uidtest"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
