package app.pocketmind.models

import app.pocketmind.device.DeviceProfile
import kotlin.math.max
import kotlin.math.min

/** How the built-in brain runs on this phone. */
data class Tuning(
    val threads: Int,
    val nCtx: Int,
    val nBatch: Int,
    val tier: String,
    val reason: String,
)

/**
 * Device detection tunes the one built-in model; it no longer picks between models.
 * Phones report a little less than their marketed RAM, so thresholds sit slightly low.
 *
 * The system prompt (CORE + SOUL + MEMORY + Runtime Card + tool instructions) is ~6k tokens,
 * so 8k is the smallest window that leaves room to talk. The 1.5B model's KV cache is small
 * (~28 KB per token in f16), so 8k costs ~230 MB and 16k ~460 MB.
 */
object RuntimeTuning {
    const val MIN_CTX = 8192

    fun forDevice(p: DeviceProfile, brainBytesNeeded: Long = 0L): Tuning {
        val gb = p.totalRamGb
        val (tier, nCtx, nBatch) = when {
            gb >= 9.3 -> Triple("high", 16384, 512)   // 10 GB+ phones
            gb >= 5.5 -> Triple("mid", 12288, 512)    // 6-8 GB phones
            else -> Triple("low", MIN_CTX, 256)       // 4 GB phones: smaller batch = smaller compute buffer
        }
        // Use the performance cores; leave headroom for the UI. 2..6 threads.
        val threads = max(2, min(6, if (p.bigCores in 2..p.cpuCores) p.bigCores else p.cpuCores - 2))
        val reason = buildString {
            append("%.1f GB RAM -> %s profile. ".format(gb, tier))
            append("$threads threads on ${p.bigCores} performance cores, ${nCtx / 1024}k context, batch $nBatch.")
            if (brainBytesNeeded > 0 && p.freeStorageBytes < brainBytesNeeded)
                append(" Warning: first-launch setup needs %.1f GB free storage.".format(brainBytesNeeded / 1e9))
            if (!p.isArm64) append(" Warning: this build supports arm64-v8a phones only.")
        }
        return Tuning(threads, nCtx, nBatch, tier, reason)
    }
}
