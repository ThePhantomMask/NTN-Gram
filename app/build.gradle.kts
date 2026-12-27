import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// La chiave di firma arriva da variabili d'ambiente (vedi README.md).
val keystorePath: String? = System.getenv("NTNGRAM_KEYSTORE")

// I dati di Firebase per i push: la compilazione su GitHub scrive google-services.json dai segreti.
// Senza il file i campi restano vuoti e l'app parte senza push (vedi Push.kt).
val firebase = HashMap<String, String>()
file("google-services.json").takeIf { it.exists() }?.let { file ->
    @Suppress("UNCHECKED_CAST")
    val root = JsonSlurper().parse(file) as Map<String, Any>
    val info = root["project_info"] as Map<String, Any>
    @Suppress("UNCHECKED_CAST")
    val clients = root["client"] as List<Map<String, Any>>
    val client = clients.first { (it["client_info"] as Map<*, *>).let { c -> (c["android_client_info"] as Map<*, *>)["package_name"] == "it.ntngram.app" } }
    @Suppress("UNCHECKED_CAST")
    val keys = client["api_key"] as List<Map<String, Any>>
    firebase["APP_ID"] = (client["client_info"] as Map<*, *>)["mobilesdk_app_id"] as String
    firebase["API_KEY"] = keys.first()["current_key"] as String
    firebase["PROJECT_ID"] = info["project_id"] as String
    firebase["SENDER_ID"] = info["project_number"] as String
}

android {
    namespace = "it.ntngram.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "it.ntngram.app"
        minSdk = 33
        targetSdk = 37
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 1
        versionName = "1.0"

        // TDLib e la trascrizione ci sono solo per arm64: altrove l'APK non deve installarsi.
        ndk {
            abiFilters += "arm64-v8a"
        }

        // Codice API di Telegram, dai segreti di GitHub.
        buildConfigField("int", "TELEGRAM_API_ID", System.getenv("TELEGRAM_API_ID") ?: "0")
        buildConfigField("String", "TELEGRAM_API_HASH", "\"${System.getenv("TELEGRAM_API_HASH") ?: ""}\"")

        // Firebase per i push.
        buildConfigField("String", "FIREBASE_APP_ID", "\"${firebase["APP_ID"] ?: ""}\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"${firebase["API_KEY"] ?: ""}\"")
        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${firebase["PROJECT_ID"] ?: ""}\"")
        buildConfigField("String", "FIREBASE_SENDER_ID", "\"${firebase["SENDER_ID"] ?: ""}\"")
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storeType = "pkcs12"
                storePassword = System.getenv("NTNGRAM_KEYSTORE_PASSWORD")
                keyAlias = "ntngram"
                keyPassword = System.getenv("NTNGRAM_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Senza il codice e le risorse che non servono: le eccezioni sono in proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    androidResources {
        // Solo le lingue dell'app: con quelle delle librerie Android sceglierebbe una lingua senza i nostri testi.
        localeFilters += listOf("en", "it", "fr", "es", "de", "hi")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":designsystem"))
    implementation(project(":tdlib"))
    implementation(project(":cohere"))
    implementation("androidx.activity:activity-compose:1.13.0")
    // Gli sticker animati a disegni (TGS) sono animazioni Lottie.
    implementation("com.airbnb.android:lottie-compose:6.7.1")
    // Notifiche push di Telegram tramite Firebase Cloud Messaging.
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")
    // Kit Glyph Matrix di Nothing: la licenza non ne permette la ridistribuzione,
    // quindi non sta nel repository: va scaricato prima di compilare (vedi README.md).
    implementation(files("libs/glyph-matrix-sdk-2.0.aar"))
    testImplementation("junit:junit:4.13.2")
}
