package com.oriva.app.api.dto

import com.oriva.app.api.RelocationProofDocument
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 统一响应体（对应后端 ApiResponse）。 */
@Serializable
data class ApiResponse<T>(
    val code: Int = 0,
    val message: String = "ok",
    val data: T? = null
)

@Serializable
data class DeviceRegisterRequest(
    val deviceUid: String,
    val deviceName: String? = null,
    val platform: String,
    val devicePublicKey: String? = null,
    val challengeId: String? = null,
    val deviceSignature: String? = null,
)

@Serializable
data class RegisterRequest(
    val account: String,
    val code: String,
    val password: String? = null,
    val deviceUid: String,
    val deviceName: String? = null,
    val platform: String,
    val devicePublicKey: String? = null,
    val challengeId: String? = null,
    val deviceSignature: String? = null,
)

@Serializable
data class LoginRequest(
    val account: String,
    val password: String? = null,
    val code: String? = null,
    val deviceUid: String,
    val deviceName: String? = null,
    val platform: String,
    val devicePublicKey: String? = null,
    val challengeId: String? = null,
    val deviceSignature: String? = null,
)

@Serializable
data class LoginChallengeRequest(
    val deviceUid: String,
)

@Serializable
data class LoginChallengeResponse(
    val challengeId: String = "",
    val challengeNonce: String = "",
    val expiresInSec: Long = 120L,
)

@Serializable
data class BindPublicKeyRequest(
    val devicePublicKey: String,
    val challengeId: String,
    val deviceSignature: String,
)

@Serializable
data class PendingApprovalView(
    val requestId: String = "",
    @SerialName("newDeviceName") val candidateDeviceName: String? = null,
    @SerialName("platform") val candidatePlatform: String? = null,
    @SerialName("ip") val candidateIp: String? = null,
    @SerialName("coarseLocation") val candidateLocation: String? = null,
    val verificationCode: String? = null,
    @SerialName("loginAt") val createdAt: String? = null,
    val expiresAt: String? = null,
    val decisionNonce: String? = null,
)

@Serializable
data class ApprovalDecisionRequest(
    val decision: String,
    val decisionNonce: String,
    val verificationCode: String? = null,
)

@Serializable
data class ApprovalDecisionResult(
    val requestId: String = "",
    val status: String = "",
    val resolvedAt: String? = null,
)

@Serializable
data class ApprovalPollView(
    val requestId: String = "",
    val status: String = "",
    val expiresAt: String? = null,
    val onlineTrustedDeviceCount: Int = 0,
)

@Serializable
data class FallbackSendCodeRequest(
    val method: String = "ACCOUNT_OTP",
)

@Serializable
data class FallbackSendCodeResult(
    val maskedTarget: String = "",
    val cooldownSec: Int = 60,
)

@Serializable
data class FallbackVerifyRequest(
    val method: String = "ACCOUNT_OTP",
    val code: String,
)

@Serializable
data class ClientReleaseView(
    val serverVersion: String = "",
    val minClientVersion: String = "",
    val recommendedClientVersion: String = "",
    val migrationVersion: String = "",
    val apiContractVersion: Int = 2,
    val capabilities: List<String> = emptyList(),
    val comparison: String = "UNKNOWN",
    val releasePageUrl: String? = null,
    val androidDownloadUrl: String? = null,
)

@Serializable
data class SendCodeRequest(
    val account: String,
    val scene: String
)

@Serializable
data class MergeRequest(val guestUserId: Long? = null, val guestToken: String? = null)

@Serializable
data class AuthResponse(
    val token: String? = null,
    val userId: Long? = null,
    val deviceId: Long? = null,
    val deviceUid: String? = null,
    val guestUserId: Long? = null,
    val approvalStatus: String? = null,
    val approvalRequestId: String? = null,
    val pendingToken: String? = null,
    val verificationCode: String? = null,
    val expiresAt: String? = null,
    val expiresInSec: Long? = null,
    val onlineTrustedDeviceCount: Int? = null,
    val allDevicesOffline: Boolean? = null,
    val fallbackMethods: List<String>? = null,
)

@Serializable
data class MeResponse(
    val userId: Long = 0,
    val deviceId: Long? = null,
    val accountMasked: String? = null,
    val userType: String? = null,
    val guest: Boolean = false,
    val deviceName: String? = null,
    val devicePlatform: String? = null,
    val instanceLabel: String? = null,
    val deploymentEnabled: Boolean = false,
    val version: String? = null,
    val securityQuestion: String? = null,
    val instanceId: String? = null,
    val relocationPublicKey: String? = null,
)

@Serializable
data class InstanceIdentityResponse(
    val instanceId: String? = null,
    val relocationPublicKey: String? = null,
    val initialized: Boolean = false,
    val instanceLabel: String? = null,
    val challengeNonce: String? = null,
    val challengeSignature: String? = null,
)

@Serializable
data class RelocationProofRequest(
    val targetOrigin: String,
)

typealias RelocationProofResponse = RelocationProofDocument

@Serializable
data class DeviceDto(
    val id: Long = 0,
    val userId: Long = 0,
    val deviceName: String? = null,
    val platform: String? = null,
    val deviceUid: String? = null,
    val isPrimary: Boolean? = null,
    val lastOnlineAt: String? = null,
    val online: Boolean? = null,
    val lastLoginAt: String? = null,
    val lastLoginIp: String? = null,
    val lastLoginLocation: String? = null,
    val keyBound: Boolean = false,
)

@Serializable
data class RepeatRule(
    val type: String? = null,
    val weekdays: List<Int>? = null,
    val dates: List<String>? = null
)

@Serializable
data class RemindMethods(
    val notification: Boolean = true,
    val sound: Boolean = false,
    val multiDevice: Boolean = false,
    val repeatMultiple: Boolean = false
)

@Serializable
data class PlanUpsertRequest(
    val name: String,
    val type: String,
    val startTime: String,
    val endTime: String,
    val repeatRule: RepeatRule? = null,
    val color: String? = null,
    val icon: String? = null,
    val remindAdvanceMin: Int? = 15,
    val remindMethods: RemindMethods? = null,
    val clientId: String? = null,
    val endedOccurrenceDate: String? = null,
    val statusLog: String? = null,
)

@Serializable
data class PlanDto(
    val id: Long = 0,
    val userId: Long = 0,
    val name: String = "",
    val type: String = "",
    val startTime: String? = null,
    val endTime: String? = null,
    val repeatRule: RepeatRule? = null,
    val color: String? = null,
    val icon: String? = null,
    val remindAdvanceMin: Int? = null,
    val remindMethods: RemindMethods? = null,
    val status: Int? = null,
    val version: Long? = null,
    val clientId: String? = null,
    val endedOccurrenceDate: String? = null,
    val statusLog: String? = null,
    val deletedAt: String? = null,
)

@Serializable
data class ScheduleUpsertRequest(
    val title: String,
    val startDate: String,
    val startTime: String? = null,
    val endDate: String,
    val endTime: String? = null,
    val allDay: Boolean = false,
    val location: String? = null,
    val note: String? = null,
    val remindAdvanceMin: Int? = null,
    val repeatRule: String? = null,
    val linkedPlanId: Long? = null,
    val tzId: String? = null,
    val clientId: String? = null,
    val locationLat: Double? = null,
    val locationLon: Double? = null,
)

@Serializable
data class ScheduleDto(
    val id: Long = 0,
    val userId: Long = 0,
    val title: String = "",
    val startDate: String = "",
    val startTime: String? = null,
    val endDate: String = "",
    val endTime: String? = null,
    val allDay: Boolean = false,
    val location: String? = null,
    val note: String? = null,
    val remindAdvanceMin: Int? = null,
    val repeatRule: String? = null,
    val linkedPlanId: Long? = null,
    val tzId: String? = null,
    val status: Int = 1,
    val version: Long = 0,
    val clientId: String? = null,
    val locationLat: Double? = null,
    val locationLon: Double? = null,
)

@Serializable
data class AppItem(val name: String? = null, val packageName: String? = null)

@Serializable
data class StrategyUpsertRequest(
    val blacklistApps: List<AppItem>? = null,
    val whitelistApps: List<AppItem>? = null,
    val autoDnd: Boolean? = null,
    val notifySilence: Boolean? = null
)

@Serializable
data class StrategyDto(
    val id: Long = 0,
    val planId: Long = 0,
    val blacklistApps: List<AppItem>? = null,
    val whitelistApps: List<AppItem>? = null,
    val autoDnd: Boolean? = null,
    val notifySilence: Boolean? = null,
    val version: Long? = null
)

@Serializable
data class ExecutionRecordRequest(
    val planId: Long,
    val planDate: String,
    val status: Int,
    val startedAt: String? = null,
    val endedAt: String? = null,
    val clientId: String
)

@Serializable
data class ViolationRecordRequest(
    val planId: Long,
    val recordAt: String,
    val appName: String? = null,
    val packageName: String? = null,
    val startedAt: String? = null,
    val endedAt: String? = null,
    val durationMs: Long? = null,
    val sourceLevel: String? = null,
    val clientId: String
)

@Serializable
data class UnlockRecordRequest(
    val planId: Long,
    val unlockAt: String,
    val method: String = "backup_password",
    val clientId: String
)

@Serializable
data class ExecutionRecordDto(
    val id: Long = 0,
    val planId: Long = 0,
    val deviceId: Long = 0,
    val planDate: String? = null,
    val status: Int? = null,
    val startedAt: String? = null,
    val endedAt: String? = null,
    val clientId: String? = null
)

@Serializable
data class TodaySummary(
    val date: String? = null,
    val executions: List<ExecutionRecordDto>? = null,
    val violationCount: Int = 0,
    val unlockCount: Int = 0
)

@Serializable
data class DailyStat(val date: String? = null, val completed: Int = 0)

@Serializable
data class ViolationAppStat(
    val packageName: String = "",
    val appName: String? = null,
    val count: Int = 0,
    val totalDurationMs: Long = 0,
    val approxDurationMs: Long = 0,
)

@Serializable
data class PlanExecutionStat(
    val planId: Long = 0,
    val completedCount: Int = 0,
    val earlyEndedCount: Int = 0,
    val actualDurationMs: Long = 0,
)

@Serializable
data class EarlyEnding(
    val at: String? = null,
    val planId: Long = 0,
    val method: String? = null,
)

@Serializable
data class StatsResponse(
    val period: String? = null,
    val continuousDays: Int = 0,
    val completedCount: Int = 0,
    val violationCount: Int = 0,
    val violationDurationMs: Long = 0,
    val violationByApp: List<ViolationAppStat> = emptyList(),
    val planExecution: List<PlanExecutionStat> = emptyList(),
    val earlyEndings: List<EarlyEnding> = emptyList(),
    val legacyViolationCount: Int = 0,
    val unlockCount: Int = 0,
    val daily: List<DailyStat>? = null
)

@Serializable
data class SyncPlanView(
    val id: Long = 0,
    val userId: Long = 0,
    val name: String = "",
    val type: String = "",
    val startTime: String? = null,
    val endTime: String? = null,
    val repeatRule: String? = null,
    val color: String? = null,
    val icon: String? = null,
    val remindAdvanceMin: Int? = null,
    val remindMethods: String? = null,
    val status: Int? = null,
    val version: Long? = null,
    val clientId: String? = null,
    val endedOccurrenceDate: String? = null,
    val statusLog: String? = null,
    val deletedAt: String? = null,
)

@Serializable
data class SyncStrategyView(
    val id: Long = 0,
    val planId: Long = 0,
    val blacklistApps: String? = null,
    val whitelistApps: String? = null,
    val autoDnd: Boolean? = null,
    val notifySilence: Boolean? = null,
    val version: Long? = null
)

@Serializable
data class SyncScheduleView(
    val id: Long = 0, val userId: Long = 0, val title: String = "",
    val startDate: String = "", val startTime: String? = null,
    val endDate: String = "", val endTime: String? = null,
    val allDay: Boolean = false, val location: String? = null, val note: String? = null,
    val remindAdvanceMin: Int? = null, val repeatRule: String? = null,
    val linkedPlanId: Long? = null, val tzId: String? = null,
    val status: Int = 1, val version: Long = 0,
    val clientId: String? = null,
    val locationLat: Double? = null,
    val locationLon: Double? = null,
    val deletedAt: String? = null,
)

@Serializable
data class SyncPullResponse(
    val plans: List<SyncPlanView>? = null,
    val schedules: List<SyncScheduleView>? = null,
    val strategies: List<SyncStrategyView>? = null,
    val recordCounts: Map<String, Int>? = null,
    val planTypes: List<SyncPlanTypeView>? = null,
    val journals: List<SyncJournalView>? = null,
    val userPlugins: List<SyncUserPluginView>? = null,
    val pluginRecords: List<SyncPluginRecordView>? = null,
    val deletedPlans: List<SyncPlanView>? = null,
    val deletedStrategies: List<SyncStrategyView>? = null,
    val deletedSchedules: List<SyncScheduleView>? = null,
)

@Serializable
data class SyncPlanItem(
    val id: Long? = null,
    val baseVersion: Long? = null,
    val name: String = "",
    val type: String = "",
    val startTime: String? = null,
    val endTime: String? = null,
    val repeatRule: String? = null,
    val color: String? = null,
    val icon: String? = null,
    val remindAdvanceMin: Int? = null,
    val remindMethods: String? = null,
    val status: Int? = null,
    val clientId: String? = null,
    val endedOccurrenceDate: String? = null,
    val statusLog: String? = null,
    val operation: String? = null,
)

@Serializable
data class UnlockRecordDto(val id: Long = 0, val planId: Long = 0, val unlockAt: String? = null, val method: String? = null, val clientId: String? = null)

@Serializable
data class RecordHistoryPage(
    val executions: List<ExecutionRecordDto> = emptyList(),
    val unlocks: List<UnlockRecordDto> = emptyList(),
    val executionCursor: Long = 0,
    val unlockCursor: Long = 0,
    val hasMore: Boolean = false,
    val behaviors: List<RhythmBehavior> = emptyList(),
    val behaviorCursor: Long = 0,
)

@Serializable
data class SyncStrategyItem(
    val planId: Long = 0,
    val baseVersion: Long? = null,
    val blacklistApps: String? = null,
    val whitelistApps: String? = null,
    val autoDnd: Boolean? = null,
    val notifySilence: Boolean? = null
)

@Serializable
data class SyncScheduleItem(
    val id: Long? = null, val baseVersion: Long? = null, val title: String,
    val startDate: String, val startTime: String? = null,
    val endDate: String, val endTime: String? = null,
    val allDay: Boolean = false, val location: String? = null, val note: String? = null,
    val remindAdvanceMin: Int? = null, val repeatRule: String? = null,
    val linkedPlanId: Long? = null, val tzId: String? = null, val status: Int = 1,
    val clientId: String? = null,
    val locationLat: Double? = null,
    val locationLon: Double? = null,
    val operation: String? = null,
)

@Serializable
data class SyncPushRequest(
    val plans: List<SyncPlanItem>? = null,
    val strategies: List<SyncStrategyItem>? = null,
    val schedules: List<SyncScheduleItem>? = null,
    val planTypes: List<SyncPlanTypeItem>? = null,
    val journals: List<SyncJournalItem>? = null,
    val userPlugins: List<SyncUserPluginItem>? = null,
    val pluginRecords: List<SyncPluginRecordItem>? = null,
)

@Serializable
data class JournalUpsertRequest(
    val entryDate: String,
    val mood: String? = null,
    val tags: List<String> = emptyList(),
    val content: String,
    val clientId: String? = null,
)

@Serializable
data class JournalDto(
    val id: Long = 0,
    val userId: Long = 0,
    val clientId: String? = null,
    val entryDate: String = "",
    val mood: String? = null,
    val tags: List<String> = emptyList(),
    val content: String = "",
    val status: Int = 1,
    val version: Long = 0,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class SyncJournalView(
    val id: Long = 0,
    val userId: Long = 0,
    val clientId: String? = null,
    val entryDate: String = "",
    val mood: String? = null,
    val tags: List<String> = emptyList(),
    val content: String = "",
    val status: Int = 1,
    val version: Long = 0,
    val deletedAt: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class SyncJournalItem(
    val id: Long? = null,
    val baseVersion: Long? = null,
    val clientId: String? = null,
    val entryDate: String,
    val mood: String? = null,
    val tags: List<String> = emptyList(),
    val content: String,
    val status: Int = 1,
    val operation: String? = null,
)

@Serializable
data class SyncPlanTypeView(val typeKey: String, val userId: Long, val name: String, val color: String, val version: Long = 0, val deleted: Boolean = false)

@Serializable
data class SyncPlanTypeItem(val typeKey: String, val name: String, val color: String, val deleted: Boolean = false, val mutationId: String)

@Serializable
data class SyncItemResult(
    val key: String = "",
    val ok: Boolean = false,
    val code: Int = 0,
    val message: String = "",
    val id: Long? = null,
    val version: Long? = null,
    val clientId: String? = null,
    val status: Int? = null,
)

@Serializable
data class SyncPushResponse(val results: List<SyncItemResult>? = null)

@Serializable
data class SyncUserPluginView(
    val pluginId: String,
    val pluginVersion: String,
    val sourceId: String,
    val enabled: Boolean = true,
    val configJson: String? = null,
    val syncVersion: Long = 0L,
    val deleted: Boolean = false,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class SyncUserPluginItem(
    val pluginId: String,
    val pluginVersion: String,
    val sourceId: String,
    val enabled: Boolean = true,
    val configJson: String? = null,
    val baseVersion: Long? = null,
    val deleted: Boolean = false,
)

@Serializable
data class SyncPluginRecordView(
    val pluginId: String,
    val recordKey: String,
    val payloadJson: String,
    val version: Long = 0L,
    val deleted: Boolean = false,
    val clientId: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class SyncPluginRecordItem(
    val pluginId: String,
    val recordKey: String,
    val payloadJson: String,
    val baseVersion: Long? = null,
    val deleted: Boolean = false,
    val clientId: String? = null,
)

@Serializable
data class PluginCacheSyncRequest(
    val sourceId: String,
    val pluginId: String,
    val catalogUrl: String? = null,
)

@Serializable
data class PluginCacheSyncResponse(
    val sourceId: String = "",
    val pluginId: String = "",
    val version: String = "",
    val sha256: String = "",
    val cached: Boolean = false,
    val downloadUrl: String = "",
)

@Serializable
data class RecycleBinPlanItem(
    val id: Long = 0,
    val name: String = "",
    val type: String = "",
    val startTime: String? = null,
    val endTime: String? = null,
    val version: Long = 0,
    val deletedAt: String? = null,
    val purgeAt: String? = null,
)

@Serializable
data class RecycleBinScheduleItem(
    val id: Long = 0,
    val title: String = "",
    val startDate: String = "",
    val endDate: String = "",
    val version: Long = 0,
    val deletedAt: String? = null,
    val purgeAt: String? = null,
)

@Serializable
data class RecycleBinJournalItem(
    val id: Long = 0,
    val entryDate: String = "",
    val mood: String? = null,
    val content: String = "",
    val version: Long = 0,
    val deletedAt: String? = null,
    val purgeAt: String? = null,
)

@Serializable
data class RecycleBinView(
    val retentionDays: Int = 30,
    val plans: List<RecycleBinPlanItem> = emptyList(),
    val schedules: List<RecycleBinScheduleItem> = emptyList(),
    val journals: List<RecycleBinJournalItem> = emptyList(),
)

@Serializable
data class WizardRenderRequest(
    val topology: String,
    val domain: String? = null,
    val lanHost: String? = null,
    val port: Int? = 8080,
    val externalHttpsPort: Int? = 443,
    val projectName: String? = "oriva",
    val timezone: String? = "Asia/Shanghai",
    val mavenMirrorUrl: String? = null,
)

@Serializable
data class WizardRenderResult(
    val canonicalOrigin: String = "",
    val connectUri: String = "",
    val envSnippet: String = "",
    val caddyfileSnippet: String? = null,
    val nginxSseSnippet: String? = null,
    val posixCommand: String = "",
    val powershellCommand: String = "",
)
