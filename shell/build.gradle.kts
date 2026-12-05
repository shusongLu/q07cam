plugins {
    id("com.android.application")
}

import java.util.Properties

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseKey = keystorePropsFile.exists() && !keystoreProps.getProperty("storeFile").isNullOrBlank()

android {
    namespace = "com.lushu.q07shell"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.lushu.q07shell"
        minSdk = 30
        targetSdk = 30
        versionCode = 2
        versionName = "1.1"
    }

    sourceSets {
        getByName("main") {
            // 壳要自带插件和 SOA dex，车友装完市场版就能直接用，不需要 adb push
            assets.srcDirs("src/main/assets", "../carapp/src/main/assets")
        }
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
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
