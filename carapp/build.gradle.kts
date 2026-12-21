import java.util.Properties

plugins {
    id("com.android.application")
}

// 澶嶇敤浠撳簱鏍圭殑绛惧悕閰嶇疆
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseKey = keystorePropsFile.exists() && !keystoreProps.getProperty("storeFile").isNullOrBlank()

/**
 * Q07 杞︽満姝ｅ紡 App锛堝畨瑁呯増锛夈€?
 *
 * applicationId 浣跨敤 CAKJ 瀹夎鏍￠獙鐧藉悕鍗曢噷鐨勭┖浣嶅悕锛?
 * 杩欐牱 adb install 鑳芥斁琛岋紙瑙?recon/install-bypass.md锛夈€?
 *
 * 2026-10-17锛氫粠 `de.dsa.ford.otaflash` 鎹㈡垚 `com.changan.acscenter` 鈥斺€?
 * 瀹炴祴闂攣鏃惰溅鏈轰細鍋滄帀闈炵郴缁熷簲鐢紙recon/lock-kill-mechanism.md锛夛紝
 * 鑰?`com.changan.acscenter` 鍚屼负 CAKJ 鐧藉悕鍗曠┖浣嶏紝涓旇鍚嶅瓧鍑虹幇鍦?
 * scenepower 鐨勮眮鍏嶅悕鍗曞瓧绗︿覆閲岋紝鏈熸湜鑳借翰杩囬棴閿佹竻鐞嗐€傚彲閫嗭細鏀瑰洖鍗虫仮澶嶃€?
 *
 * 杩愯鏈熻兘鍔涳紙鍧囧凡鍦ㄨ溅涓婂疄娴嬶級锛?
 *  - SOA 鍘傚晢 HIDL锛氭櫘閫?App 灏辫兘鎷垮埌锛坰oatest 宸查獙璇侊級
 *  - 渚ф憚鍍忓ご H.265 RTSP锛氱敤鍘傚晢 libffmpeg.so
 *  - 鎮诞绐楋細TYPE_APPLICATION_OVERLAY + SYSTEM_ALERT_WINDOW appop
 */
android {
    namespace = "com.lushu.q07car"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.changan.acscenter"
        minSdk = 30
        targetSdk = 30
        versionCode = 42
        versionName = "3.13"

        ndk {
            abiFilters += "arm64-v8a"
        }

        // 闀垮畨寮€鍙戣€呭钩鍙扮殑鍑嵁浠?keystore.properties 娉ㄥ叆锛堣鏂囦欢宸插湪 .gitignore 閲岋級锛?
        // 閬垮厤鎶?client secret 鎻愪氦鍒板叕寮€浠撳簱銆?
        // 娉ㄦ剰瀹樻柟鏂囨。锛歝a_dev_client_id 鏄函鏁板瓧锛?*蹇呴』鍦ㄥ墠闈㈠姞 \ 寮哄埗鎸夊瓧绗︿覆澶勭悊**锛?
        // 鍚﹀垯浼氳瑙ｆ瀽鎴愭暟瀛椼€丼DK 鐨?getString 璇讳笉鍒般€傝繖閲岀粺涓€鎷间竴涓弽鏂滄潬銆?
        // 姝ｅ紡/pre 涓ゅ鐢?SDK 渚濇嵁 Settings.Global 鐨?ENVI_NET 閫夋嫨
        // 锛?=1 璧版寮?https://huappDomain锛涒墵1 璧伴鍙?http://pre-huapp.sda.changan.com.cn锛夈€?
        manifestPlaceholders["caClientId"] =
            "\\" + (keystoreProps.getProperty("caClientId") ?: "guest")
        manifestPlaceholders["caClientSecret"] = keystoreProps.getProperty("caClientSecret") ?: "guest"
        manifestPlaceholders["preCaClientId"] =
            "\\" + (keystoreProps.getProperty("preCaClientId")
                    ?: keystoreProps.getProperty("caClientId") ?: "guest")
        manifestPlaceholders["preCaClientSecret"] =
            keystoreProps.getProperty("preCaClientSecret")
                    ?: keystoreProps.getProperty("caClientSecret") ?: "guest"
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

    sourceSets {
        getByName("main") {
            // 插件源码直接静态编译进 carapp（不再用 DexClassLoader 动态加载 plugin.dex）
            java.srcDirs("src/main/java", "../shellplugin/src")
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

// ---------------------------------------------------------------- 鍘傚晢鏂囦欢
// 鍘傚晢 HIDL Java 绫伙紙recon/libs/soabridge/*.dex锛夛紝鏋勫缓鏃朵粠 recon 鎷疯礉
val copyVendorDex = tasks.register<Copy>("copyVendorDex") {
    from(rootProject.file("recon/libs/soabridge")) { include("*.dex") }
    into(layout.projectDirectory.dir("src/main/assets"))
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(copyVendorDex)
}

// ---------------------------------------------------------------- 闀垮畨瀹樻柟 SDK
/**
 * 銆岄暱瀹夊紑鍙戣€呭钩鍙般€嶄笅鍙戠殑 CaSdkManager锛堝鎴风锛夛細
 * 閫氳繃 AIDL 缁戝畾杞︽満涓婄殑 com.incall.apps.sdkservice锛堢郴缁熸湇鍔★級銆?
 *
 * 娉ㄦ剰锛歩nit() 瑕佹眰 AndroidManifest 閲岄厤缃?ca_dev_client_id / ca_dev_client_secret
 * 锛堝钩鍙?鈫?寮€鍙戞枃妗?鈫?鎺ュ叆鎸囧崡 鈫?SDK鏈嶅姟闆嗘垚锛夛紝鍚﹀垯鐩存帴澶辫触銆?
 * 鐜板湪濉殑鏄崰浣嶅€硷紝鍙敤鏉ラ獙璇?閾捐矾鑳戒笉鑳界粦涓?銆?
 */
dependencies {
    // SDK 直连 sdkservice（raw binder），不依赖 CaSdkManager AAR
}




