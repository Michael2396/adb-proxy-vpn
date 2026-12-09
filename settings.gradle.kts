// Откуда Gradle берёт плагины и библиотеки, и из каких модулей состоит проект.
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
include(":uidtest") // тестовое приложение «чужой uid» (scripts/test-foreign-uid.sh)
