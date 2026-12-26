package com.dasong.rokidbus.plugin.xiaomi

import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The queue contract: one command the wearer confirmed.
 * See docs/agent-contract.md for the fields.
 */
internal object QueueCommand {
    const val DEVICE_ID = "my-rokid-phone"
    const val SOURCE = "rokid-xiaomi-plugin"

    /** Taiwan time, no DST, so the offset is fixed at +08:00. */
    val OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun build(
        text: String,
        now: Instant,
        pluginVersion: String,
        id: UUID = UUID.randomUUID(),
    ): JSONObject = JSONObject()
        .put("id", id.toString())
        .put("device_id", DEVICE_ID)
        .put("text", text)
        .put("created_at", createdAt(now))
        .put("source", SOURCE)
        .put("plugin_version", pluginVersion)

    /** ISO-8601 with an explicit +08:00 offset, whole seconds: 2026-12-20T11:43:30+08:00. */
    fun createdAt(now: Instant): String =
        OffsetDateTime.ofInstant(now, OFFSET).truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /** HH:MM:SS in +08:00, for "已送出 HH:MM:SS". */
    fun clock(now: Instant): String = OffsetDateTime.ofInstant(now, OFFSET).format(CLOCK)

    /** The HH:MM:SS part of a stored created_at, or null when it does not parse. */
    fun clockOf(createdAt: String): String? = runCatching {
        OffsetDateTime.parse(createdAt).withOffsetSameInstant(OFFSET).format(CLOCK)
    }.getOrNull()
}
