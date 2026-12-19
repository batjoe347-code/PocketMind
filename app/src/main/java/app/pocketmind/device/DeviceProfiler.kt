package app.pocketmind.device

import android.app.ActivityManager
import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.StatFs
import java.io.File

data class DeviceProfile(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val abis: List<String>,
    val totalRamBytes: Long,
    val availRamBytes: Long,
    val cpuCores: Int,
    val bigCores: Int,
    val maxFreqsKHz: List<Long>,
    val gpuRenderer: String,
    val gpuVendor: String,
    val freeStorageBytes: Long,
    val totalStorageBytes: Long,
) {
    val totalRamGb: Double get() = totalRamBytes / 1_073_741_824.0
    val isArm64: Boolean get() = abis.contains("arm64-v8a")
}

object DeviceProfiler {

    fun profile(context: Context): DeviceProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val freqs = cpuMaxFreqs()
        val (renderer, vendor) = gpuStrings()
        val stat = StatFs(context.filesDir.absolutePath)
        return DeviceProfile(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidVersion = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            totalRamBytes = mi.totalMem,
            availRamBytes = mi.availMem,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            bigCores = countBigCores(freqs),
            maxFreqsKHz = freqs,
            gpuRenderer = renderer,
            gpuVendor = vendor,
            freeStorageBytes = stat.availableBytes,
            totalStorageBytes = stat.totalBytes,
        )
    }

    /** Per-core max frequency from sysfs; empty when the kernel hides it. */
    private fun cpuMaxFreqs(): List<Long> {
        val n = Runtime.getRuntime().availableProcessors()
        return (0 until n).mapNotNull { i ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrNull()
        }
    }

    /** "Big" = performance cores: those clocked above the slowest cluster. */
    private fun countBigCores(freqs: List<Long>): Int {
        if (freqs.isEmpty()) return Runtime.getRuntime().availableProcessors() / 2
        val min = freqs.min()
        val big = freqs.count { it > min }
        return if (big == 0) freqs.size else big
    }

    /** Reads GL_RENDERER / GL_VENDOR from an offscreen EGL pbuffer context. */
    private fun gpuStrings(): Pair<String, String> = runCatching {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(display, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        val ctx = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surf = EGL14.eglCreatePbufferSurface(display, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, surf, surf, ctx)
        val r = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
        val v = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown"
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surf)
        EGL14.eglDestroyContext(display, ctx)
        EGL14.eglTerminate(display)
        r to v
    }.getOrDefault("unknown" to "unknown")

    @Suppress("unused")
    fun externalFree(): Long = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(0L)
}
