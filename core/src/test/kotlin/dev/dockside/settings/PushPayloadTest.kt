package dev.dockside.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PushPayloadTest {
    @Test
    fun testIosPayloadCarriesTheDataTwice() {
        val data = Json.parseToJsonElement("""{"orderId": "42", "n": 3}""").jsonObject
        val payload = PushService.iosPayload("Order shipped #42", "On its way.", data)
        assertEquals(
            """{"aps":{"alert":{"title":"Order shipped #42","body":"On its way."},"sound":"default"},"body":{"orderId":"42","n":3},"orderId":"42","n":3}""",
            payload.toString(),
        )
    }
}
