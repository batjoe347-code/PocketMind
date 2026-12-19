// Minimal JNI bridge to a bundled SQLite (with FTS5) + sqlite-vec, for PocketMind's local RAG.
// Android's framework SQLite cannot load extensions and does not guarantee FTS5, so PocketMind
// ships its own copy (see CMakeLists.txt).

#include <jni.h>
#include <string>
#include <vector>
#include "sqlite3.h"
#include "sqlite-vec.h"
#include "utf8.h"

#define DB_FN(name) Java_app_pocketmind_rag_PmDb_##name

static thread_local std::string g_last_error;

static std::string jstr(JNIEnv *env, jstring s) { return pm_jstr(env, s); }

extern "C" JNIEXPORT jlong JNICALL
DB_FN(open)(JNIEnv *env, jobject, jstring jpath) {
    sqlite3 *db = nullptr;
    const std::string path = jstr(env, jpath);
    if (sqlite3_open_v2(path.c_str(), &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nullptr) != SQLITE_OK) {
        g_last_error = db ? sqlite3_errmsg(db) : "open failed";
        if (db) sqlite3_close(db);
        return 0;
    }
    char *err = nullptr;
    if (sqlite3_vec_init(db, &err, nullptr) != SQLITE_OK) {
        g_last_error = err ? err : "sqlite-vec init failed";
        sqlite3_free(err);
        sqlite3_close(db);
        return 0;
    }
    sqlite3_exec(db, "PRAGMA journal_mode=WAL;", nullptr, nullptr, nullptr);
    return reinterpret_cast<jlong>(db);
}

extern "C" JNIEXPORT void JNICALL
DB_FN(close)(JNIEnv *, jobject, jlong h) {
    if (h) sqlite3_close(reinterpret_cast<sqlite3 *>(h));
}

extern "C" JNIEXPORT jstring JNICALL
DB_FN(lastError)(JNIEnv *env, jobject) { return pm_utf8(env, g_last_error); }

// Runs one statement. Text args bind to ?1..?n, then the float vector (if any) binds to ?n+1 as a
// float32 blob (sqlite-vec's format). Returns rows, each row's columns joined with U+001F, or null
// on error (see lastError).
extern "C" JNIEXPORT jobjectArray JNICALL
DB_FN(query)(JNIEnv *env, jobject, jlong h, jstring jsql, jobjectArray args, jfloatArray vec) {
    auto *db = reinterpret_cast<sqlite3 *>(h);
    if (!db) { g_last_error = "db closed"; return nullptr; }
    const std::string sql = jstr(env, jsql);
    sqlite3_stmt *st = nullptr;
    if (sqlite3_prepare_v2(db, sql.c_str(), -1, &st, nullptr) != SQLITE_OK) {
        g_last_error = sqlite3_errmsg(db);
        return nullptr;
    }
    int idx = 1;
    if (args) {
        const int n = env->GetArrayLength(args);
        for (int i = 0; i < n; i++, idx++) {
            auto s = (jstring) env->GetObjectArrayElement(args, i);
            const std::string v = jstr(env, s);
            sqlite3_bind_text(st, idx, v.c_str(), (int) v.size(), SQLITE_TRANSIENT);
            env->DeleteLocalRef(s);
        }
    }
    if (vec) {
        const int n = env->GetArrayLength(vec);
        std::vector<float> v(n);
        env->GetFloatArrayRegion(vec, 0, n, v.data());
        sqlite3_bind_blob(st, idx, v.data(), n * (int) sizeof(float), SQLITE_TRANSIENT);
    }
    std::vector<std::string> rows;
    int rc;
    while ((rc = sqlite3_step(st)) == SQLITE_ROW) {
        std::string row;
        const int cols = sqlite3_column_count(st);
        for (int c = 0; c < cols; c++) {
            if (c) row += '\x1f';
            const unsigned char *t = sqlite3_column_text(st, c);
            if (t) row += reinterpret_cast<const char *>(t);
        }
        rows.push_back(std::move(row));
    }
    if (rc != SQLITE_DONE) {
        g_last_error = sqlite3_errmsg(db);
        sqlite3_finalize(st);
        return nullptr;
    }
    sqlite3_finalize(st);
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray out = env->NewObjectArray((jsize) rows.size(), strCls, nullptr);
    for (size_t i = 0; i < rows.size(); i++) {
        jstring s = pm_utf8(env, rows[i]);
        env->SetObjectArrayElement(out, (jsize) i, s);
        env->DeleteLocalRef(s);
    }
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
DB_FN(version)(JNIEnv *env, jobject) {
    std::string v = std::string("SQLite ") + sqlite3_libversion() + ", sqlite-vec " + SQLITE_VEC_VERSION;
    return env->NewStringUTF(v.c_str());
}
