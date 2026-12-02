package com.oriva.app

import android.content.Context
import com.oriva.app.record.RecordStore
import com.oriva.app.sync.AppSync
import com.oriva.plugin.PluginQueryProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Reads Room and the same per-user cache as visible pages. No API client exists here. */
class CachedPluginQueries(
    context: Context,
    private val store: RecordStore = RecordStore(context.applicationContext),
    private val boundScope: String? = null,
    private val isCurrent: () -> Boolean = { true },
) : PluginQueryProvider {
    private val sync = AppSync.get(context.applicationContext)

    private fun query(read: suspend (String) -> String): String = runBlocking(Dispatchers.IO) {
        val identity = sync.captureUserPluginWriteIdentity()
        val scope = boundScope ?: identity.scope
        check(scope == identity.scope && isCurrent()) { "Plugin query scope is inactive" }
        val result = read(scope)
        check(identity == sync.captureUserPluginWriteIdentity() && isCurrent()) { "Scope changed during query" }
        result
    }

    override fun queryToday(date: String): String = query { scope ->
        val value = loadAssistantSnapshot(store, sync, date, scope)
        buildJsonObject {
            put("today", value.today)
            put("arrangements", JsonArray(value.arrangements.map(::JsonPrimitive)))
            put("plans", JsonArray(value.plans.map { plan -> buildJsonObject {
                put("id", plan.id); put("name", plan.name); put("enabled", plan.enabled)
                put("inWindow", plan.inWindow); put("remainingMinutes", plan.remainingMinutes)
            } }))
            put("continuousDays", value.continuousDays?.let(::JsonPrimitive) ?: JsonNull)
            put("todayUnlocks", value.todayUnlocks?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()
    }
    override fun queryPlan(id: Long): String = query { scope ->
        val scoped = store.forScope(scope)
        val plan = scoped.plan(id)
        val customTypes = scoped.planTypes()
        plan?.let { buildJsonObject {
            put("id", it.id); put("name", it.name); put("type", it.type)
            put("typeName", com.oriva.app.api.PlanTypes.label(it.type, customTypes))
            put("typeColor", com.oriva.app.api.PlanTypes.definition(it.type, customTypes).color)
            put("startTime", it.startTime?.let(::JsonPrimitive) ?: JsonNull)
            put("endTime", it.endTime?.let(::JsonPrimitive) ?: JsonNull)
            put("repeatRule", it.repeatRule?.let(::JsonPrimitive) ?: JsonNull)
            put("status", it.status?.let(::JsonPrimitive) ?: JsonNull)
            put("version", it.version?.let(::JsonPrimitive) ?: JsonNull)
        }.toString() } ?: "null"
    }
    override fun queryReport(period: String): String = query { scope ->
        require(period in setOf("day", "week", "month"))
        val report = sync.cache.readScope(scope).stats(period)
        report?.let { Json.encodeToString(it) } ?: "null"
    }
}
