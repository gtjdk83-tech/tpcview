plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

android {
    namespace = "kr.classmonitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "kr.classmonitor.student"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }

    // 항상 같은 열쇠로 서명 → 다음부터는 삭제 없이 덮어 설치 가능
    signingConfigs {
        getByName("debug") {
            storeFile = file("tpc.keystore")
            storePassword = "tpcview123"
            keyAlias = "tpc"
            keyPassword = "tpcview123"
        }
    }

    // 파일을 한 폴더에 평평하게 두기 위한 설정
    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.srcDirs("src")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
