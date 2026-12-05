package com.usesense.sdk.flows

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.usesense.sdk.flows.AddressCaptureState.Stage

/**
 * The address step screen by screen, against fake reference reads: which
 * screens a step shows, what each read asks for, what is submitted, and
 * where a server error sends the person back to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddressCaptureControllerTest {

    private val profileNg = JSONObject(
        """{"country":"NG","profile":{"country":"NG","levels":[
            {"level":1,"label":"State","input":"picked"},{"level":2,"label":"LGA","input":"picked"},{"level":3,"label":"Area","input":"typed"}],
            "fields":["street","number","area","landmark","directions"],"postcode":null,"sanity_rules":{},"attributions":[]}}""",
    )
    private val states = JSONObject("""{"regions":[{"id":"NG-LA","name":"Lagos","level":1,"parent":null,"has_children":true},{"id":"NG-OY","name":"Oyo","level":1,"parent":null,"has_children":true}]}""")
    private val lgas = JSONObject("""{"regions":[{"id":"NG-LA-ikeja","name":"Ikeja","level":2,"parent":"NG-LA","has_children":false}]}""")

    private class Harness(val controller: AddressCaptureController, val reads: MutableList<String>, val submitted: MutableList<JSONObject>, val consents: IntArray)

    private fun TestScope.harness(
        config: AddressCaptureConfig,
        asksHereNow: Boolean = false,
        regionSearch: JSONObject? = null,
        failProfile: Throwable? = null,
    ): Harness {
        val reads = mutableListOf<String>()
        val submitted = mutableListOf<JSONObject>()
        val consents = intArrayOf(0)
        val state = AddressCaptureState(config, asksHereNow, deviceCountry = "NG")
        val c = AddressCaptureController(
            state = state,
            scope = this,
            readProfile = { reads += "profile:$it"; failProfile?.let { e -> throw e }; profileNg },
            readRegions = { country, parent, q ->
                reads += "regions:$country:$parent:$q"
                when {
                    q != null -> regionSearch ?: JSONObject("""{"regions":[]}""")
                    parent == null -> states
                    else -> lgas
                }
            },
            recordConsent = { consents[0]++ },
            submit = { submitted += it },
            io = { it() },
            sdkVersion = "4.16.1",
        )
        return Harness(c, reads, submitted, consents)
    }

    @Test
    fun `the screens a step shows follow its config`() {
        fun stages(config: AddressCaptureConfig, hereNow: Boolean = false, placeType: String? = null) =
            AddressCaptureState(config, hereNow).apply { placeType?.let { this.placeType = it } }.stages()
        assertEquals(
            listOf(Stage.INTRO, Stage.REGIONS, Stage.TYPED, Stage.CONFIRM),
            stages(AddressCaptureConfig(placeType = "home", countries = listOf("NG"))),
        )
        assertEquals(
            listOf(Stage.INTRO, Stage.BASICS, Stage.REGIONS, Stage.TYPED, Stage.HOURS, Stage.HERE_NOW, Stage.CONFIRM),
            stages(AddressCaptureConfig(placeType = "ask"), hereNow = true, placeType = "both"),
        )
        assertEquals(
            listOf(Stage.INTRO, Stage.REGIONS, Stage.TYPED, Stage.HOURS, Stage.CONFIRM),
            stages(AddressCaptureConfig(placeType = "shop", countries = listOf("KE"))),
        )
    }

    @Test
    fun `a full typed capture reads the profile and each level under its parent, then submits the server's payload`() = runTest {
        val h = harness(AddressCaptureConfig(placeType = "ask", countries = listOf("NG")), asksHereNow = true)
        val c = h.controller
        val s = c.state

        c.next() // intro
        advanceUntilIdle()
        assertEquals("the address.claim grant is recorded once", 1, h.consents[0])
        assertEquals(Stage.BASICS, s.stage)

        c.next()
        assertEquals("Say whether this is where you live, where you trade, or both.", s.errors["place_type"])
        s.placeType = "home"
        c.next()
        advanceUntilIdle()
        assertEquals(Stage.REGIONS, s.stage)
        assertEquals(listOf("profile:NG", "regions:NG:null:null"), h.reads)

        c.next()
        assertEquals("Pick all 2 regions from the lists.", s.errors["region_ids"])
        c.pick(0, RegionOption.decodeList(states)[0])
        advanceUntilIdle()
        assertEquals("regions:NG:NG-LA:null", h.reads.last())
        c.pick(1, RegionOption.decodeList(lgas)[0])
        c.next()
        assertEquals(Stage.TYPED, s.stage)

        s.typed["street"] = "Allen Avenue"
        s.typed["directions"] = "short"
        c.next()
        assertTrue(s.errors.containsKey("directions"))
        s.typed["directions"] = "Blue gate after the pharmacy"
        c.next()
        assertEquals(Stage.HERE_NOW, s.stage)
        s.hereNow = true
        c.next()
        assertEquals(Stage.CONFIRM, s.stage)
        c.next()

        val inputs = h.submitted.single()
        assertEquals("NG", inputs.getString("country"))
        assertEquals("NG-LA", inputs.getJSONArray("region_ids").getString(0))
        assertEquals("NG-LA-ikeja", inputs.getJSONArray("region_ids").getString(1))
        assertEquals("home", inputs.getString("place_type"))
        assertEquals(true, inputs.getBoolean("here_now"))
        assertTrue(s.isBusy)
        // A second tap while it is sending sends nothing more.
        c.next()
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `picking a different state clears the LGA picked under the old one`() = runTest {
        val h = harness(AddressCaptureConfig(placeType = "home", countries = listOf("NG")))
        val c = h.controller
        c.next()
        advanceUntilIdle()
        val (lagos, oyo) = RegionOption.decodeList(states)
        c.pick(0, lagos)
        advanceUntilIdle()
        c.pick(1, RegionOption.decodeList(lgas)[0])
        c.pick(0, oyo)
        assertNull(c.state.picks[1])
        assertEquals(listOf("NG-OY"), c.state.regionIds)
    }

    @Test
    fun `a name that is not on the list is searched on the server, which knows the aliases`() = runTest {
        val alias = JSONObject("""{"regions":[{"id":"NG-LA-eti-osa","name":"Eti-Osa","level":2,"parent":"NG-LA","has_children":false}]}""")
        val h = harness(AddressCaptureConfig(placeType = "home", countries = listOf("NG")), regionSearch = alias)
        val c = h.controller
        c.next()
        advanceUntilIdle()
        c.pick(0, RegionOption.decodeList(states)[0])
        advanceUntilIdle()
        c.openPicker(1)
        c.query(1, "Ik")
        advanceUntilIdle()
        assertTrue("a local match asks nothing", h.reads.none { it.endsWith(":Ik") })
        c.query(1, "Victoria Island")
        advanceUntilIdle()
        assertEquals("regions:NG:NG-LA:Victoria Island", h.reads.last())
        assertEquals(listOf("NG-LA-ikeja", "NG-LA-eti-osa"), c.state.options[1]!!.map { it.id })
    }

    @Test
    fun `region data that is not available yet says so and offers a retry`() = runTest {
        val h = harness(
            AddressCaptureConfig(placeType = "home", countries = listOf("NG")),
            failProfile = FlowError(FlowError.Code.PROVIDER_UNAVAILABLE, "x", "region_data_unavailable"),
        )
        h.controller.next()
        advanceUntilIdle()
        assertEquals(
            "The list of regions for this country is not available yet. Please try again later.",
            h.controller.state.loadError,
        )
    }

    @Test
    fun `a server error goes back to the screen of its field, and one no screen shows stays on confirm`() {
        val s = AddressCaptureState(AddressCaptureConfig(placeType = "ask"), asksHereNow = false)
        s.placeType = "shop"
        s.stage = Stage.CONFIRM
        s.isBusy = true
        s.applyServerErrors(mapOf("opening_hours" to "Too few hours", "directions" to "Too short"), "Invalid input")
        assertEquals(Stage.TYPED, s.stage)
        assertEquals("Too short", s.errors["directions"])
        assertNull(s.notice)
        assertEquals(false, s.isBusy)

        s.applyServerErrors(mapOf("pin" to "The pin is not a usable point."), "Invalid input")
        assertEquals(Stage.CONFIRM, s.stage)
        assertEquals("The pin is not a usable point.", s.notice)

        s.applyServerErrors(emptyMap(), "Something was wrong")
        assertEquals("Something was wrong", s.notice)
    }
}
