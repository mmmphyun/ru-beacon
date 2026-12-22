package com.rubeacon.bot

import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.serialization.RuBeaconJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class DiscordEventNormalizerTest {

    @Test
    fun `normalizeCommand should create valid EventEnvelope conforming to contract`() {
        val tenantId = "tenant_123456"
        val userId = "user_987654321"
        val commandName = "verify"
        val options = mapOf("code" to "998877")
        val interactionId = "inter_555"

        val envelope = DiscordEventNormalizer.normalizeCommand(
            tenantId = tenantId,
            userId = userId,
            commandName = commandName,
            options = options,
            interactionId = interactionId
        )

        assertEquals("discord.command.executed", envelope.eventType)
        assertEquals("discord", envelope.source)
        assertEquals(tenantId, envelope.tenantId)
        assertEquals(userId, envelope.actor?.id)
        assertEquals("discord_user", envelope.actor?.type)
        assertEquals("$tenantId:discord:interaction:$interactionId", envelope.idempotencyKey)
        assertEquals("corr_discord_$interactionId", envelope.correlationId)
        assertEquals("verify", envelope.payload["command"]?.jsonPrimitive?.content)
        assertEquals("998877", envelope.payload["code"]?.jsonPrimitive?.content)

        val json = RuBeaconJson.default.encodeToString(envelope)
        val decoded = RuBeaconJson.default.decodeFromString<EventEnvelope>(json)
        assertEquals(envelope.eventId, decoded.eventId)
    }

    @Test
    fun `normalizeButton should produce discord button clicked event`() {
        val tenantId = "tenant_123456"
        val envelope = DiscordEventNormalizer.normalizeButton(
            tenantId = tenantId,
            userId = "user_987654321",
            customId = "attend_claim_btn",
            messageId = "msg_888",
            interactionId = "inter_999"
        )

        assertEquals("discord.button.clicked", envelope.eventType)
        assertEquals("attend_claim_btn", envelope.payload["custom_id"]?.jsonPrimitive?.content)
        assertEquals("msg_888", envelope.payload["message_id"]?.jsonPrimitive?.content)
        assertEquals("$tenantId:discord:interaction:inter_999", envelope.idempotencyKey)
    }

    @Test
    fun `normalizeModal should produce custom_id inputs map and scoped idempotencyKey`() {
        val tenantId = "tenant_123456"
        val envelope = DiscordEventNormalizer.normalizeModal(
            tenantId = tenantId,
            userId = "user_987654321",
            modalId = "modal_verify_submit",
            values = mapOf("verification_code" to "123456"),
            interactionId = "inter_modal_111"
        )

        assertEquals("discord.modal.submitted", envelope.eventType)
        assertEquals("modal_verify_submit", envelope.payload["custom_id"]?.jsonPrimitive?.content)
        assertEquals("modal_verify_submit", envelope.payload["modal_id"]?.jsonPrimitive?.content)
        assertEquals("123456", envelope.payload["inputs"]?.jsonObject?.get("verification_code")?.jsonPrimitive?.content)
        assertEquals("123456", envelope.payload["verification_code"]?.jsonPrimitive?.content)
        assertEquals("$tenantId:discord:interaction:inter_modal_111", envelope.idempotencyKey)
    }
}
