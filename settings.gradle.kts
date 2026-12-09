// Where Gradle gets plugins and libraries, and which modules the project has.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "adb-proxy-vpn"
include(":app")
include(":uidtest") // test app "foreign uid" (scripts/test-foreign-uid.sh)
