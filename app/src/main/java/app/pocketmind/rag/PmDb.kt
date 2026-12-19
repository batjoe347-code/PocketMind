package app.pocketmind.rag

/** JNI bridge to the bundled SQLite (FTS5) + sqlite-vec (app/src/main/cpp/pm_db.cpp). */
internal object PmDb {
    init {
        System.loadLibrary("pocketmind")
    }

    external fun open(path: String): Long
    external fun close(handle: Long)
    external fun lastError(): String
    /** Text args bind to ?1..?n, [vec] (float32 blob) to ?n+1. Rows come back with columns joined by U+001F. */
    external fun query(handle: Long, sql: String, args: Array<String>?, vec: FloatArray?): Array<String>?
    external fun version(): String
}
