package app.golem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixture: discharge.json of shot 55090 (arrays over 30 entries trimmed to 5). */
class EvidenceSeriesTest {
    private val manifest = DischargeManifest.parse(javaClass.getResource("/fixtures/discharge-55090.json")!!.readText())!!

    private fun series(id: String) = EvidenceSeries.find(manifest.phases(id), manifest.parameters(id))

    @Test fun recordArraysWithATimeKeyAreSeries() {
        val charging = series("infrastructure.capacitor_charging").associateBy { it.id }
        val published = charging.getValue("publishing/samples")
        assertEquals("s", published.timeUnit)
        assertEquals(listOf("source", "bt", "cd"), published.columns.map { it.name })
        assertTrue(published.columns.all { it.unit == "V" && it.samples.size == 5 })

        // Nested inside arrays of objects, with a readable title.
        val response = charging.getValue("executing/no_load_disconnects/1/response/samples")
        assertEquals("Executing · no load disconnects 1 · response samples", response.title)
        assertTrue(!response.isTopLevel)
        // Settling around 320–340 V: the plot fits the data instead of starting at zero.
        assertTrue(!response.includesZero())
        assertTrue(published.includesZero())
        // Step records first, nested ones after.
        assertEquals(
            listOf("executing/samples", "publishing/samples", "executing/no_load_disconnects/1/response/samples", "executing/no_load_disconnects/2/response/samples"),
            series("infrastructure.capacitor_charging").map { it.id },
        )

        // Columns of other units are kept, but the main ones share the commonest unit.
        val executing = charging.getValue("executing/samples")
        assertEquals("V/s", executing.columns.first { it.key == "ramp_v_s" }.unit)
        assertEquals(listOf("decided on", "predicted", "monitor"), executing.mainColumns.map { it.name })
    }

    @Test fun sameScale() {
        val published = series("infrastructure.capacitor_charging").single { it.id == "publishing/samples" }
        assertTrue(EvidenceSeries.sameScale(published.columns)) // three bank voltages
        val preview = series("diagnostics.basic_diagnostics").single { it.id == "collecting/samples" }
        assertTrue(!EvidenceSeries.sameScale(preview.mainColumns)) // 17 V loop voltage vs 0.2 V photodiode
        assertTrue(!EvidenceSeries.sameScale(preview.columns)) // mixed units
    }

    @Test fun signalUnitsNextToTheArrayAreUsed() {
        val preview = series("diagnostics.basic_diagnostics").single { it.id == "collecting/samples" }
        assertEquals("ms", preview.timeUnit)
        assertEquals("A", preview.columns.first { it.key == "plasma_current" }.unit)
        assertEquals("T", preview.columns.first { it.key == "toroidal_field" }.unit)
        assertEquals(SeriesSet.MAX_MAIN, preview.mainColumns.size)
        assertTrue(preview.mainColumns.all { it.unit == "V" })
    }

    @Test fun modulesWithoutSeriesGiveNone() {
        assertTrue(series("infrastructure.triggering").isEmpty())
        assertTrue(series("infrastructure.working_gas").isEmpty())
    }

    @Test fun waveformsAreFoundOnceAndInterpolatedLinearly() {
        // Present in the parameters and again in arming.settings: listed once.
        val waves = series("infrastructure.position_stabilization").filter { it.isWaveform }
        assertEquals(listOf("wave:radial_waveform", "wave:vertical_waveform"), waves.map { it.id })
        val radial = waves.first().columns.single().samples
        // "1000,0;4000,0;15000,0;40000,16;50000,16;65000,0" in µs → ms.
        assertEquals(1f, radial.first().t, 1e-6f)
        assertEquals(65f, radial.last().t, 1e-6f)
        // Halfway up the 15→40 ms ramp: 8.
        val mid = radial.minBy { kotlin.math.abs(it.t - 27.5f) }
        assertEquals(EvidenceSeries.valueAt(listOf(Sample(15f, 0f), Sample(40f, 16f)), mid.t), mid.v, 1e-4f)
        // Every set point is kept exactly, and time never goes back.
        assertTrue(radial.any { it.t == 40f && it.v == 16f })
        assertTrue(radial.zipWithNext().all { (a, b) -> b.t >= a.t })
    }

    @Test fun parseWaveform() {
        assertEquals(listOf(Sample(0f, 0f), Sample(10f, -2.5f)), EvidenceSeries.parseWaveform("0,0; 10,-2.5"))
        assertNull(EvidenceSeries.parseWaveform("0.001000"))
        assertNull(EvidenceSeries.parseWaveform("1,2"))
        assertNull(EvidenceSeries.parseWaveform("5,0;1,1")) // time going back
        assertEquals(3f, EvidenceSeries.valueAt(listOf(Sample(0f, 0f), Sample(10f, 10f)), 3f), 1e-6f)
        assertEquals(10f, EvidenceSeries.valueAt(listOf(Sample(0f, 0f), Sample(10f, 10f)), 99f), 1e-6f)
    }

    @Test fun memorySourceWindows() = kotlinx.coroutines.runBlocking {
        val src = MemorySource(listOf("a"), listOf((0..100).map { Sample(it.toFloat(), it * 2f) }))
        assertEquals(0f, src.tFirst)
        assertEquals(100f, src.tLast)
        assertEquals(11, src.window(10f, 20f).size)
        // 101 rows > 4 × 10: downsampled.
        assertEquals(10, src.window(0f, 100f, n = 10).size)
    }

    @Test fun machineSetup() {
        val setup = MachineSetupReader.read(manifest)
        val byId = setup.items.associateBy { it.moduleId }
        assertEquals("850 V → 804 V held (−5.4 %) · tolerance ±15 %", byId.getValue(MachineSetupReader.BT).headline)
        assertEquals("320 V → 301 V held (−6.1 %) · tolerance ±15 %", byId.getValue(MachineSetupReader.CD).headline)
        assertEquals("H2 · 12.0 mPa → 11.5 mPa before the shot", byId.getValue(MachineSetupReader.GAS).headline)
        // The charger itself isn't part of the setup card.
        assertTrue("infrastructure.capacitor_charging" !in byId)
        assertEquals("radial on, vertical on", byId.getValue(MachineSetupReader.POSITION_STAB).headline)
        assertEquals(
            "Vertical waveform" to "−16 to 0 V over 1–65 ms",
            byId.getValue(MachineSetupReader.POSITION_STAB).details.last(),
        )
        assertEquals(listOf("DAS" to 0.0, "Bt" to 1000.0, "E_CD" to 1200.0), setup.trigger.map { it.name to it.delayUs })
        assertEquals(ModuleStatus.OK, setup.triggerStatus)
    }

    @Test fun machineSetupOfAPreConductorRecordIsEmpty() {
        val empty = DischargeManifest.parse("""{"number": 1, "modules_participating": ["diagnostics.basic_diagnostics"]}""")!!
        assertTrue(MachineSetupReader.read(empty).isEmpty)
    }
}
