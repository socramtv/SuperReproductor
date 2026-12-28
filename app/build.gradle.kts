plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// TDLib (Telegram con la cuenta del usuario): solo se incluye si el workflow
// "Build TDLib" ya la ha compilado y la compilación la ha restaurado en app/tdlib.
// Sin ella, la app compila igual con una versión "vacía" de esa función.
val tdlibPresent = fileTree("tdlib/java").matching { include("**/TdApi.java") }.files.isNotEmpty()

android {
    namespace = "com.example.superplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.superplayer"
        minSdk = 26
        targetSdk = 36
        // Número de build = número de ejecución del workflow de GitHub (GITHUB_RUN_NUMBER, que GitHub Actions ya define solo); en local, 1.
        val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toIntOrNull() ?: 1
        versionCode = buildNumber
        versionName = buildNumber.toString()

        // Credenciales de Telegram (api_id / api_hash de my.telegram.org) inyectadas al compilar
        // desde los "secrets" de GitHub (TG_API_ID, TG_API_HASH), para no escribirlas en el
        // repositorio ni pedirlas en la app. Si no existen, la app las pide una sola vez.
        val tgApiId = (System.getenv("TG_API_ID") ?: "").trim().toIntOrNull() ?: 0
        val tgApiHash = (System.getenv("TG_API_HASH") ?: "").trim().replace("\"", "")
        buildConfigField("int", "TG_API_ID", tgApiId.toString())
        buildConfigField("String", "TG_API_HASH", "\"" + tgApiHash + "\"")
        // Alternativa cifrada (secreto TG_API_ENC = «socramtv://v1/…» con "api_id:api_hash" cifrado con SOCRAM_KEY): no queda en claro en el APK.
        val tgApiEnc = (System.getenv("TG_API_ENC") ?: "").trim().replace("\"", "")
        buildConfigField("String", "TG_API_ENC", "\"" + tgApiEnc + "\"")

        // Clave de las listas cifradas (socramtv://), desde el secreto SOCRAM_KEY de GitHub.
        val socramKey = (System.getenv("SOCRAM_KEY") ?: "").trim().replace("\"", "")
        buildConfigField("String", "SOCRAM_KEY", "\"" + socramKey + "\"")

    }

    // Firma FIJA para las APK de depuración (ver README, "Actualizar sin
    // desinstalar"): sin esto, cada compilación de GitHub Actions genera una
    // clave de depuración nueva, Android ve "otra app" y obliga a
    // desinstalar la anterior (perdiendo favoritos y ajustes). Con la misma
    // clave en todas las compilaciones, la nueva se instala encima de la
    // vieja. Es una clave de uso personal, sin ningún secreto real: solo
    // sirve para que Android reconozca las actualizaciones como de la misma app.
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
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        // Media3/ExoPlayer marca casi toda su API de bajo nivel (DASH/HLS,
        // DRM, MediaSource.Factory, MediaSession...) como @UnstableApi. Las
        // clases que la usan también llevan @OptIn(UnstableApi::class); esto
        // es solo una red de seguridad adicional a nivel de módulo.
        freeCompilerArgs += listOf("-opt-in=androidx.media3.common.util.UnstableApi")
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    // Más ligera: las librerías nativas (TDLib) van comprimidas dentro de la APK...
    packaging {
        resources {
            excludes += listOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST", "META-INF/*.kotlin_module")
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // ...y se generan APK por arquitectura (la de móvil moderno, arm64-v8a, pesa la mitad que la
    // universal), además de la universal de siempre por si dudas (Fire TV viejo, etc.).
    if (tdlibPresent) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = true
            }
        }
    }

    sourceSets {
        getByName("main") {
            if (tdlibPresent) {
                java.srcDir("src/withTdlib/java")
                java.srcDir("tdlib/java")
                jniLibs.srcDir("tdlib/libs")
            } else {
                java.srcDir("src/noTdlib/java")
            }
        }
    }
}

dependencies {
    implementation("androidx.work:work-runtime-ktx:2.9.1") // comprobar avisos con la app cerrada
    implementation("com.wireguard.android:tunnel:1.0.20230706") // VPN integrada (WireGuard / Cloudflare WARP)
    implementation("com.google.zxing:core:3.5.3") // dibujar el QR de inicio de sesión de Telegram
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    // Motor PDF propio (PDFium) para los dispositivos cuyo visor de PDF del sistema falla (algunas TV)
    implementation("io.legere:pdfiumandroid:1.0.32")
    // Tráiler de YouTube en la ficha (reproductor incrustado con WebView ya resuelto)
    implementation("com.pierfrancescosoffritti.androidyoutubeplayer:core:13.0.0")

    // Media3 / ExoPlayer: soporte DASH + HLS + UI del reproductor + sesión
    // multimedia (reproducción en segundo plano / pantalla de bloqueo)
    val media3Version = "1.10.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-datasource:$media3Version")
    // DNS alternativos (DNS sobre HTTPS) para los streams: ver data/AppDns.kt
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-common:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")

    // Chromecast: "enviar" el canal actual a un Chromecast (o cualquier
    // dispositivo compatible con Google Cast) usando el receptor
    // multimedia genérico de Google, sin receptor propio (ver
    // CastOptionsProviderImpl). media3-cast trae CastPlayer, que envuelve
    // el ExoPlayer de PlaybackService para que la misma MediaSession sirva
    // tanto en local como "enviada" (ver PlaybackService.onCreate).
    implementation("androidx.media3:media3-cast:$media3Version")
    implementation("com.google.android.gms:play-services-cast-framework:22.3.1")
    implementation("androidx.mediarouter:mediarouter:1.2.5")

    // Fila "Continuar viendo" en el inicio de Android TV (Watch Next)
    implementation("androidx.tvprovider:tvprovider:1.0.0")

    // Carga de iconos/miniaturas desde URL
    implementation("io.coil-kt:coil:2.6.0")
    // Prueba: llamadas/directos de Telegram (ntgcalls). Solo se añade la librería, aún no se usa.
    implementation("io.github.pytgcalls:ntgcalls:3.0.2")
}
