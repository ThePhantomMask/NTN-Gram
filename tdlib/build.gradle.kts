plugins {
    id("com.android.library")
}

// TDLib non sta nel repository: la build dell'APK scarica tdlib.zip dalla release
// tdlib-<commit> (vedi tdlib.version e .github/workflows/tdlib.yml) e lo apre in vendor/.
android {
    namespace = "it.ntngram.app.tdlib"
    compileSdk = 37

    defaultConfig {
        minSdk = 33
    }

    sourceSets {
        getByName("main") {
            java.srcDir("vendor/tdlib/java")
            jniLibs.srcDir("vendor/tdlib/libs")
        }
    }
}

dependencies {
    // TdApi.java usa le annotazioni @IntDef.
    implementation("androidx.annotation:annotation:1.11.0")
    testImplementation("junit:junit:4.13.2")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
