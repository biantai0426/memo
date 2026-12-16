plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.stealth.evidence"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.stealth.evidence"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // 固定のデバッグ署名鍵を使う。
    // これでCIのビルドごとに署名が変わらなくなり、APKを「上書き更新」でインストールできる
    // (= 以後はアンインストール不要、Vaultのデータも保持される)。
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        viewBinding = true
    }
    
    // 重複するMETA-INFファイルを除外してエラーを回避
    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/NOTICE"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Ktor (Embedded HTTP Server)
    val ktorVersion = "2.3.7"
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // OkHttp (HTTPクライアント通信用)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Media3 ExoPlayer (Vault内の動画再生: シーク/速度変更/コマ送り)
    val media3Version = "1.3.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")

    // RecyclerView (動画一覧の複数選択)
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // DocumentFile (SAFで任意フォルダへ書き出し)
    implementation("androidx.documentfile:documentfile:1.0.1")
}
