package com.juan.habitos.data.remote

import com.google.gson.annotations.SerializedName
import com.juan.habitos.domain.model.AdultWeeklyDeclaration
import com.juan.habitos.domain.model.WeeklyDeclarationData
import com.juan.habitos.domain.model.WeeklyDeclarationDevice
import com.juan.habitos.domain.model.WeeklyDeclarationDraft
import com.juan.habitos.domain.repository.AdultWeeklyDeclarationRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class WeeklyDeclarationRequest(
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("time_zone") val timeZone: String,
    @SerializedName("effective_from") val effectiveFrom: String,
    @SerializedName("effective_to") val effectiveTo: String?,
    @SerializedName("assignment_verified") val assignmentVerified: Boolean,
    @SerializedName("shared_phone") val sharedPhone: Boolean,
    @SerializedName("context_declared") val contextDeclared: Boolean,
)

data class WeeklyDeclarationDto(
    val id: String,
    @SerializedName("profile_id") val profileId: String,
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("created_by_adult_id") val createdByAdultId: String,
    val revision: Int,
    @SerializedName("time_zone") val timeZone: String?,
    @SerializedName("effective_from") val effectiveFrom: String,
    @SerializedName("effective_to") val effectiveTo: String?,
    @SerializedName("assignment_verified") val assignmentVerified: Boolean,
    @SerializedName("shared_phone") val sharedPhone: Boolean,
    @SerializedName("context_declared") val contextDeclared: Boolean,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("revoked_at") val revokedAt: String?,
    @SerializedName("revoked_effective_date") val revokedEffectiveDate: String?,
    @SerializedName("revoked_by_adult_id") val revokedByAdultId: String?,
)

class RemoteAdultWeeklyDeclarationRepository(
    private val api: HabitsApi,
    private val authorization: RequestAuthorization,
    private val clock: Clock = Clock.systemUTC(),
    private val usageLookbackDays: Long = 90,
) : AdultWeeklyDeclarationRepository {
    init {
        require(authorization.principal == RequestPrincipal.ADULT) {
            "Weekly declarations require Adult authorization"
        }
        require(usageLookbackDays > 0) { "usageLookbackDays must be positive" }
    }

    override suspend fun load(profileId: String): WeeklyDeclarationData {
        require(profileId.isNotBlank()) { "profileId is required" }
        val declarations = authorization.execute { api.getWeeklyDeclarations(profileId, it) }
            .map { it.toDomain(profileId) }
        val devices = authorization.execute { api.getProfileDevices(profileId, it) }
            .onEach { require(it.profileId == profileId) { "Backend returned a device from another profile" } }
            .filter(DeviceDto::active)
        val utcToday = LocalDate.now(clock.withZone(ZoneId.of("UTC")))
        val usage = authorization.execute {
            api.getUsageRange(
                profileId,
                it,
                utcToday.minusDays(usageLookbackDays).toString(),
                utcToday.plusDays(1).toString(),
            )
        }
        val latestSources = usage.asSequence()
            .flatMap { it.sources.asSequence() }
            .filter { source -> devices.any { it.id == source.deviceId } }
            .mapNotNull { source ->
                val capturedAt = source.capturedAt.toInstantOrNull() ?: return@mapNotNull null
                val zone = source.timezone.takeIf(::isIanaTimeZone) ?: return@mapNotNull null
                Triple(source.deviceId, zone, capturedAt)
            }
            .groupBy(Triple<String, String, Instant>::first)
            .mapValues { (_, values) -> values.maxBy(Triple<String, String, Instant>::third) }
        return WeeklyDeclarationData(
            declarations = declarations.sortedByDescending(AdultWeeklyDeclaration::revision),
            devices = devices.map { device ->
                val source = latestSources[device.id]
                // Adult F12 summaries omit device_id and time_zone. Keep the zone strictly tied
                // to this device's latest /usage source and report that F12 cannot be cross-checked.
                WeeklyDeclarationDevice(device.id, device.platform, source?.second, source?.third, f12TimeZoneVerified = false)
            },
        )
    }

    override suspend fun create(profileId: String, draft: WeeklyDeclarationDraft): AdultWeeklyDeclaration {
        require(profileId.isNotBlank() && draft.deviceId.isNotBlank())
        require(isIanaTimeZone(draft.timeZone)) { "timeZone must be IANA" }
        require(draft.effectiveTo == null) { "Open declaration must not define effectiveTo" }
        val localToday = LocalDate.now(clock.withZone(ZoneId.of(draft.timeZone)))
        require(!draft.effectiveFrom.isBefore(localToday)) { "Weekly declaration cannot be retroactive" }
        val request = WeeklyDeclarationRequest(
            draft.deviceId,
            draft.timeZone,
            draft.effectiveFrom.toString(),
            null,
            draft.assignmentVerified,
            draft.sharedPhone,
            draft.contextDeclared,
        )
        return authorization.execute { api.createWeeklyDeclaration(profileId, it, request) }.toDomain(profileId)
    }

    override suspend fun revoke(profileId: String, declarationId: String): AdultWeeklyDeclaration {
        require(profileId.isNotBlank() && declarationId.isNotBlank())
        return authorization.execute { api.revokeWeeklyDeclaration(profileId, declarationId, it) }.toDomain(profileId)
    }
}

private fun WeeklyDeclarationDto.toDomain(expectedProfileId: String): AdultWeeklyDeclaration {
    require(profileId == expectedProfileId) { "Backend returned a declaration from another profile" }
    require(revision > 0 && id.isNotBlank() && deviceId.isNotBlank())
    timeZone?.let { require(isIanaTimeZone(it)) { "Backend returned an invalid declaration timezone" } }
    val from = effectiveFrom.toLocalDate("effective_from")
    val to = effectiveTo?.toLocalDate("effective_to")
    require(to == null || !to.isBefore(from)) { "Invalid declaration period" }
    return AdultWeeklyDeclaration(
        id = id,
        profileId = profileId,
        deviceId = deviceId,
        revision = revision,
        timeZone = timeZone,
        effectiveFrom = from,
        effectiveTo = to,
        assignmentVerified = assignmentVerified,
        sharedPhone = sharedPhone,
        contextDeclared = contextDeclared,
        createdAt = requireNotNull(createdAt.toInstantOrNull()) { "Invalid declaration created_at" },
        revokedAt = revokedAt?.let { requireNotNull(it.toInstantOrNull()) { "Invalid declaration revoked_at" } },
        revokedEffectiveDate = revokedEffectiveDate?.toLocalDate("revoked_effective_date"),
    )
}

private fun String.toLocalDate(field: String): LocalDate =
    runCatching { LocalDate.parse(this) }.getOrElse { throw IllegalArgumentException("Invalid $field") }

private fun String.toInstantOrNull(): Instant? = runCatching { Instant.parse(this) }.getOrNull()

internal fun isIanaTimeZone(value: String): Boolean = value.isNotBlank() && runCatching {
    ZoneId.of(value).id == value
}.getOrDefault(false)
