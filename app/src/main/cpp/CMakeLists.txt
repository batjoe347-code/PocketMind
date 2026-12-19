cmake_minimum_required(VERSION 3.22.1)

project("pocketmind" VERSION 0.3.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED true)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED true)

# arm64-v8a only. Follows llama.cpp's examples/llama.android build setup.
if(DEFINED ANDROID_ABI)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_SYSTEM_ARCH "ARM")
    else()
        message(FATAL_ERROR "PocketMind supports arm64-v8a only (got ${ANDROID_ABI})")
    endif()
endif()

# llama.cpp is a git submodule at <repo>/third_party/llama.cpp.
# LLAMA_BUILD_MTMD=ON builds only tools/mtmd (vision) without the rest of tools/.
set(LLAMA_SRC ${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/llama.cpp)
add_subdirectory(${LLAMA_SRC} build-llama)

# ---------------------------------------------------------------------------
# SQLite (public domain) with FTS5 + sqlite-vec (MIT/Apache-2.0), fetched at
# configure time with pinned SHA-256 hashes, compiled statically into the app.
# ---------------------------------------------------------------------------
set(PM_DEPS ${CMAKE_BINARY_DIR}/pm-deps)
set(SQLITE_ZIP ${PM_DEPS}/sqlite-amalgamation-3550000.zip)
set(SQLITE_DIR ${PM_DEPS}/sqlite-amalgamation-3550000)
set(SQLVEC_ZIP ${PM_DEPS}/sqlite-vec-0.1.9-amalgamation.zip)
set(SQLVEC_DIR ${PM_DEPS}/sqlite-vec)
if(NOT EXISTS ${SQLITE_DIR}/sqlite3.c)
    file(DOWNLOAD https://www.sqlite.org/2026/sqlite-amalgamation-3550000.zip ${SQLITE_ZIP}
         EXPECTED_HASH SHA256=c3408626159420e3096ff78825648787eb92e3e1250ecbae1ea096cfeb1fd782 TLS_VERIFY ON)
    file(ARCHIVE_EXTRACT INPUT ${SQLITE_ZIP} DESTINATION ${PM_DEPS})
endif()
if(NOT EXISTS ${SQLVEC_DIR}/sqlite-vec.c)
    file(DOWNLOAD https://github.com/asg017/sqlite-vec/releases/download/v0.1.9/sqlite-vec-0.1.9-amalgamation.zip ${SQLVEC_ZIP}
         EXPECTED_HASH SHA256=b87cdda12112657ba5ab8842f0088a4090982eaf41f22b2bd6d495b81765a8c9 TLS_VERIFY ON)
    file(ARCHIVE_EXTRACT INPUT ${SQLVEC_ZIP} DESTINATION ${SQLVEC_DIR})
endif()

add_library(pm_sqlite STATIC ${SQLITE_DIR}/sqlite3.c ${SQLVEC_DIR}/sqlite-vec.c)
target_include_directories(pm_sqlite PUBLIC ${SQLITE_DIR} ${SQLVEC_DIR})
target_compile_definitions(pm_sqlite PUBLIC
        SQLITE_CORE=1
        SQLITE_VEC_STATIC=1
        SQLITE_ENABLE_FTS5=1
        SQLITE_THREADSAFE=1
        SQLITE_DEFAULT_WAL_SYNCHRONOUS=1
        SQLITE_OMIT_LOAD_EXTENSION=1
        SQLITE_VEC_ENABLE_NEON=1)
target_compile_options(pm_sqlite PRIVATE -O2 -w)
set_target_properties(pm_sqlite PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(${CMAKE_PROJECT_NAME} SHARED pocketmind_jni.cpp pm_db.cpp)

target_include_directories(${CMAKE_PROJECT_NAME} PRIVATE
        ${LLAMA_SRC}
        ${LLAMA_SRC}/common
        ${LLAMA_SRC}/include
        ${LLAMA_SRC}/tools/mtmd
        ${LLAMA_SRC}/ggml/include
        ${LLAMA_SRC}/ggml/src)

target_link_libraries(${CMAKE_PROJECT_NAME}
        llama
        llama-common
        mtmd
        pm_sqlite
        android
        log)
