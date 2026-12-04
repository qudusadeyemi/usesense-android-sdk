package com.usesense.sdk.flows

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A document capture whose type was already chosen (server proof of address
 * sends `documentType`) decodes as a one-type list: the primer's title, and
 * never a one-item picker. No em dashes anywhere in this repository.
 */
class DocumentActionDecodeTest {
    private fun decode(json: String) = PendingAction.decode(JSONObject(json)) as PendingAction.CaptureDocument

    @Test
    fun `documentType becomes the one type`() {
        val a = decode("""{"kind":"capture","capture":"document","documentCategory":"proof_of_address","documentType":"Bank statement"}""")
        assertEquals(listOf("Bank statement"), a.documentTypes)
        assertEquals("proof_of_address", a.category)
    }

    @Test
    fun `a list still wins, and nothing means no types`() {
        assertEquals(listOf("Passport", "Driving licence"), decode("""{"kind":"capture","capture":"document","documentTypes":["Passport","Driving licence"],"documentType":"Ignored"}""").documentTypes)
        assertEquals(emptyList<String>(), decode("""{"kind":"capture","capture":"document"}""").documentTypes)
    }
}
