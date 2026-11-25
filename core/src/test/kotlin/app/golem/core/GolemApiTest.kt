package app.golem.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GolemApiTest {
    private val base = mapOf(
        "0/shot_no" to "54900\n",
        "54900/shot_date" to "26-11-20",
        "54900/shot_time" to "14:39:16",
        "54900/comment" to "Master basic discharge trial\n",
    )
    private val t0 = GolemApi.pragueToMillis("26-11-20", "14:39:16")!!

    private fun api(files: Map<String, String>, now: Long = t0 + 60_000) =
        GolemApi(fetch = { path, _ -> files[path]?.let { Resp(it) } }, now = { now })

    @Test fun pragueTimeIsConvertedToUtc() {
        // 14:39:16 CET (UTC+1) on 2026-11-20 == 13:39:16Z
        assertEquals(java.time.Instant.parse("2026-11-20T13:39:16Z").toEpochMilli(), t0)
    }

    @Test fun plasmaShot() = runBlocking {
        val shot = api(base + mapOf(
            "54900/Diagnostics/PlasmaDetection/Results/b_plasma" to "1.000",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_duration" to "7.910",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_start" to "3.053",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_end" to "10.963",
            "54900/Diagnostics/BasicDiagnostics/Results/Ip_max" to "1.634",
            "54900/Diagnostics/BasicDiagnostics/Results/Bt_mean" to "0.171",
            "54900/Diagnostics/BasicDiagnostics/Results/U_loop_mean" to "7.388",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_qs_start" to "6.821",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_qs_end" to "9.050",
            "54900/Diagnostics/Interferometry/Results/ne_lav_mean" to "2.146e+18",
            "54900/Operation/Discharge/X_working_gas_discharge_request" to "H\n",
            "54900/Operation/Discharge/p_chamber_pressure_predischarge" to "9.57",
            "54900/Operation/Discharge/U_Bt_final" to "780",
            "54900/Operation/Discharge/U_CD_final" to "381",
            "54900/Operation/Discharge/t_bt_discharge_request" to "1000\n",
            "54900/Operation/Discharge/t_cd_discharge_request" to "1200\n",
        )).latestShot()
        assertEquals(54900, shot.number)
        assertEquals(ShotStatus.PLASMA, shot.status)
        assertEquals(1.634, shot.ipMaxKA!!, 1e-9)
        assertEquals(7.91, shot.durationMs!!, 1e-9)
        assertEquals(3.053, shot.tStartMs!!, 1e-9)
        assertEquals("Master basic discharge trial", shot.comment)
        assertEquals(6.821, shot.flatStartMs!!, 1e-9)
        assertEquals(2.146e18, shot.neMean!!, 1e9)
        assertEquals("H", shot.gas)
        assertEquals(9.57, shot.pressureMPa!!, 1e-9)
        assertEquals(780.0, shot.uBtV!!, 1e-9)
        assertEquals(1200.0, shot.tCdUs!!, 1e-9)
    }

    @Test fun noPlasmaShotHidesNegativeTimes() = runBlocking {
        val shot = api(base + mapOf(
            "54900/Diagnostics/PlasmaDetection/Results/b_plasma" to "0.000",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_duration" to "-1.000",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_start" to "-1.000",
            "54900/Diagnostics/PlasmaDetection/Results/t_plasma_qs_start" to "-1.000",
            "54900/Diagnostics/BasicDiagnostics/Results/Bt_mean" to "0.503",
            "54900/Diagnostics/Interferometry/Results/ne_lav_mean" to "1.173e+17",
        )).latestShot()
        assertEquals(ShotStatus.NO_PLASMA, shot.status)
        assertNull(shot.durationMs)
        assertNull(shot.tStartMs)
        assertNull(shot.flatStartMs)
        assertNull("ne is noise without plasma", shot.neMean)
        assertNull(shot.ipMaxKA)
    }

    private val head = """{"plan": {"x": {"outcome": "captured"}}, "started_at": "2026-11-20T13:39:16.787+00:00",
        "completed_at": "2026-11-20T13:40:00+00:00", "outcome": "%s", "modules": {"outcome": "captured"}}"""

    @Test fun abortedShot() = runBlocking {
        val shot = api(base + ("54900/conductor/discharge.json" to head.format("aborted"))).latestShot()
        assertEquals(ShotStatus.ABORTED, shot.status)
    }

    @Test fun freshUnanalysedShotIsAnalysing() = runBlocking {
        val shot = api(base + ("54900/conductor/discharge.json" to head.format("completed"))).latestShot()
        assertEquals(ShotStatus.ANALYSING, shot.status)
    }

    @Test fun oldUnanalysedShotHasNoAnalysis() = runBlocking {
        val shot = api(base + ("54900/conductor/discharge.json" to head.format("completed")), now = t0 + 86_400_000)
            .latestShot()
        assertEquals(ShotStatus.NO_ANALYSIS, shot.status)
    }

    @Test fun timeFallsBackToStartedAt() = runBlocking {
        val files = base - "54900/shot_date" + ("54900/conductor/discharge.json" to head.format("completed"))
        val shot = api(files).latestShot()
        assertEquals(java.time.Instant.parse("2026-11-20T13:39:16.787Z").toEpochMilli(), shot.timeMillis)
    }

    // --- time traces ---

    /** A fake Ip.csv: 1 µs rows from -1 ms to [end] ms, Ip = 1 kA between 3 and 11 ms. */
    private fun csv(end: Double = 39.0): String = buildString {
        var i = 0
        while (true) {
            val t = -1.0 + i * 0.001
            if (t > end) break
            append(t).append(',').append(if (t in 3.0..11.0) 1.0 else 0.0).append('\n')
            i++
        }
    }

    /** Serves byte ranges like Apache: multipart for >1 range, suffix ranges ("-N"), max 200 ranges. */
    private fun rangeServer(file: String, log: MutableList<Int> = mutableListOf()): Fetcher = { _, range ->
        val bytes = file.toByteArray()
        val size = bytes.size
        val specs = range!!.removePrefix("bytes=").split(',').map { r ->
            if (r.startsWith("-")) (size - r.drop(1).toInt()) to size - 1
            else r.split('-').map(String::toInt).let { (a, b) -> a to minOf(b, size - 1) }
        }
        log += specs.size
        when {
            specs.size > 200 -> Resp(file, "text/csv")
            specs.size == 1 -> {
                val (a, b) = specs[0]
                Resp(String(bytes, a, b - a + 1), "text/csv", partial = true, totalSize = size.toLong())
            }
            else -> Resp(buildString {
                for ((a, b) in specs) {
                    append("\r\n--XYZ\r\nContent-type: text/csv\r\nContent-range: bytes $a-$b/$size\r\n\r\n")
                    append(String(bytes, a, b - a + 1))
                }
                append("\r\n--XYZ--\r\n")
            }, "multipart/byteranges; boundary=XYZ", partial = true)
        }
    }

    @Test fun samplesAreSpentInsideThePlasmaWindow() = runBlocking {
        val log = mutableListOf<Int>()
        val trace = GolemApi(fetch = rangeServer(csv(), log)).trace(54900, "Ip", 3.0, 11.0)!!
        assertEquals(listOf(2, 31, GolemApi.MAX_RANGES, GolemApi.MAX_RANGES), log.sorted())
        assertTrue("starts near 1 ms: ${trace.first().t}", trace.first().t in 0.8f..1.3f)
        assertTrue("ends near 16 ms: ${trace.last().t}", trace.last().t in 15.5f..16.1f)
        assertTrue("dense: ${trace.size}", trace.size > 350)
        assertTrue(trace.zipWithNext().all { (a, b) -> b.t > a.t && b.t - a.t < 0.1f })
        assertTrue(trace.any { it.v == 1f } && trace.any { it.v == 0f })
    }

    @Test fun longShotWindowIsClippedToTheRecord() = runBlocking {
        // Plasma "ends" after the record does (still burning when recording stopped).
        val trace = GolemApi(fetch = rangeServer(csv(end = 53.6))).trace(54785, "Ip", 3.0, 53.9)!!
        assertTrue(trace.first().t in 0.8f..1.3f)
        assertTrue("reaches the record end: ${trace.last().t}", trace.last().t > 53.3f)
    }

    @Test fun unknownWindowCoversWholeRecord() = runBlocking {
        val trace = GolemApi(fetch = rangeServer(csv(end = 48.7))).trace(54776, "Ip", null, null)!!
        assertTrue(trace.first().t < -0.9f && trace.last().t > 48.4f)
    }

    @Test fun traceFallsBackToFullFile() = runBlocking {
        val file = csv()
        val trace = GolemApi(fetch = { _, _ -> Resp(file, "text/csv") }).trace(54900, "Ip", 3.0, 11.0)!!
        assertEquals(GolemApi.SAMPLES, trace.size)
        assertTrue(trace.first().t >= 1f && trace.last().t <= 16f)
    }

    @Test fun traceMissingIsNull() = runBlocking {
        assertNull(GolemApi(fetch = { _, _ -> null }).trace(54900, "Ip", 3.0, 11.0))
    }

    @Test fun cutRowsAtChunkEndAreNotParsed() {
        // A chunk cut right after a row's start must not yield a truncated value.
        assertNull(CsvSource.firstWholeRow("12,0.5\n13.001,0.51"))
        assertEquals(listOf(13.001f, 0.51f), CsvSource.firstWholeRow("2,0.5\n13.001,0.51\n13.0")!!.toList())
    }

    @Test fun encodeDecodeRoundTrip() {
        val s = listOf(Sample(-1f, 0f), Sample(3.25f, 1.634f))
        assertEquals(s, GolemApi.decode(GolemApi.encode(s)))
    }
}
