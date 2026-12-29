// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class LlmApiProvider(val defaultBaseUrl: String) {
    OPENAI_COMPATIBLE("https://api.openai.com/v1"),
    ANTHROPIC_COMPATIBLE("https://api.anthropic.com/v1"),
}

enum class LlmSourceLanguage(val code: String, val promptName: String) {
    AUTO("auto", "Auto-detect"),
    ZH_HANS("zh-Hans", "Simplified Chinese"),
    ZH_HANT("zh-Hant", "Traditional Chinese"),
    EN("en", "English"),
    JA("ja", "Japanese"),
    KO("ko", "Korean"),
    FR("fr", "French"),
    DE("de", "German"),
    ES("es", "Spanish"),
    RU("ru", "Russian"),
}

enum class LlmTargetLanguage(val code: String, val promptName: String) {
    ZH_HANS("zh-Hans", "Simplified Chinese"),
    ZH_HANT("zh-Hant", "Traditional Chinese"),
    EN("en", "English"),
    JA("ja", "Japanese"),
    KO("ko", "Korean"),
    FR("fr", "French"),
    DE("de", "German"),
    ES("es", "Spanish"),
    RU("ru", "Russian"),
}

internal const val LLM_TRANSLATION_CACHE_LIMIT_MIN = 10
internal const val LLM_TRANSLATION_CACHE_LIMIT_MAX = 2000
internal const val DEFAULT_LLM_TRANSLATION_CACHE_LIMIT = 100
internal val LLM_TRANSLATION_CACHE_LIMIT_RANGE =
    LLM_TRANSLATION_CACHE_LIMIT_MIN..LLM_TRANSLATION_CACHE_LIMIT_MAX

enum class LlmTranslationCacheLimitPreset(val count: Int?) {
    COUNT_10(10),
    COUNT_25(25),
    COUNT_50(50),
    COUNT_100(DEFAULT_LLM_TRANSLATION_CACHE_LIMIT),
    COUNT_200(200),
    COUNT_300(300),
    COUNT_500(500),
    CUSTOM(null);

    companion object {
        fun fromPreference(value: String?): LlmTranslationCacheLimitPreset =
            entries.firstOrNull { it.name == value } ?: COUNT_100
    }
}

internal fun sanitizeLlmTranslationCacheLimit(value: Int): Int =
    value.coerceIn(LLM_TRANSLATION_CACHE_LIMIT_RANGE)

internal const val DEFAULT_LLM_THINKING_EFFORT = "medium"
internal val LLM_THINKING_EFFORT_FALLBACK = listOf("low", "medium", "high")
internal val LLM_THINKING_EFFORT_FULL = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
private val LLM_THINKING_EFFORT_RANK = mapOf(
    "none" to 0,
    "minimal" to 1,
    "low" to 2,
    "medium" to 3,
    "high" to 4,
    "xhigh" to 5,
    "max" to 6,
)

internal data class LlmModelCapability(
    val id: String,
    val supportsReasoning: Boolean = false,
    val efforts: List<String> = emptyList(),
    val effortsKnown: Boolean = false,
) {
    fun resolvedEfforts(): List<String> = when {
        efforts.isNotEmpty() -> sortThinkingEfforts(efforts)
        supportsReasoning -> LLM_THINKING_EFFORT_FULL
        else -> emptyList()
    }
}

internal fun normalizeThinkingEffort(value: String?): String =
    value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_LLM_THINKING_EFFORT

internal fun sortThinkingEfforts(efforts: List<String>): List<String> =
    efforts.map(::normalizeThinkingEffort).distinct().sortedWith(
        compareBy<String> { LLM_THINKING_EFFORT_RANK[it] ?: Int.MAX_VALUE }.thenBy { it },
    )

internal fun matchThinkingEffort(desired: String, available: List<String>): String {
    val wanted = normalizeThinkingEffort(desired)
    val options = sortThinkingEfforts(available).ifEmpty { LLM_THINKING_EFFORT_FALLBACK }
    options.firstOrNull { it == wanted }?.let { return it }
    val wantedRank = LLM_THINKING_EFFORT_RANK[wanted] ?: LLM_THINKING_EFFORT_RANK.getValue(DEFAULT_LLM_THINKING_EFFORT)
    return options.minWith(
        compareBy<String> { option ->
            val rank = LLM_THINKING_EFFORT_RANK[option] ?: wantedRank
            kotlin.math.abs(rank - wantedRank)
        }.thenByDescending { LLM_THINKING_EFFORT_RANK[it] ?: 0 },
    )
}

data class LlmLanguageRule(
    val id: String = UUID.randomUUID().toString(),
    val source: LlmTargetLanguage = LlmTargetLanguage.ZH_HANS,
    val target: LlmTargetLanguage = LlmTargetLanguage.EN,
)

data class LlmTranslationConfig(
    val enabled: Boolean = false,
    val provider: LlmApiProvider = LlmApiProvider.OPENAI_COMPATIBLE,
    val openAiBaseUrl: String = LlmApiProvider.OPENAI_COMPATIBLE.defaultBaseUrl,
    val anthropicBaseUrl: String = LlmApiProvider.ANTHROPIC_COMPATIBLE.defaultBaseUrl,
    val openAiModel: String = "",
    val anthropicModel: String = "",
    val openAiModels: List<String> = emptyList(),
    val anthropicModels: List<String> = emptyList(),
    val sourceLanguage: LlmSourceLanguage = LlmSourceLanguage.AUTO,
    val targetLanguage: LlmTargetLanguage = LlmTargetLanguage.ZH_HANS,
    val customStylePrompt: String = "",
    val autoLanguageRulesEnabled: Boolean = false,
    val autoLanguageRules: List<LlmLanguageRule> = emptyList(),
    val cacheLimitPreset: LlmTranslationCacheLimitPreset = LlmTranslationCacheLimitPreset.COUNT_100,
    val customCacheLimit: Int = DEFAULT_LLM_TRANSLATION_CACHE_LIMIT,
    val openAiThinkingEffort: String = DEFAULT_LLM_THINKING_EFFORT,
    val anthropicThinkingEffort: String = DEFAULT_LLM_THINKING_EFFORT,
    val openAiModelEfforts: Map<String, List<String>> = emptyMap(),
    val anthropicModelEfforts: Map<String, List<String>> = emptyMap(),
    val openAiReasoningCatalogKnown: Boolean = false,
    val anthropicReasoningCatalogKnown: Boolean = false,
) {
    fun effectiveCacheLimit(): Int = sanitizeLlmTranslationCacheLimit(
        cacheLimitPreset.count ?: customCacheLimit,
    )

    fun baseUrlFor(targetProvider: LlmApiProvider = provider): String = when (targetProvider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> openAiBaseUrl.trim().ifBlank { targetProvider.defaultBaseUrl }
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicBaseUrl.trim().ifBlank { targetProvider.defaultBaseUrl }
    }

    fun activeBaseUrl(): String = baseUrlFor(provider)

    fun activeModel(): String = when (provider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> openAiModel.trim()
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicModel.trim()
    }

    fun thinkingEffortFor(targetProvider: LlmApiProvider = provider): String = normalizeThinkingEffort(
        when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> openAiThinkingEffort
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicThinkingEffort
        },
    )

    fun modelEffortsFor(targetProvider: LlmApiProvider = provider): Map<String, List<String>> = when (targetProvider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> openAiModelEfforts
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicModelEfforts
    }

    fun reasoningCatalogKnown(targetProvider: LlmApiProvider = provider): Boolean = when (targetProvider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> openAiReasoningCatalogKnown
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicReasoningCatalogKnown
    }

    fun activeThinkingEfforts(): List<String> {
        val model = activeModel()
        val efforts = modelEffortsFor()
        if (model.isNotEmpty() && model in efforts) {
            val resolved = efforts.getValue(model)
            return resolved.ifEmpty { LLM_THINKING_EFFORT_FALLBACK }
        }
        if (!reasoningCatalogKnown()) return LLM_THINKING_EFFORT_FALLBACK
        val union = sortThinkingEfforts(efforts.values.flatten())
        return union.ifEmpty { LLM_THINKING_EFFORT_FALLBACK }
    }

    fun activeThinkingEffort(): String = matchThinkingEffort(thinkingEffortFor(), activeThinkingEfforts())

    fun shouldSendThinkingEffort(): Boolean {
        val model = activeModel()
        if (model.isEmpty()) return false
        if (!reasoningCatalogKnown()) return true
        val efforts = modelEffortsFor()[model] ?: return false
        return efforts.isNotEmpty()
    }

    fun activeModels(): List<String> {
        val raw = when (provider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> openAiModels
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicModels
        }
        val selected = activeModel()
        return if (selected.isNotBlank() && selected !in raw) {
            listOf(selected) + raw
        } else {
            raw
        }
    }

    fun withProvider(targetProvider: LlmApiProvider): LlmTranslationConfig {
        if (targetProvider == provider) return this
        return copy(provider = targetProvider)
            .resetThinkingEffort(targetProvider, clearCatalog = false)
            .rematchThinkingEffort(targetProvider)
    }

    fun withBaseUrl(value: String, targetProvider: LlmApiProvider = provider): LlmTranslationConfig {
        val cleaned = value.trim().ifBlank { targetProvider.defaultBaseUrl }
        val changed = cleaned != baseUrlFor(targetProvider)
        val next = when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> copy(openAiBaseUrl = cleaned)
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(anthropicBaseUrl = cleaned)
        }
        return if (changed) next.resetThinkingEffort(targetProvider, clearCatalog = true) else next
    }

    fun withSelectedModel(model: String, targetProvider: LlmApiProvider = provider): LlmTranslationConfig {
        val trimmed = model.trim()
        val next = when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> copy(openAiModel = trimmed)
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(anthropicModel = trimmed)
        }
        return next.rematchThinkingEffort(targetProvider)
    }

    fun withModels(models: List<String>, targetProvider: LlmApiProvider = provider): LlmTranslationConfig {
        val cleaned = models.map(String::trim).filter(String::isNotEmpty).distinct()
        val current = when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> openAiModel.trim()
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicModel.trim()
        }
        val nextSelected = when {
            current.isNotEmpty() && current in cleaned -> current
            cleaned.isNotEmpty() -> cleaned.first()
            else -> current
        }
        val next = when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> copy(openAiModels = cleaned, openAiModel = nextSelected)
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(anthropicModels = cleaned, anthropicModel = nextSelected)
        }
        return next.rematchThinkingEffort(targetProvider)
    }

    internal fun withModelCatalog(
        catalog: List<LlmModelCapability>,
        targetProvider: LlmApiProvider = provider,
    ): LlmTranslationConfig {
        val efforts = LinkedHashMap<String, List<String>>()
        for (model in catalog) {
            val id = model.id.trim()
            if (id.isEmpty()) continue
            efforts[id] = model.resolvedEfforts()
        }
        val known = catalog.any { it.supportsReasoning || it.efforts.isNotEmpty() || it.effortsKnown }
        val cleaned = catalog.map { it.id.trim() }.filter(String::isNotEmpty).distinct()
        val current = when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> openAiModel.trim()
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> anthropicModel.trim()
        }
        val nextSelected = when {
            current.isNotEmpty() && current in cleaned -> current
            cleaned.isNotEmpty() -> cleaned.first()
            else -> current
        }
        val withCatalog = when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> copy(
                openAiModels = cleaned,
                openAiModel = nextSelected,
                openAiModelEfforts = efforts,
                openAiReasoningCatalogKnown = known,
            )
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(
                anthropicModels = cleaned,
                anthropicModel = nextSelected,
                anthropicModelEfforts = efforts,
                anthropicReasoningCatalogKnown = known,
            )
        }
        return withCatalog.rematchThinkingEffort(targetProvider)
    }

    fun withThinkingEffort(effort: String, targetProvider: LlmApiProvider = provider): LlmTranslationConfig {
        val matched = matchThinkingEffort(effort, if (targetProvider == provider) activeThinkingEfforts() else LLM_THINKING_EFFORT_FALLBACK)
        return when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> copy(openAiThinkingEffort = matched)
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(anthropicThinkingEffort = matched)
        }
    }

    private fun resetThinkingEffort(
        targetProvider: LlmApiProvider,
        clearCatalog: Boolean,
    ): LlmTranslationConfig = when (targetProvider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> copy(
            openAiThinkingEffort = DEFAULT_LLM_THINKING_EFFORT,
            openAiModelEfforts = if (clearCatalog) emptyMap() else openAiModelEfforts,
            openAiReasoningCatalogKnown = if (clearCatalog) false else openAiReasoningCatalogKnown,
        )
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(
            anthropicThinkingEffort = DEFAULT_LLM_THINKING_EFFORT,
            anthropicModelEfforts = if (clearCatalog) emptyMap() else anthropicModelEfforts,
            anthropicReasoningCatalogKnown = if (clearCatalog) false else anthropicReasoningCatalogKnown,
        )
    }

    private fun rematchThinkingEffort(targetProvider: LlmApiProvider): LlmTranslationConfig {
        val available = copy(provider = targetProvider).activeThinkingEfforts()
        val matched = matchThinkingEffort(thinkingEffortFor(targetProvider), available)
        return when (targetProvider) {
            LlmApiProvider.OPENAI_COMPATIBLE -> copy(openAiThinkingEffort = matched)
            LlmApiProvider.ANTHROPIC_COMPATIBLE -> copy(anthropicThinkingEffort = matched)
        }
    }

    fun hasExplicitLanguageConflict(): Boolean =
        resolveTargetLanguage(sourceLanguage).let { resolved ->
            sourceLanguage != LlmSourceLanguage.AUTO && sourceLanguage.code == resolved.code
        }

    fun resolveTargetLanguage(effectiveSource: LlmSourceLanguage?): LlmTargetLanguage {
        if (autoLanguageRulesEnabled && effectiveSource != null && effectiveSource != LlmSourceLanguage.AUTO) {
            val matched = autoLanguageRules.firstOrNull { it.source.code == effectiveSource.code }
            if (matched != null) return matched.target
        }
        return targetLanguage
    }
}

internal object LlmTranslationCodec {
    private const val MAX_PROMPT_LENGTH = 2000

    fun encode(config: LlmTranslationConfig): String = JSONObject()
        .put("enabled", config.enabled)
        .put("provider", config.provider.name)
        .put("openAiBaseUrl", config.openAiBaseUrl)
        .put("anthropicBaseUrl", config.anthropicBaseUrl)
        .put("openAiModel", config.openAiModel)
        .put("anthropicModel", config.anthropicModel)
        .put("openAiModels", JSONArray(config.openAiModels))
        .put("anthropicModels", JSONArray(config.anthropicModels))
        .put("sourceLanguage", config.sourceLanguage.name)
        .put("targetLanguage", config.targetLanguage.name)
        .put("customStylePrompt", config.customStylePrompt.take(MAX_PROMPT_LENGTH))
        .put("autoLanguageRulesEnabled", config.autoLanguageRulesEnabled)
        .put("autoLanguageRules", JSONArray().apply {
            for (rule in config.autoLanguageRules) {
                put(
                    JSONObject()
                        .put("id", rule.id)
                        .put("source", rule.source.name)
                        .put("target", rule.target.name),
                )
            }
        })
        .put("cacheLimitPreset", config.cacheLimitPreset.name)
        .put("customCacheLimit", sanitizeLlmTranslationCacheLimit(config.customCacheLimit))
        .put("openAiThinkingEffort", normalizeThinkingEffort(config.openAiThinkingEffort))
        .put("anthropicThinkingEffort", normalizeThinkingEffort(config.anthropicThinkingEffort))
        .put("openAiModelEfforts", encodeEffortMap(config.openAiModelEfforts))
        .put("anthropicModelEfforts", encodeEffortMap(config.anthropicModelEfforts))
        .put("openAiReasoningCatalogKnown", config.openAiReasoningCatalogKnown)
        .put("anthropicReasoningCatalogKnown", config.anthropicReasoningCatalogKnown)
        .toString()

    fun decode(raw: String?): LlmTranslationConfig {
        if (raw.isNullOrBlank()) return LlmTranslationConfig()
        val defaults = LlmTranslationConfig()
        return runCatching {
            val json = JSONObject(raw)
            LlmTranslationConfig(
                enabled = json.optBoolean("enabled", defaults.enabled),
                provider = LlmApiProvider.entries.firstOrNull { it.name == json.optString("provider") }
                    ?: defaults.provider,
                openAiBaseUrl = json.optString("openAiBaseUrl").trim().ifBlank { defaults.openAiBaseUrl },
                anthropicBaseUrl = json.optString("anthropicBaseUrl").trim().ifBlank { defaults.anthropicBaseUrl },
                openAiModel = json.optString("openAiModel").trim(),
                anthropicModel = json.optString("anthropicModel").trim(),
                openAiModels = readStringList(json.optJSONArray("openAiModels")),
                anthropicModels = readStringList(json.optJSONArray("anthropicModels")),
                sourceLanguage = LlmSourceLanguage.entries.firstOrNull { it.name == json.optString("sourceLanguage") }
                    ?: defaults.sourceLanguage,
                targetLanguage = LlmTargetLanguage.entries.firstOrNull { it.name == json.optString("targetLanguage") }
                    ?: defaults.targetLanguage,
                customStylePrompt = json.optString("customStylePrompt").take(MAX_PROMPT_LENGTH),
                autoLanguageRulesEnabled = json.optBoolean("autoLanguageRulesEnabled", false),
                autoLanguageRules = readRules(json.optJSONArray("autoLanguageRules")),
                cacheLimitPreset = LlmTranslationCacheLimitPreset.fromPreference(
                    json.optString("cacheLimitPreset").takeIf { it.isNotBlank() },
                ),
                customCacheLimit = sanitizeLlmTranslationCacheLimit(
                    json.optInt("customCacheLimit", defaults.customCacheLimit),
                ),
                openAiThinkingEffort = normalizeThinkingEffort(
                    json.optString("openAiThinkingEffort").takeIf { it.isNotBlank() },
                ),
                anthropicThinkingEffort = normalizeThinkingEffort(
                    json.optString("anthropicThinkingEffort").takeIf { it.isNotBlank() },
                ),
                openAiModelEfforts = decodeEffortMap(json.optJSONObject("openAiModelEfforts")),
                anthropicModelEfforts = decodeEffortMap(json.optJSONObject("anthropicModelEfforts")),
                openAiReasoningCatalogKnown = json.optBoolean("openAiReasoningCatalogKnown", false),
                anthropicReasoningCatalogKnown = json.optBoolean("anthropicReasoningCatalogKnown", false),
            )
        }.getOrDefault(defaults)
    }

    private fun readRules(array: JSONArray?): List<LlmLanguageRule> {
        if (array == null) return emptyList()
        val list = ArrayList<LlmLanguageRule>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val source = LlmTargetLanguage.entries.firstOrNull { it.name == item.optString("source") } ?: continue
            val target = LlmTargetLanguage.entries.firstOrNull { it.name == item.optString("target") } ?: continue
            val id = item.optString("id").trim().ifBlank { UUID.randomUUID().toString() }
            list.add(LlmLanguageRule(id = id, source = source, target = target))
        }
        return list
    }

    private fun encodeEffortMap(map: Map<String, List<String>>): JSONObject = JSONObject().apply {
        for ((model, efforts) in map) {
            put(model, JSONArray(sortThinkingEfforts(efforts)))
        }
    }

    private fun decodeEffortMap(obj: JSONObject?): Map<String, List<String>> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val model = keys.next().trim()
            if (model.isEmpty()) continue
            out[model] = sortThinkingEfforts(readStringList(obj.optJSONArray(model)))
        }
        return out
    }

    private fun readStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val list = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optString(i).trim()
            if (item.isNotEmpty() && item !in list) list.add(item)
        }
        return list
    }
}

/** Stores API keys encrypted via Android Keystore AES/GCM per provider. */
class LlmApiKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences("aura.llm.secret", Context.MODE_PRIVATE)

    private fun aliasFor(provider: LlmApiProvider): String = when (provider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> "aura.llm.apikey.openai"
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> "aura.llm.apikey.anthropic"
    }

    private fun prefKeyFor(provider: LlmApiProvider): String = when (provider) {
        LlmApiProvider.OPENAI_COMPATIBLE -> "openai_key"
        LlmApiProvider.ANTHROPIC_COMPATIBLE -> "anthropic_key"
    }

    private fun secretKey(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    fun read(provider: LlmApiProvider): String = runCatching {
        val payload = prefs.getString(prefKeyFor(provider), null) ?: return ""
        val parts = payload.split(':')
        if (parts.size != 2) return ""
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, secretKey(aliasFor(provider)), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        }
    }.getOrDefault("")

    fun save(provider: LlmApiProvider, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clear(provider)
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secretKey(aliasFor(provider)))
        }
        val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val encoded = "${Base64.encodeToString(cipher.iv, Base64.NO_WRAP)}:${Base64.encodeToString(encrypted, Base64.NO_WRAP)}"
        prefs.edit().putString(prefKeyFor(provider), encoded).apply()
    }

    fun clear(provider: LlmApiProvider) {
        prefs.edit().remove(prefKeyFor(provider)).apply()
    }
}

internal fun maskLlmApiKey(key: String): String {
    val trimmed = key.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.length <= 8) return "••••${trimmed.takeLast(minOf(2, trimmed.length))}"
    return "${trimmed.take(3)}••••${trimmed.takeLast(4)}"
}

class LlmTranslationSettings(context: Context) {
    private val prefs = context.getSharedPreferences("aura.llm.translation", Context.MODE_PRIVATE)
    private val keyStore = LlmApiKeyStore(context)
    private val mutable = MutableStateFlow(LlmTranslationCodec.decode(prefs.getString(KEY_CONFIG, null)))
    private val activeKeyMutable = MutableStateFlow(keyStore.read(mutable.value.provider))
    private val revisionMutable = MutableStateFlow(0L)

    init {
        LlmTranslationCache.updateMaxEntries(mutable.value.effectiveCacheLimit())
    }

    val state: StateFlow<LlmTranslationConfig> = mutable.asStateFlow()
    val activeApiKey: StateFlow<String> = activeKeyMutable.asStateFlow()
    val revision: StateFlow<Long> = revisionMutable.asStateFlow()

    val current: LlmTranslationConfig get() = mutable.value

    @Synchronized
    fun reload() {
        val next = LlmTranslationCodec.decode(prefs.getString(KEY_CONFIG, null))
        mutable.value = next
        LlmTranslationCache.updateMaxEntries(next.effectiveCacheLimit())
        activeKeyMutable.value = keyStore.read(next.provider)
        revisionMutable.value++
    }

    fun apiKeyFor(provider: LlmApiProvider = mutable.value.provider): String =
        if (provider == mutable.value.provider) activeKeyMutable.value else keyStore.read(provider)

    fun saveApiKey(apiKey: String, provider: LlmApiProvider = mutable.value.provider) {
        keyStore.save(provider, apiKey)
        if (provider == mutable.value.provider) {
            activeKeyMutable.value = keyStore.read(provider)
        }
        revisionMutable.value++
    }

    @Synchronized
    fun update(transform: (LlmTranslationConfig) -> LlmTranslationConfig) {
        val before = mutable.value
        val next = transform(before)
        mutable.value = next
        prefs.edit().putString(KEY_CONFIG, LlmTranslationCodec.encode(next)).apply()
        LlmTranslationCache.updateMaxEntries(next.effectiveCacheLimit())
        if (next.provider != before.provider) {
            activeKeyMutable.value = keyStore.read(next.provider)
        }
        if (behaviorChanged(before, next)) {
            revisionMutable.value++
        }
    }

    private fun behaviorChanged(before: LlmTranslationConfig, after: LlmTranslationConfig): Boolean =
        before.enabled != after.enabled ||
            before.provider != after.provider ||
            before.activeBaseUrl() != after.activeBaseUrl() ||
            before.activeModel() != after.activeModel() ||
            before.sourceLanguage != after.sourceLanguage ||
            before.targetLanguage != after.targetLanguage ||
            before.customStylePrompt != after.customStylePrompt ||
            before.autoLanguageRulesEnabled != after.autoLanguageRulesEnabled ||
            before.autoLanguageRules != after.autoLanguageRules ||
            before.activeThinkingEffort() != after.activeThinkingEffort()

    private companion object {
        const val KEY_CONFIG = "config"
    }
}
