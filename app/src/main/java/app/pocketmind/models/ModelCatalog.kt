package app.pocketmind.models

import app.pocketmind.device.DeviceProfile
import kotlin.math.max
import kotlin.math.min

enum class Tier { SMALL, MEDIUM, LARGE }

data class ModelSpec(
    val id: String,
    val displayName: String,
    val tier: Tier,
    val fileName: String,
    val url: String,
    val approxBytes: Long,
    val license: String,
)

data class Recommendation(
    val model: ModelSpec,
    val threads: Int,
    val nCtx: Int,
    val reason: String,
)

/** Public Hugging Face GGUF files. URLs verified with an HTTP HEAD on 2026-12-19. */
object ModelCatalog {
    val QWEN_1_5B = ModelSpec(
        "qwen2.5-1.5b-q4km", "Qwen2.5 1.5B Instruct (Q4_K_M)", Tier.SMALL,
        "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
        1_117_320_736L, "Apache-2.0"
    )
    val QWEN_3B = ModelSpec(
        "qwen2.5-3b-q4km", "Qwen2.5 3B Instruct (Q4_K_M)", Tier.MEDIUM,
        "qwen2.5-3b-instruct-q4_k_m.gguf",
        "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
        2_104_932_768L, "Qwen Research License"
    )
    val QWEN_7B = ModelSpec(
        "qwen2.5-7b-q4km", "Qwen2.5 7B Instruct (Q4_K_M)", Tier.LARGE,
        "Qwen2.5-7B-Instruct-Q4_K_M.gguf",
        "https://huggingface.co/bartowski/Qwen2.5-7B-Instruct-GGUF/resolve/main/Qwen2.5-7B-Instruct-Q4_K_M.gguf",
        4_683_074_240L, "Apache-2.0"
    )
    val LLAMA_8B = ModelSpec(
        "llama3.1-8b-q4km", "Llama 3.1 8B Instruct (Q4_K_M)", Tier.LARGE,
        "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf",
        "https://huggingface.co/bartowski/Meta-Llama-3.1-8B-Instruct-GGUF/resolve/main/Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf",
        4_920_739_232L, "Llama 3.1 Community License"
    )

    val all = listOf(QWEN_1_5B, QWEN_3B, QWEN_7B, LLAMA_8B)

    fun byId(id: String?) = all.firstOrNull { it.id == id }

    /**
     * <=4 GB RAM (and anything under ~5.5 GB) -> 1.5B; 6-8 GB -> 3B; >=10 GB -> 7B.
     * Phones report a little less than their marketed RAM, so thresholds sit slightly low.
     */
    fun recommend(p: DeviceProfile): Recommendation {
        val gb = p.totalRamGb
        val model = when {
            gb >= 9.3 -> QWEN_7B
            gb >= 5.5 -> QWEN_3B
            else -> QWEN_1_5B
        }
        val nCtx = when (model.tier) {
            Tier.SMALL -> 10240
            Tier.MEDIUM -> 12288
            Tier.LARGE -> 16384
        }
        // Use the performance cores; leave headroom for the UI. 2..6 threads.
        val threads = max(2, min(6, if (p.bigCores in 2..p.cpuCores) p.bigCores else p.cpuCores - 2))
        val fits = p.freeStorageBytes > model.approxBytes + 600_000_000L
        val reason = buildString {
            append("%.1f GB RAM -> %s tier. ".format(gb, model.tier.name.lowercase()))
            append("$threads threads on ${p.bigCores} performance cores.")
            if (!fits) append(" Warning: not enough free storage for this model.")
            if (!p.isArm64) append(" Warning: this build supports arm64-v8a phones only.")
        }
        return Recommendation(model, threads, nCtx, reason)
    }
}
