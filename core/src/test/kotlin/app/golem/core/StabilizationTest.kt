package app.golem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixtures: discharge.json of 55090 (current + position stabilization), 54976 (real-time PID with
 * a 4 kA setpoint) and 54984 (real-time PID, feed-forward only). Other modules' arrays are
 * trimmed; the PID previews keep every 5th point.
 */
class StabilizationTest {
    private fun manifest(n: Int) = DischargeManifest.parse(javaClass.getResource("/fixtures/discharge-$n.json")!!.readText())!!

    @Test fun currentStabilization() {
        val cs = StabilizationReader.current(manifest(55090))!!
        assertEquals("on", cs.main)
        val w = cs.waveform!!
        // µs in the record, ms here.
        assertEquals(1f, w.setPoints.first().t, 1e-6f)
        assertEquals(65f, w.setPoints.last().t, 1e-6f)
        assertEquals(14f, w.max)
        assertEquals(LoadedChannel(1, 641, 14.0, 1.0), cs.loaded)
        assertEquals(listOf("arming" to "loaded", "collecting" to "armed", "securing" to "secured", "publishing" to "output_off"), cs.steps.map { it.step to it.outcome })
        assertNull(StabilizationReader.current(manifest(54984)))
    }

    @Test fun positionStabilization() {
        val ps = StabilizationReader.position(manifest(55090))!!
        assertEquals("on", ps.main)
        val (radial, vertical) = ps.axes
        assertEquals("radial", radial.name)
        assertEquals("on", radial.switch)
        assertEquals(16f, radial.waveform!!.max)
        assertEquals(-16f, vertical.waveform!!.min)
        assertEquals(2, vertical.loaded!!.channel)
        assertEquals(":OUTP1 ON, :OUTP2 ON", vertical.sent)
    }

    @Test fun pidFeedback() {
        val pid = StabilizationReader.pid(manifest(54976))!!
        assertEquals(RealTimePid.Mode.FEEDBACK, pid.mode)
        assertEquals(1.0, pid.ki!!, 0.0)
        // The setpoint is written in ms (last point 50), not µs.
        assertEquals(50f, pid.setpoint!!.setPoints.last().t, 1e-6f)
        assertEquals(Triple(4000f, 8f, 25f), pid.plateau)
        assertNull(pid.feedForward)
        assertEquals(Bitstream("1.0.0", "red_pitaya_top-v1.0.0.bit.bin", true, false), pid.bitstream)
        assertEquals("acquisition.csv", pid.signallab.file)
        assertEquals("stabilization-acquisition.csv", pid.amplifier.file)
        assertEquals(4901.24, pid.perVolt.getValue("ip_reconstructed"), 1e-6)
        assertEquals(20.0, pid.perVolt.getValue("aetechron_current"), 1e-6)
        // Units from "signal_units" and from the prefixed "stabilization_signal_units".
        assertEquals("A", pid.signallab.preview!!.columns.first { it.key == "ip_reconstructed" }.unit)
        assertEquals("A", pid.amplifier.preview!!.columns.first { it.key == "aetechron_current" }.unit)
        val t = pid.tracking!!
        assertEquals(4000f, t.setpointA)
        assertTrue(t.meanErrorA > 0f && t.maxErrorA >= t.meanErrorA)
    }

    @Test fun pidFeedForwardOnly() {
        val m = manifest(54984)
        val pid = StabilizationReader.pid(m)!!
        assertEquals(RealTimePid.Mode.FEED_FORWARD, pid.mode)
        assertEquals(0.0, pid.ki!!, 0.0)
        assertEquals(8000f, pid.feedForward!!.max)
        assertEquals(65f, pid.feedForward!!.setPoints.last().t, 1e-6f)
        assertEquals(true, pid.feedForwardPassed)
        assertNull(pid.plateau)
        assertNull(pid.tracking)
        // The second scope's files are listed with the module's files.
        val files = m.moduleFiles(StabilizationReader.PID).keys
        assertTrue("stabilization-acquisition.csv" in files)
        assertTrue("stabilization-screenshot.bmp" in files)
        assertTrue("acquisition.csv" in files)
    }

    @Test fun machineSetupLine() {
        val item = MachineSetupReader.read(manifest(54976)).items.single { it.moduleId == MachineSetupReader.REAL_TIME_PID }
        assertEquals("setpoint 4000 A, 8–25 ms · Ki 1", item.headline)
        val ff = MachineSetupReader.read(manifest(54984)).items.single { it.moduleId == MachineSetupReader.REAL_TIME_PID }
        assertEquals("feed-forward only · Ki 0", ff.headline)
        assertNotNull(ff.details.toMap()["FPGA bitstream"])
    }

    @Test fun waveformTimesInMsOrUs() {
        val ms = EvidenceSeries.waveformMs(EvidenceSeries.parseWaveform("0,0;4.5,1000;10,4300;50,0")!!)
        assertEquals(4.5f, ms[1].t, 1e-6f)
        val us = EvidenceSeries.waveformMs(EvidenceSeries.parseWaveform("1000,0;65000,0")!!)
        assertEquals(65f, us.last().t, 1e-6f)
    }

    @Test fun nestedFailuresAreStepErrors() {
        // 54968: real_time_pid "armed", but its SignalLab scope capture failed (no acquisition.csv).
        val raw = """{"evidence": {"modules": {"infrastructure.real_time_pid": {"collecting": {
            "outcome": "armed",
            "scope": {"outcome": "failed", "error": "HardwareError: No trigger reached STOP within 45 s."},
            "stabilization_scope": {"outcome": "captured", "evidence": {"instrument_errors": []}}
        }}}}}"""
        val step = DischargeManifest.parse(raw)!!.phases(StabilizationReader.PID).single()
        assertEquals(listOf("scope: HardwareError: No trigger reached STOP within 45 s."), step.errors)
        assertEquals(ModuleStatus.FAILED, step.status)
        // Records without nested failures are unchanged.
        assertTrue(manifest(54976).phases(StabilizationReader.PID).all { it.errors.isEmpty() })
    }
}
