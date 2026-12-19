package app.pocketmind.knowledge

import android.content.Context
import app.pocketmind.knowledge.sources.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * All knowledge sources, with per-source on/off switches stored in SharedPreferences.
 * Skipped on purpose: OpenCVE (its API requires an account), and offensive-security training
 * corpora (fine-tuning datasets, not runtime sources).
 */
class KnowledgeRegistry(context: Context) {
    val http = Http(context)
    private val prefs = context.getSharedPreferences("sources", Context.MODE_PRIVATE)

    val all: List<KnowledgeSource> = listOf(
        WikipediaSource(http),
        WikidataSource(http),
        WiktionarySource(http),
        OpenAlexSource(http),
        ArxivSource(http),
        CrossrefSource(http),
        OpenLibrarySource(http),
        NominatimSource(http),
        NvdSource(http),
        CisaKevSource(http),
        OsvSource(http),
        MitreAttackSource(http),
        MitreAtlasSource(http),
    )

    private val _enabled = MutableStateFlow(all.filter { isEnabled(it) }.map { it.id }.toSet())
    val enabled: StateFlow<Set<String>> = _enabled

    fun isEnabled(s: KnowledgeSource) = prefs.getBoolean(s.id, s.enabledByDefault)

    fun setEnabled(id: String, on: Boolean) {
        prefs.edit().putBoolean(id, on).apply()
        _enabled.value = all.filter { isEnabled(it) }.map { it.id }.toSet()
    }

    fun enabledSources() = all.filter { it.id in _enabled.value }
    fun byId(id: String) = all.firstOrNull { it.id == id }
}
