plugins {
    id("com.android.library")
}

// Cohere Transcribe 2.0 Nano (con llama.cpp) per trascrivere i vocali sul telefono. Il sorgente di
// llama.cpp non sta nel repository: la build dell'APK lo scarica in vendor/ alla versione indicata nel README.md.
android {
    namespace = "it.ntngram.app.cohere"
    compileSdk = 37

    defaultConfig {
        minSdk = 33
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments(
                    "-DLLAMA_DIR=${projectDir}/vendor/llama.cpp",
                    "-DANDROID_STL=c++_static",
                    // Librerie compatibili con le pagine di memoria da 16 KB di Android recente.
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                )
                targets("ntncohere")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}
