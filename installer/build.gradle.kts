import java.util.Properties

plugins {
    id("com.android.application")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseKey = keystorePropsFile.exists() && !keystoreProps.getProperty("storeFile").isNullOrBlank()

android {
    namespace = "com.lushu.q07installer"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.lushu.q07installer"
        minSdk = 24
        targetSdk = 30
        versionCode = 2
        versionName = "1.1"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            if (hasReleaseKey) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    androidResources {
        noCompress += "apk"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
}

// 构建 installer 前先确保 carapp APK 已生成，并打进 assets 里
val copyCarAppApk = tasks.register<Copy>("copyCarAppApk") {
    dependsOn(":carapp:assembleRelease")
    from(rootProject.file("carapp/build/outputs/apk/release/carapp-release.apk"))
    into(layout.projectDirectory.dir("src/main/assets"))
    rename { "carapp.apk" }
}

val copyNetHelperApk = tasks.register<Copy>("copyNetHelperApk") {
    from(rootProject.file("tools/nethelper/nethelper.apk"))
    into(layout.projectDirectory.dir("src/main/assets"))
    rename { "nethelper.apk" }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(copyCarAppApk)
    dependsOn(copyNetHelperApk)
}
