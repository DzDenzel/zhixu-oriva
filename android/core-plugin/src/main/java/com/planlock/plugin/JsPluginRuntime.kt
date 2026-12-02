package com.planlock.plugin

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*

/** Stateless invocations share host projections and declarations, never native references. */
class JsPluginRuntime(
    private val manifest: PluginManifest,
    private val source: String,
    private val queries: PluginQueryProvider,
    private val limits: JsRuntimeLimits = JsRuntimeLimits(),
    private val storage: PluginStorageProvider = PluginHostStorage,
    private val onContributionsUpdated: () -> Unit = {},
) : PlanLockPlugin, PluginActionHandler, PluginRichActionHandler, PluginLiveContributionProvider, Closeable {
    private val closed = AtomicBoolean(false)
    private val liveState = AtomicReference(manifest.contributions)
    private val codec = Json { ignoreUnknownKeys = true }

    init { require(manifest.type == PluginType.JS) { "JS runtime requires JS manifest" } }

    override fun liveContributions(): List<PluginContribution> = liveState.get()

    fun initialize(capabilities: PluginCapabilities = EmptyPluginCapabilities): String {
        val raw = execute(buildJsonObject { put("kind", "load") }, capabilities)
        applyResultPayload(raw)
        return raw
    }

    override fun onDecision(decision: PluginDecision, capabilities: PluginCapabilities) {
        execute(buildJsonObject {
            put("kind", "decision"); put("planId", decision.planId)
            put("packageName", decision.packageName); put("appName", decision.appName?.let(::JsonPrimitive) ?: JsonNull)
            put("shouldTrack", decision.shouldTrack)
            put("configuration", configuration(decision.planId))
        }, capabilities)
    }

    override fun onAction(event: PluginActionEvent): String? = onActionResult(event).message

    override fun onActionResult(event: PluginActionEvent): PluginActionResult {
        val raw = execute(buildJsonObject {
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
            put("configuration", configuration(event.planId, event))
        }, EmptyPluginCapabilities)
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

    private fun configuration(planId: Long, proposal: PluginActionEvent? = null): JsonObject {
        val values = PluginHostConfiguration.read(manifest, planId).toMutableMap()
        if (proposal?.fieldId != null && proposal.value != null) values[proposal.fieldId] = proposal.value
        return JsonObject(values.mapValues { JsonPrimitive(it.value) })
    }

    // Each invocation owns a native context and bridge; independent event workers need no monitor.
    private fun execute(event: JsonObject, capabilities: PluginCapabilities): String {
        check(!closed.get()) { "JS plugin runtime is closed" }
        return QuickJsEngine.execute(
            source,
            manifest.entryPoint,
            event.toString(),
            JsPluginBridge(manifest.requiredCapabilities, capabilities, queries, manifest.id, storage),
            limits,
        )
    }

    // No JNI state survives an invocation. Closing prevents stale UI/event callbacks after uninstall.
    override fun close() { closed.set(true) }
}
