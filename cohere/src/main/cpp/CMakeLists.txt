cmake_minimum_required(VERSION 3.14)

project(ntncohere C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# La cartella di llama.cpp arriva da Gradle (cohere/build.gradle.kts).
if (NOT LLAMA_DIR)
    message(FATAL_ERROR "Manca LLAMA_DIR: la cartella di llama.cpp")
endif ()

# I telefoni Nothing con la Glyph Matrix hanno tutti un processore ARMv9: il prodotto scalare
# e la moltiplicazione di matrici a interi rendono i modelli quantizzati molto più veloci.
# Sugli altri telefoni Transcriber.kt controlla che il processore le abbia, prima di caricare la libreria.
set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod+i8mm" CACHE STRING "")
set(GGML_NATIVE OFF CACHE BOOL "")
set(GGML_OPENMP OFF CACHE BOOL "")

# Di llama.cpp servono solo il motore e la parte audio: niente programmi, server o rete.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "")
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "")
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "")
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "")
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "")
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "")
set(LLAMA_BUILD_APP OFF CACHE BOOL "")
set(LLAMA_OPENSSL OFF CACHE BOOL "")
set(LLAMA_SUBPROCESS OFF CACHE BOOL "")
set(MTMD_VIDEO OFF CACHE BOOL "")
set(LLAMA_BUILD_MTMD ON CACHE BOOL "")

# Veloce anche nella versione di prova, e senza il codice che non si usa.
add_compile_options(-O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
add_compile_options($<$<COMPILE_LANGUAGE:CXX>:-fvisibility-inlines-hidden>)

add_subdirectory(${LLAMA_DIR} llama EXCLUDE_FROM_ALL)

add_library(ntncohere SHARED cohere.cpp jni.cpp)
target_link_options(ntncohere PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
find_library(LOG_LIB log)
target_link_libraries(ntncohere PRIVATE mtmd llama ggml ${LOG_LIB})
