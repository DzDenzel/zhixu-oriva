package com.oriva.app.api

import com.oriva.app.api.dto.ApiResponse
import com.oriva.app.api.dto.ApprovalDecisionRequest
import com.oriva.app.api.dto.ApprovalDecisionResult
import com.oriva.app.api.dto.ApprovalPollView
import com.oriva.app.api.dto.AuthResponse
import com.oriva.app.api.dto.BindPublicKeyRequest
import com.oriva.app.api.dto.ClientReleaseView
import com.oriva.app.api.dto.DeviceDto
import com.oriva.app.api.dto.DeviceRegisterRequest
import com.oriva.app.api.dto.ExecutionRecordRequest
import com.oriva.app.api.dto.FallbackSendCodeRequest
import com.oriva.app.api.dto.FallbackSendCodeResult
import com.oriva.app.api.dto.FallbackVerifyRequest
import com.oriva.app.api.dto.InstanceIdentityResponse
import com.oriva.app.api.dto.JournalDto
import com.oriva.app.api.dto.JournalUpsertRequest
import com.oriva.app.api.dto.LoginChallengeRequest
import com.oriva.app.api.dto.LoginChallengeResponse
import com.oriva.app.api.dto.LoginRequest
import com.oriva.app.api.dto.MeResponse
import com.oriva.app.api.dto.MergeRequest
import com.oriva.app.api.dto.PendingApprovalView
import com.oriva.app.api.dto.PlanDto
import com.oriva.app.api.dto.PlanUpsertRequest
import com.oriva.app.api.dto.PluginCacheSyncRequest
import com.oriva.app.api.dto.PluginCacheSyncResponse
import com.oriva.app.api.dto.RecycleBinView
import com.oriva.app.api.dto.RelocationProofRequest
import com.oriva.app.api.dto.RelocationProofResponse
import com.oriva.app.api.dto.ScheduleDto
import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.RegisterRequest
import com.oriva.app.api.dto.SendCodeRequest
import com.oriva.app.api.dto.StatsResponse
import com.oriva.app.api.dto.StrategyDto
import com.oriva.app.api.dto.StrategyUpsertRequest
import com.oriva.app.api.dto.SyncPullResponse
import com.oriva.app.api.dto.SyncPushRequest
import com.oriva.app.api.dto.SyncPushResponse
import com.oriva.app.api.dto.TodaySummary
import com.oriva.app.api.dto.UnlockRecordRequest
import com.oriva.app.api.dto.ViolationRecordRequest
import com.oriva.app.api.dto.WizardRenderRequest
import com.oriva.app.api.dto.WizardRenderResult
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import okhttp3.ResponseBody

/**
 * REST 客户端契约（对应 04-技术实现/接口设计.md，开发期用 mock）。
 */
interface OrivaApi {

    @POST("auth/device")
    suspend fun deviceRegister(@Body req: DeviceRegisterRequest): ApiResponse<AuthResponse>

    @POST("auth/code/send")
    suspend fun sendCode(@Body req: SendCodeRequest): ApiResponse<Unit>

    @POST("auth/register")
    suspend fun register(@Body req: RegisterRequest): ApiResponse<AuthResponse>

    @POST("auth/login")
    suspend fun login(@Body req: LoginRequest): ApiResponse<AuthResponse>

    @POST("auth/merge")
    suspend fun merge(@Body req: MergeRequest): ApiResponse<Map<String, Long>>

    @GET("devices")
    suspend fun devices(): ApiResponse<List<DeviceDto>>

    @GET("me")
    suspend fun me(): ApiResponse<MeResponse>

    @PUT("devices/{id}/primary")
    suspend fun setPrimaryDevice(@Path("id") id: Long): ApiResponse<Unit>

    @DELETE("devices/{id}")
    suspend fun unbindDevice(@Path("id") id: Long): ApiResponse<Unit>

    @GET("plans")
    suspend fun plans(): ApiResponse<List<PlanDto>>

    @POST("plans")
    suspend fun createPlan(@Body req: PlanUpsertRequest): ApiResponse<PlanDto>

    @PUT("plans/{id}")
    suspend fun updatePlan(
        @Path("id") id: Long,
        @Query("baseVersion") baseVersion: Long,
        @Body req: PlanUpsertRequest
    ): ApiResponse<PlanDto>

    @DELETE("plans/{id}")
    suspend fun deletePlan(@Path("id") id: Long, @Query("baseVersion") baseVersion: Long? = null): ApiResponse<Unit>

    @POST("plans/{id}/pause")
    suspend fun pausePlan(@Path("id") id: Long): ApiResponse<PlanDto>

    @GET("schedules") suspend fun schedules(): ApiResponse<List<ScheduleDto>>
    @POST("schedules") suspend fun createSchedule(@Body req: ScheduleUpsertRequest): ApiResponse<ScheduleDto>
    @PUT("schedules/{id}") suspend fun updateSchedule(@Path("id") id: Long,@Query("baseVersion") baseVersion: Long,@Body req: ScheduleUpsertRequest): ApiResponse<ScheduleDto>
    @DELETE("schedules/{id}") suspend fun deleteSchedule(@Path("id") id: Long, @Query("baseVersion") baseVersion: Long? = null): ApiResponse<Unit>

    @GET("plans/{id}/strategy")
    suspend fun strategy(@Path("id") planId: Long): ApiResponse<StrategyDto>

    @PUT("plans/{id}/strategy")
    suspend fun upsertStrategy(
        @Path("id") planId: Long,
        @Query("baseVersion") baseVersion: Long?,
        @Body req: StrategyUpsertRequest
    ): ApiResponse<StrategyDto>

    @GET("records/today")
    suspend fun today(@Query("tz") tz: String = java.util.TimeZone.getDefault().id): ApiResponse<TodaySummary>

    @GET("records/stats")
    @Deprecated("Use rhythm() for REQ-042 statistics")
    suspend fun stats(@Query("period") period: String = "week"): ApiResponse<StatsResponse>

    @GET("stats/rhythm")
    suspend fun rhythm(
        @Query("days") days: Int = 62,
        @Query("tz") timeZone: String = java.util.TimeZone.getDefault().id,
    ): ApiResponse<com.oriva.app.api.dto.RhythmSummary>

    @GET("records/history")
    suspend fun recordHistory(@Query("executionAfterId") executionAfterId: Long, @Query("unlockAfterId") unlockAfterId: Long,
        @Query("limit") limit: Int = 200, @Query("behaviorAfterId") behaviorAfterId: Long = 0): ApiResponse<com.oriva.app.api.dto.RecordHistoryPage>

    @GET("records/export")
    suspend fun exportRecords(@Query("format") format: String): ResponseBody

    @GET("plans/export")
    suspend fun exportPlans(): ResponseBody

    @POST("records/execution")
    suspend fun reportExecution(@Body req: ExecutionRecordRequest): ApiResponse<Unit>

    @POST("records/violation")
    suspend fun reportViolation(@Body req: ViolationRecordRequest): ApiResponse<Unit>

    @POST("records/unlock")
    suspend fun reportUnlock(@Body req: UnlockRecordRequest): ApiResponse<Unit>

    @GET("sync/pull")
    suspend fun syncPull(): ApiResponse<SyncPullResponse>

    @POST("sync/push")
    suspend fun syncPush(@Body req: SyncPushRequest): ApiResponse<SyncPushResponse>

    @GET("journals")
    suspend fun journals(
        @Query("from") from: String? = null,
        @Query("to") to: String? = null,
        @Query("mood") mood: String? = null,
    ): ApiResponse<List<JournalDto>>

    @POST("journals")
    suspend fun createJournal(@Body req: JournalUpsertRequest): ApiResponse<JournalDto>

    @PUT("journals/{id}")
    suspend fun updateJournal(
        @Path("id") id: Long,
        @Query("baseVersion") baseVersion: Long,
        @Body req: JournalUpsertRequest,
    ): ApiResponse<JournalDto>

    @DELETE("journals/{id}")
    suspend fun deleteJournal(
        @Path("id") id: Long,
        @Query("baseVersion") baseVersion: Long? = null,
    ): ApiResponse<Unit>

    @GET("journals/export")
    suspend fun exportJournals(@Query("format") format: String = "markdown"): ResponseBody

    @POST("plugins/cache/sync")
    suspend fun cachePlugin(@Body req: PluginCacheSyncRequest): ApiResponse<PluginCacheSyncResponse>

    @GET("instance/identity")
    suspend fun instanceIdentity(@Query("nonce") nonce: String? = null): ApiResponse<InstanceIdentityResponse>

    @POST("instance/relocation-proof")
    suspend fun issueRelocationProof(@Body req: RelocationProofRequest): ApiResponse<RelocationProofResponse>

    @GET("client/release")
    suspend fun clientRelease(
        @Query("platform") platform: String? = null,
        @Query("clientVersion") clientVersion: String? = null,
        @Query("versionCode") versionCode: Int? = null,
    ): ApiResponse<ClientReleaseView>

    @POST("auth/login/challenge")
    suspend fun loginChallenge(@Body req: LoginChallengeRequest): ApiResponse<LoginChallengeResponse>

    @POST("devices/current/public-key")
    suspend fun bindCurrentDevicePublicKey(@Body req: BindPublicKeyRequest): ApiResponse<Unit>

    @GET("auth/approvals/pending")
    suspend fun pendingApprovals(): ApiResponse<List<PendingApprovalView>>

    @POST("auth/approvals/{requestId}/decision")
    suspend fun submitApprovalDecision(
        @Path("requestId") requestId: String,
        @Body req: ApprovalDecisionRequest,
    ): ApiResponse<ApprovalDecisionResult>

    @GET("auth/approvals/{requestId}")
    suspend fun pollApproval(
        @Path("requestId") requestId: String,
        @Header("Authorization") authorization: String,
    ): ApiResponse<ApprovalPollView>

    @POST("auth/approvals/{requestId}/fallback/send-code")
    suspend fun sendApprovalFallbackCode(
        @Path("requestId") requestId: String,
        @Body req: FallbackSendCodeRequest,
        @Header("Authorization") authorization: String,
    ): ApiResponse<FallbackSendCodeResult>

    @POST("auth/approvals/{requestId}/fallback/verify")
    suspend fun verifyApprovalFallbackCode(
        @Path("requestId") requestId: String,
        @Body req: FallbackVerifyRequest,
        @Header("Authorization") authorization: String,
    ): ApiResponse<ApprovalDecisionResult>

    @POST("auth/approvals/{requestId}/claim")
    suspend fun claimApproval(
        @Path("requestId") requestId: String,
        @Body req: Map<String, String> = emptyMap(),
        @Header("Authorization") authorization: String,
    ): ApiResponse<AuthResponse>

    @GET("recycle-bin")
    suspend fun recycleBin(): ApiResponse<RecycleBinView>

    @POST("recycle-bin/{kind}/{id}/restore")
    suspend fun restoreRecycleBinItem(
        @Path("kind") kind: String,
        @Path("id") id: Long,
        @Query("baseVersion") baseVersion: Long? = null,
    ): ApiResponse<kotlinx.serialization.json.JsonElement>

    @DELETE("recycle-bin/{kind}/{id}")
    suspend fun purgeRecycleBinItem(
        @Path("kind") kind: String,
        @Path("id") id: Long,
        @Query("baseVersion") baseVersion: Long? = null,
    ): ApiResponse<Unit>

    @DELETE("recycle-bin")
    suspend fun emptyRecycleBin(): ApiResponse<Map<String, Int>>

    @POST("deployment/wizard/render")
    suspend fun renderDeploymentWizard(@Body req: WizardRenderRequest): ApiResponse<WizardRenderResult>
}
