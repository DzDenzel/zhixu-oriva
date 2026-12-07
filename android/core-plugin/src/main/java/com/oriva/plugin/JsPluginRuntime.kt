package com.oriva.plugin

import com.oriva.plugin.sandbox.SandboxEvalResult
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*

internal class SandboxFailedOpenException(override val message: String) : IllegalStateException(message)

/** Stateless invocations share host projections and declarations, never native references. */
class JsPluginRuntime(
    private val manifest: PluginManifest,
    private val source: String,
    private val queries: PluginQueryProvider,
    private val limits: JsRuntimeLimits = JsRuntimeLimits(),
    private val storage: PluginStorageProvider = PluginHostStorage,
    private val onContributionsUpdated: () -> Unit = {},
    private val installConfigJson: String? = null,
    private val readConfiguration: (PluginManifest, Long) -> Map<String, String> = { manifest, id -> PluginHostConfiguration.read(manifest, id) },
    private val isCurrent: () -> Boolean = { true },
    private val sandboxEvaluator: ((eventJson: String, capabilities: PluginCapabilities) -> SandboxEvalResult)? = null,
) : OrivaPlugin, PluginActionHandler, PluginRichActionHandler, PluginLiveContributionProvider, Closeable {
    private val closed = AtomicBoolean(false)
    private val liveState = AtomicReference(manifest.contributions)
    private val codec = Json { ignoreUnknownKeys = true }

    init { require(manifest.type == PluginType.JS) { "JS runtime requires JS manifest" } }

    override fun liveContributions(): List<PluginContribution> = liveState.get()

    fun initialize(capabilities: PluginCapabilities = EmptyPluginCapabilities): String {
        val raw = execute(buildJsonObject {
            put("kind", "load")
            put("config", resolveInstallConfigElement())
            put("configuration", configuration(0L))
        }, capabilities)
        applyResultPayload(raw)
        return raw
    }

    override fun onDecision(decision: PluginDecision, capabilities: PluginCapabilities) {
        execute(buildJsonObject {
            put("kind", "decision"); put("planId", decision.planId)
            put("packageName", decision.packageName); put("appName", decision.appName?.let(::JsonPrimitive) ?: JsonNull)
            put("shouldTrack", decision.shouldTrack)
            put("config", resolveInstallConfigElement())
            put("configuration", configuration(decision.planId))
        }, capabilities)
    }

    override fun onAction(event: PluginActionEvent): String? = onActionResult(event).message

    override fun onActionResult(event: PluginActionEvent): PluginActionResult {
        val raw = try {
            execute(buildJsonObject {
                put("kind", event.kind)
                put("planId", event.planId)
                put("actionId", event.actionId)
                put("fieldId", event.fieldId?.let(::JsonPrimitive) ?: JsonNull)
                put("value", event.value?.let(::JsonPrimitive) ?: JsonNull)
                put("queryText", event.queryText?.let(::JsonPrimitive) ?: JsonNull)
                put("itemId", event.itemId?.let(::JsonPrimitive) ?: JsonNull)
                put("payload", event.payload?.let(::JsonPrimitive) ?: JsonNull)
                put("packageName", event.packageName?.let(::JsonPrimitive) ?: JsonNull)
                put("appName", event.appName?.let(::JsonPrimitive) ?: JsonNull)
                put("activeUntilMillis", event.activeUntilMillis)
                put("config", resolveInstallConfigElement())
                put("configuration", configuration(event.planId, event))
            }, EmptyPluginCapabilities)
        } catch (failedOpen: SandboxFailedOpenException) {
            return PluginActionResult(PluginActionStatus.FAILED_OPEN, failedOpen.message)
        }
        return applyResultPayload(raw)
    }

    private fun applyResultPayload(raw: String): PluginActionResult {
        val result = runCatching { Json.parseToJsonElement(raw) }.getOrDefault(JsonNull)
        val message = when (result) {
            JsonNull -> null
            is JsonPrimitive -> result.contentOrNull
            is JsonObject -> (result["message"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }?.take(500)
        var draftPlan: DraftPlanAction? = null
        if (result is JsonObject) {
            val contributionsEl = result["contributions"]
            if (contributionsEl is JsonArray) {
                runCatching {
                    val decoded = codec.decodeFromJsonElement<List<PluginContribution>>(contributionsEl)
                    validateContributionList(manifest.contractVersion, manifest.requiredCapabilities, decoded)
                    if (liveState.getAndSet(decoded) != decoded) {
                        onContributionsUpdated()
                    }
                }
            }
            val draftEl = result["draftPlan"]
            if (draftEl is JsonObject) {
                val title = (draftEl["title"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }?.take(120)
                if (title != null) draftPlan = DraftPlanAction(title)
            }
        }
        return PluginActionResult(PluginActionStatus.EXECUTED, message, draftPlan)
    }

    internal fun resolveInstallConfigElement(): JsonElement {
        checkCurrent()
        val config = installConfigJson
        checkCurrent()
        val raw = config?.trim()?.takeIf { it.isNotEmpty() }
            ?: return JsonNull
        return runCatching { codec.parseToJsonElement(raw) }.getOrDefault(JsonNull)
    }

    private fun resolveInstallConfigDefaults(): Map<String, String> {
        val obj = resolveInstallConfigElement() as? JsonObject ?: return emptyMap()
        return buildMap {
            obj.forEach { (key, value) ->
                if (value is JsonPrimitive && value !is JsonNull) {
                    put(key, value.content)
                }
            }
        }
    }

    internal fun configuration(planId: Long, proposal: PluginActionEvent? = null): JsonObject {
        val values = resolveInstallConfigDefaults().toMutableMap()
        values.putAll(readConfiguration(manifest, planId))
        checkCurrent()
        if (proposal?.fieldId != null && proposal.value != null) values[proposal.fieldId] = proposal.value
        return JsonObject(values.mapValues { JsonPrimitive(it.value) })
    }

    // Each invocation owns a native context and bridge; independent event workers need no monitor.
    private fun execute(event: JsonObject, capabilities: PluginCapabilities): String {
        checkCurrent()
        val result = if (sandboxEvaluator != null) {
            when (val eval = sandboxEvaluator.invoke(event.toString(), capabilities)) {
                is SandboxEvalResult.Success -> eval.rawJson
                is SandboxEvalResult.FailedOpen -> throw SandboxFailedOpenException(eval.message)
                is SandboxEvalResult.ScriptError -> throw IllegalStateException(eval.message)
            }
        } else {
            QuickJsEngine.execute(
                source,
                manifest.entryPoint,
                event.toString(),
                JsPluginBridge(manifest.requiredCapabilities, capabilities, queries, manifest.id, storage, ::isActive),
                limits,
            )
        }
        checkCurrent()
        return result
    }

    private fun isActive(): Boolean = !closed.get() && isCurrent()

    private fun checkCurrent() = check(isActive()) { "JS plugin runtime is closed" }

    // No JNI state survives an invocation. Closing prevents stale UI/event callbacks after uninstall.
    override fun close() { closed.set(true) }
}
