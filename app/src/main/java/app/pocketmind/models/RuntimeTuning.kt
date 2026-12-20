package app.pocketmind.models

import app.pocketmind.device.DeviceProfile
import app.pocketmind.device.DeviceState
import kotlin.math.max
import kotlin.math.min

/** How the built-in brain runs on this phone (set at load time). */
data class Tuning(
    val threads: Int,
    val nCtx: Int,
    val nBatch: Int,
    val tier: String,
    val reason: String,
    /** n-gram speculative draft length (0 = off). */
    val draftMax: Int = 0,
    val thinkBudget: Int = 512,
    val maxFrames: Int = 16,
)

/** Per-turn adjustments from battery and heat (CORE §17). */
data class TurnPolicy(
    val threads: Int,
    val thinkingAllowed: Boolean,
    val thinkBudget: Int,
    val maxFrames: Int,
    val verify: Boolean,
    val note: String?,
)

/**
 * Device detection tunes the built-in Qwen3.5-2B brain. Phones report a little less than their
 * marketed RAM, so thresholds sit slightly low. Qwen3.5 is a hybrid model (Gated DeltaNet +
 * gated attention): only its attention layers keep a KV cache, and with a q8_0 cache that is
 * small, so mid and high phones can afford 16k-32k of context. The model + vision projector
 * take ~1.7 GB of RAM when mapped.
 */
object RuntimeTuning {
    const val MIN_CTX = 8192

    fun forDevice(p: DeviceProfile, brainBytesNeeded: Long = 0L): Tuning {
        val gb = p.totalRamGb
        data class T(val tier: String, val ctx: Int, val batch: Int, val draft: Int, val think: Int, val frames: Int)
        val t = when {
            gb >= 11.0 -> T("strong", 32768, 1024, 4, 1536, 32)  // 12 GB+ phones
            gb >= 5.5 -> T("standard", 16384, 1024, 4, 768, 16)  // 6-8 GB phones
            else -> T("light", MIN_CTX, 256, 0, 256, 4)            // 4 GB phones: no speculation, small batch
        }
        // Use the performance cores; leave headroom for the UI. 2..6 threads.
        // Performance cores only: efficiency cores slow every step down to their pace. When the kernel
        // hides frequencies (all cores look alike), use half the cores.
        val perf = if (p.bigCores in 2 until p.cpuCores) p.bigCores else p.cpuCores / 2
        val threads = max(2, min(6, perf))
        val reason = buildString {
            append("%.1f GB RAM -> %s tier. ".format(gb, t.tier))
            append("$threads threads on ${p.bigCores} performance cores, ${t.ctx / 1024}k context (q8_0 KV cache, flash attention), batch ${t.batch}, ")
            append(if (t.draft > 0) "n-gram speculative decoding (${t.draft} draft tokens), " else "speculative decoding off, ")
            append("thinking budget ${t.think} tokens, up to ${t.frames} video frames.")
            if (brainBytesNeeded > 0 && p.freeStorageBytes < brainBytesNeeded)
                append(" Warning: first-launch setup needs %.1f GB free storage.".format(brainBytesNeeded / 1e9))
            if (!p.isArm64) append(" Warning: this build supports arm64-v8a phones only.")
        }
        return Tuning(threads, t.ctx, t.batch, t.tier, reason, t.draft, t.think, t.frames)
    }

    /** Battery under 20% (not charging) or a hot phone: fewer threads, no thinking unless asked, fewer frames, no extra checks. */
    fun forTurn(base: Tuning?, threads: Int, s: DeviceState): TurnPolicy {
        val think = base?.thinkBudget ?: 512
        val frames = base?.maxFrames ?: 16
        val light = base?.tier == "light"
        return when {
            s.thermal >= 4 -> TurnPolicy(max(1, threads / 2), false, 0, max(2, frames / 4), false,
                "Phone is very hot (${s.thermalName}): shortest useful answers, thinking off.")
            s.hot || s.lowBattery -> TurnPolicy(max(2, threads - 2), false, think / 2, max(2, frames / 2), false,
                if (s.hot) "Phone is hot (${s.thermalName}): lighter mode." else "Battery ${s.batteryPct}%: lighter mode.")
            else -> TurnPolicy(threads, true, think, frames, !light, null)
        }
    }
}
