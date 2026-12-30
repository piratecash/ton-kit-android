package io.horizontalsystems.tonkit.api

import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.core.fakeHttpClient
import io.horizontalsystems.tonkit.models.Action
import io.horizontalsystems.tonkit.models.Network
import io.tonapi.infrastructure.ClientException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.URLDecoder

class TonApiEventTest {
    private val owner = "0:" + "11".repeat(32)
    private val friend = "0:" + "22".repeat(32)
    private val requestedPaths = mutableListOf<String>()

    @Test
    fun getEvent_knownEvent_requestsItByAccountAndReturnsIt() = runBlocking {
        val event = api(200, eventJson()).getEvent(Address.parse(owner), "event-1")

        assertEquals("/v2/accounts/$owner/events/event-1", URLDecoder.decode(requestedPaths.single(), "UTF-8"))
        assertEquals("event-1", event.id)
        assertEquals(42L, event.lt)
        assertEquals(Action.Type.TonTransfer, event.actions.single().type)
        assertEquals("memo", event.actions.single().tonTransfer?.comment)
    }

    @Test
    fun getEvent_messageHashInAnswer_isKept() = runBlocking {
        val event = api(200, eventJson(""","ext_msg_hash":"abcd"""")).getEvent(Address.parse(owner), "event-1")

        assertEquals("abcd", event.extMsgHash)
    }

    @Test
    fun getEvent_noMessageHashInAnswer_isNull() = runBlocking {
        assertNull(api(200, eventJson()).getEvent(Address.parse(owner), "event-1").extMsgHash)
    }

    @Test
    fun getEvent_unknownEvent_throws() {
        assertThrows(ClientException::class.java) {
            runBlocking { api(404, """{"error":"entity not found"}""").getEvent(Address.parse(owner), "event-1") }
        }
    }

    private fun api(code: Int, json: String) = TonApi(
        Network.MainNet,
        fakeHttpClient { request ->
            requestedPaths += request.url.encodedPath
            code to json
        },
    )

    private fun eventJson(extra: String = ""): String {
        val transfer = """{"sender":${account(friend)},"recipient":${account(owner)},"amount":5,"comment":"memo"}"""
        val action = """{"type":"TonTransfer","status":"ok","TonTransfer":$transfer,"base_transactions":[],""" +
            """"simple_preview":{"name":"n","description":"d","accounts":[]}}"""
        return """{"event_id":"event-1","account":${account(owner)},"timestamp":7,"actions":[$action],""" +
            """"is_scam":false,"lt":42,"in_progress":false,"extra":0$extra}"""
    }

    private fun account(address: String) = """{"address":"$address","is_scam":false,"is_wallet":true}"""
}
