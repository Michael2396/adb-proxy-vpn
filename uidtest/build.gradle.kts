// Test app "foreign uid" (stage 6, item 2). Not installed on the farm.
// Checks that the control provider content://io.github.michael2396.adbproxyvpn.ctl refuses any app
// except adb shell and root. Run: scripts/test-foreign-uid.sh <SERIAL>.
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
