pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "q07battery"
include(":core", ":app", ":plugin", ":carapp", ":sysprobe", ":shell", ":installer")
