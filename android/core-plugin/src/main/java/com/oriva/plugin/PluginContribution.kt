package com.oriva.plugin

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

object PluginSlots {
    const val PLAN_DETAIL_PROTECTION = "plan.detail.protection"
    const val PLAN_EDIT_CONFIGURATION = "plan.edit.configuration"
    const val TODAY_SECTION = "today.section"
    const val NAV_EXTENSION = "nav.extension"
    const val ASSISTANT_TOOL = "assistant.tool"
    val registered: Set<String> = setOf(
        PLAN_DETAIL_PROTECTION,
        PLAN_EDIT_CONFIGURATION,
        TODAY_SECTION,
        NAV_EXTENSION,
        ASSISTANT_TOOL,
    )
    val v3Only: Set<String> = setOf(TODAY_SECTION, NAV_EXTENSION, ASSISTANT_TOOL)
}

@Serializable
enum class ContributionTone {
    @SerialName("neutral") NEUTRAL,
    @SerialName("active") ACTIVE,
    @SerialName("warn") WARN,
}

@Serializable
enum class ContributionActionInput { NONE, APPLICATION_SINGLE }

@Serializable
data class PluginInlineBadge(
    val text: String,
    val tone: ContributionTone = ContributionTone.NEUTRAL,
)

@Serializable
data class PluginChecklistItem(
    val id: String,
    val text: String,
    val checked: Boolean = false,
    val actionLabel: String? = null,
    val actionPayload: String? = null,
)

@Serializable
data class PluginNoteCardItem(
    val id: String,
    val text: String,
    val pinned: Boolean = false,
    val meta: String? = null,
    val actionLabel: String? = null,
    val actionPayload: String? = null,
)

/** Closed host-owned shapes. Labels and availability copy belong to the declaring plugin. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed class PluginContribution {
    abstract val id: String
    abstract val slot: String
    abstract val shapeVersion: Int

    @Serializable @SerialName("FormSection")
    data class FormSection(
        override val id: String,
        override val slot: String,
        val title: String,
        val fields: List<PluginFormField>,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("StatusLine")
    data class StatusLine(
        override val id: String,
        override val slot: String,
        val text: String,
        val tone: ContributionTone = ContributionTone.NEUTRAL,
        val requiresCapability: PluginCapability? = null,
        val unavailableText: String? = null,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("ActionRow")
    data class ActionRow(
        override val id: String,
        override val slot: String,
        val label: String,
        val actionId: String,
        val input: ContributionActionInput = ContributionActionInput.NONE,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("CapabilityRequest")
    data class CapabilityRequest(
        override val id: String,
        override val slot: String,
        val reason: String,
        val capabilityId: PluginCapability,
        val actionId: String,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("Badge")
    data class Badge(
        override val id: String,
        override val slot: String,
        val text: String,
        val tone: ContributionTone = ContributionTone.NEUTRAL,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("Checklist")
    data class Checklist(
        override val id: String,
        override val slot: String,
        val title: String,
        val items: List<PluginChecklistItem> = emptyList(),
        val allowAdd: Boolean = false,
        val toggleEvent: String,
        val addEvent: String,
        val deleteEvent: String? = null,
        val itemActionEvent: String? = null,
        val badge: PluginInlineBadge? = null,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("QuickCapture")
    data class QuickCapture(
        override val id: String,
        override val slot: String,
        val placeholder: String,
        val submitLabel: String,
        val submitEvent: String,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("NoteCards")
    data class NoteCards(
        override val id: String,
        override val slot: String,
        val title: String? = null,
        val notes: List<PluginNoteCardItem> = emptyList(),
        val pinEvent: String? = null,
        val deleteEvent: String? = null,
        val itemActionEvent: String? = null,
        override val shapeVersion: Int = 1,
    ) : PluginContribution()

    @Serializable @SerialName("AssistantTool")
    data class AssistantTool(
        override val id: String,
        override val slot: String = PluginSlots.ASSISTANT_TOOL,
        val toolName: String,
        val label: String,
        val description: String,
        val actionId: String,
        val hints: List<String> = emptyList(),
        override val shapeVersion: Int = 1,
    ) : PluginContribution()
}

@Serializable
data class PluginFormChoice(val value: String, val label: String)

@Serializable
data class PluginFormField(
    val id: String,
    val kind: String,
    val label: String,
    val value: JsonPrimitive,
    val onEvent: String,
    val options: List<PluginFormChoice> = emptyList(),
)

/** The event must match the declared field type before any plugin code receives it. */
fun validFormValue(field: PluginFormField, value: String): Boolean = when (field.kind) {
    "switch" -> value == "true" || value == "false"
    "text" -> value.length <= 4096
    "choice" -> field.options.any { it.value == value }
    else -> false
}

/** Registered catalog; system requests are distinct from the runtime action and storage interfaces. */
object PluginCapabilityCatalog {
    val system: Set<PluginCapability> = setOf(
        PluginCapability.USAGE_STATS, PluginCapability.ACCESSIBILITY,
        PluginCapability.DND, PluginCapability.NOTIFICATIONS, PluginCapability.LOCATION,
    )
    val registered: Set<PluginCapability> = PluginCapability.entries.toSet()
}

internal fun validateContributions(manifest: PluginManifest) {
    validateContributionList(manifest.contractVersion, manifest.requiredCapabilities, manifest.contributions)
}

internal fun validateContributionList(
    contractVersion: Int,
    requiredCapabilities: Set<PluginCapability>,
    contributions: List<PluginContribution>,
) {
    val ids = mutableSetOf<String>()
    val fieldIds = mutableSetOf<String>()
    contributions.forEach { item ->
        require(item.id.isNotBlank() && ids.add(item.id)) { "Blank or duplicate contribution id" }
        require(item.slot in PluginSlots.registered) { "Unsupported contribution slot ${item.slot}" }
        require(item.shapeVersion == 1) { "Unsupported contribution shape version ${item.shapeVersion}" }
        if (item.slot in PluginSlots.v3Only) {
            require(contractVersion >= 3) { "Slot ${item.slot} requires contract v3" }
        }
        when (item) {
            is PluginContribution.FormSection -> {
                require(contractVersion >= 2 && item.slot == PluginSlots.PLAN_EDIT_CONFIGURATION)
                require(item.title.isNotBlank() && item.fields.isNotEmpty() && item.fields.size <= 32)
                require(item.fields.map { it.id }.distinct().size == item.fields.size) { "Duplicate form field" }
                item.fields.forEach { field ->
                    require(fieldIds.add(field.id)) { "Duplicate plugin form field ${field.id}" }
                    require(field.id.isNotBlank() && field.label.isNotBlank() && field.onEvent.isNotBlank())
                    require(when (field.kind) {
                        "switch" -> !field.value.isString && field.value.booleanOrNull != null
                        "text" -> field.value.isString && field.value.content.length <= 4096
                        "choice" -> field.value.isString && field.options.isNotEmpty() && field.options.size <= 64 &&
                            field.options.map { it.value }.distinct().size == field.options.size &&
                            field.options.all { it.value.isNotBlank() && it.label.isNotBlank() } && validFormValue(field, field.value.content)
                        else -> false
                    }) { "Invalid form field ${field.id}" }
                }
            }
            is PluginContribution.StatusLine -> {
                require(item.text.isNotBlank()) { "Status text is required" }
                item.requiresCapability?.let { capability ->
                    require(capability in PluginCapabilityCatalog.system && capability in requiredCapabilities) { "Undeclared status capability" }
                    require(!item.unavailableText.isNullOrBlank()) { "Unavailable status copy is required" }
                }
            }
            is PluginContribution.ActionRow -> require(item.label.isNotBlank() && item.actionId.isNotBlank()) { "Action label/id are required" }
            is PluginContribution.CapabilityRequest -> {
                require(item.reason.isNotBlank() && item.actionId.isNotBlank()) { "Capability reason/action are required" }
                val evaluation = CapabilityPolicy.evaluate(requiredCapabilities, PluginCapabilityCatalog.system)
                require(item.capabilityId in evaluation.granted) { "Undeclared or unsupported system capability ${item.capabilityId}" }
            }
            is PluginContribution.Badge -> {
                require(contractVersion >= 3) { "Badge requires contract v3" }
                require(item.text.isNotBlank() && item.text.length <= 64) { "Invalid badge text" }
            }
            is PluginContribution.Checklist -> {
                require(contractVersion >= 3) { "Checklist requires contract v3" }
                require(item.title.isNotBlank() && item.toggleEvent.isNotBlank() && item.addEvent.isNotBlank()) {
                    "Checklist title/events are required"
                }
                require(item.items.size <= 200) { "Too many checklist items" }
                item.badge?.let { require(it.text.isNotBlank() && it.text.length <= 64) }
                item.items.forEach { entry ->
                    require(entry.id.isNotBlank() && entry.text.isNotBlank() && entry.text.length <= 512) {
                        "Invalid checklist item"
                    }
                }
            }
            is PluginContribution.QuickCapture -> {
                require(contractVersion >= 3) { "QuickCapture requires contract v3" }
                require(item.placeholder.isNotBlank() && item.submitLabel.isNotBlank() && item.submitEvent.isNotBlank()) {
                    "QuickCapture fields are required"
                }
            }
            is PluginContribution.NoteCards -> {
                require(contractVersion >= 3) { "NoteCards requires contract v3" }
                require(item.notes.size <= 200) { "Too many note cards" }
                item.notes.forEach { note ->
                    require(note.id.isNotBlank() && note.text.isNotBlank() && note.text.length <= 2048) {
                        "Invalid note card"
                    }
                }
            }
            is PluginContribution.AssistantTool -> {
                require(contractVersion >= 3 && item.slot == PluginSlots.ASSISTANT_TOOL) {
                    "AssistantTool requires contract v3 and assistant.tool slot"
                }
                require(item.toolName.isNotBlank() && item.label.isNotBlank() && item.description.isNotBlank() && item.actionId.isNotBlank()) {
                    "AssistantTool fields are required"
                }
                require(item.hints.size <= 16 && item.hints.all { it.isNotBlank() && it.length <= 80 }) {
                    "Invalid AssistantTool hints"
                }
            }
        }
    }
}

data class BoundPluginContribution(
    val pluginId: String,
    val pluginName: String,
    val contribution: PluginContribution,
    val artifactIdentity: PluginArtifactIdentity? = null,
)

interface PluginLiveContributionProvider {
    fun liveContributions(): List<PluginContribution>
}

fun visibleContributions(items: List<BoundPluginContribution>, granted: Set<PluginCapability>): List<BoundPluginContribution> = items.filterNot {
    val item = it.contribution
    item is PluginContribution.CapabilityRequest && item.capabilityId in granted
}

/** No stored contribution projection: removing a loaded plugin immediately removes its rows. */
fun projectContributions(plugins: List<LoadedPlugin>, slot: String): List<BoundPluginContribution> =
    plugins.sortedBy { it.manifest.id }.flatMap { plugin ->
        val contributions = (plugin.instance as? PluginLiveContributionProvider)?.liveContributions()
            ?: plugin.manifest.contributions
        contributions.filter { it.slot == slot }.map {
            BoundPluginContribution(plugin.manifest.id, plugin.manifest.name, it, plugin.artifactIdentity)
        }
    }

data class DraftPlanAction(val title: String)

data class PluginActionEvent(
    val planId: Long = 0L,
    val actionId: String,
    val packageName: String? = null,
    val appName: String? = null,
    val activeUntilMillis: Long = 0,
    val fieldId: String? = null,
    val value: String? = null,
    val kind: String = "action",
    val queryText: String? = null,
    val itemId: String? = null,
    val payload: String? = null,
)
fun interface PluginActionHandler { fun onAction(event: PluginActionEvent): String? }
fun interface PluginRichActionHandler { fun onActionResult(event: PluginActionEvent): PluginActionResult }
enum class PluginActionStatus { EXECUTED, UNAVAILABLE, FAILED_OPEN }
data class PluginActionResult(
    val status: PluginActionStatus,
    val message: String? = null,
    val draftPlan: DraftPlanAction? = null,
)

private fun PluginContribution.supportsActionEvent(actionId: String): Boolean = when (this) {
    is PluginContribution.ActionRow -> this.actionId == actionId
    is PluginContribution.Checklist -> actionId == toggleEvent || actionId == addEvent || actionId == deleteEvent || actionId == itemActionEvent
    is PluginContribution.QuickCapture -> actionId == submitEvent
    is PluginContribution.NoteCards -> actionId == pinEvent || actionId == deleteEvent || actionId == itemActionEvent
    is PluginContribution.AssistantTool -> this.actionId == actionId
    else -> false
}

fun dispatchContributionAction(plugins: List<LoadedPlugin>, pluginId: String, event: PluginActionEvent): PluginActionResult {
    val plugin = plugins.firstOrNull { it.manifest.id == pluginId } ?: return PluginActionResult(PluginActionStatus.UNAVAILABLE)
    val contributions = (plugin.instance as? PluginLiveContributionProvider)?.liveContributions()
        ?: plugin.manifest.contributions
    val declaredActionRow = contributions.filterIsInstance<PluginContribution.ActionRow>().firstOrNull { it.actionId == event.actionId }
    val declaredContributionAction = contributions.any { it.supportsActionEvent(event.actionId) }
    val richHandler = plugin.instance as? PluginRichActionHandler
    val handler = plugin.instance as? PluginActionHandler
    val field = contributions.filterIsInstance<PluginContribution.FormSection>()
        .flatMap { it.fields }.firstOrNull { it.onEvent == event.actionId && it.id == event.fieldId }
    if ((richHandler == null && handler == null) || (!declaredContributionAction && field == null)) {
        return PluginActionResult(PluginActionStatus.UNAVAILABLE)
    }
    if (event.fieldId != null && (field == null || event.value == null || !validFormValue(field, event.value))) {
        return PluginActionResult(PluginActionStatus.UNAVAILABLE)
    }
    if (declaredActionRow?.input == ContributionActionInput.APPLICATION_SINGLE && (event.packageName.isNullOrBlank() || event.activeUntilMillis <= 0)) {
        return PluginActionResult(PluginActionStatus.UNAVAILABLE)
    }
    return try {
        if (richHandler != null) richHandler.onActionResult(event)
        else PluginActionResult(PluginActionStatus.EXECUTED, handler!!.onAction(event))
    } catch (failure: Throwable) {
        PluginActionResult(PluginActionStatus.FAILED_OPEN, failure.message)
    }
}
