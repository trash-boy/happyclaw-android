package io.happyclaw.kit

import kotlinx.serialization.json.*
import io.happyclaw.kit.HappyClawApiClient.Companion.enc

/** REST fields verified against server AutomationCreateSchema / AutomationPatchSchema. */
suspend fun HappyClawApiClient.saveWorkflowAutomation(item: AutomationItem, create: Boolean): AutomationItem {
    val fields = obj("name" to item.name, "prompt" to item.prompt, "silentWhenIdle" to item.silentWhenIdle).toMutableMap()
    fields["schedule"] = HappyClawJson.encodeToJsonElement(AutomationSchedule.serializer(), requireNotNull(item.schedule))
    if (create) {
        fields["workspaceJid"] = JsonPrimitive(requireNotNull(item.workspaceJid))
        fields["sessionMode"] = JsonPrimitive("fresh")
    } else fields["expectedRevision"] = JsonPrimitive(requireNotNull(item.revision))
    return decode(request(if (create) "POST" else "PATCH", "/api/automations" + if (create) "" else "/${enc(item.id)}", body = JsonObject(fields)).getValue("automation"))
}

suspend fun HappyClawApiClient.deleteWorkflowAutomation(id: String) {
    request("DELETE", "/api/automations/${enc(id)}", mapOf("sessions" to "keep"))
}
