package app.golem.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvSourceTest {
    /** Like acquisition.csv: a header with units, 1 µs rows, several columns. */
    private fun multiColumn(end: Double = 40.0): String = buildString {
        append("t_ms,loop_voltage_v,plasma_current_A\n")
        var i = 0
        while (true) {
            val t = -1.0 + i * 0.001
            if (t > end) break
            append(String.format(java.util.Locale.ROOT, "%.6f,%.5f,%.4f\n", t, if (t in 3.0..11.0) 7.5 else 0.12, t * 100))
            i++
        }
    }

    /** Serves byte ranges like Apache (multipart for >1 range, suffix ranges, max 200 ranges). */
    private fun server(file: String, log: MutableList<String> = mutableListOf()): Fetcher = { _, range ->
        val bytes = file.toByteArray()
        val size = bytes.size
        if (range == null) Resp(file, "text/csv") else {
            log += range
            val specs = range.removePrefix("bytes=").split(',').map { r ->
                if (r.startsWith("-")) (size - r.drop(1).toInt()) to size - 1
                else r.split('-').map(String::toLong).let { (a, b) -> a.toInt() to minOf(b, size - 1L).toInt() }
            }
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
    }

    @Test fun headerGivesColumnNamesAndEachColumnCanBeSampled() = runBlocking {
        val src = CsvSource.open(server(multiColumn()), "x.csv")!!
        assertEquals(listOf("loop_voltage_v", "plasma_current_A"), src.columns)
        assertEquals(-1f, src.tFirst, 1e-6f)
        assertEquals(40f, src.tLast, 1e-3f)
        val loop = src.window(column = 0)
        assertTrue(loop.size > 350)
        assertTrue(loop.any { it.v == 7.5f } && loop.any { it.v == 0.12f })
        val ip = src.window(column = 1)
        assertTrue("current column is t·100", ip.all { kotlin.math.abs(it.v - it.t * 100) < 0.01f })
    }

    @Test fun narrowWindowIsReadAtFullResolutionInOneRequest() = runBlocking {
        val log = mutableListOf<String>()
        val src = CsvSource.open(server(multiColumn(), log), "x.csv")!!
        log.clear()
        val w = src.window(5.0f, 5.5f, column = 0)
        assertEquals("one contiguous range", 1, log.size)
        assertTrue(!log[0].contains(','))
        assertTrue("every row: ${w.size}", w.size in 495..501)
        assertTrue(w.first().t >= 5.0f && w.last().t <= 5.5f)
    }

    @Test fun wideWindowIsSampled() = runBlocking {
        val log = mutableListOf<String>()
        val src = CsvSource.open(server(multiColumn(), log), "x.csv")!!
        log.clear()
        val w = src.window(0f, 30f)
        assertEquals(2, log.size) // two batches of 199 ranges
        assertTrue(w.size > 350 && w.first().t < 0.2f && w.last().t > 29.8f)
    }

    @Test fun headerlessSingleColumn() = runBlocking {
        val body = (0..5000).joinToString("\n", postfix = "\n") { "${-5.846 + it * 0.00196},${it * 1e15}" }
        val src = CsvSource.open(server(body), "ne_lav.csv")!!
        assertEquals(listOf("value"), src.columns)
        assertNotNull(src.window().takeIf { it.size > 100 })
    }

    @Test fun notebookParses() {
        val nb = Notebook.parse(
            """{"cells":[
              {"cell_type":"markdown","source":["# Title\n","text"]},
              {"cell_type":"code","execution_count":3,"source":"x = 1\nprint(x)","outputs":[
                {"output_type":"stream","name":"stdout","text":["1\n"]},
                {"output_type":"display_data","data":{"image/png":"iVBORw0KGgo=\n","text/plain":["<Figure>"]}},
                {"output_type":"error","ename":"ValueError","evalue":"bad","traceback":["\u001b[31mValueError\u001b[0m: bad"]}]}],
              "metadata":{},"nbformat":4}""",
        )!!
        assertEquals(Notebook.Markdown("# Title\ntext"), nb.cells[0])
        val code = nb.cells[1] as Notebook.Code
        assertEquals(3, code.executionCount)
        assertEquals(Notebook.TextOutput("1\n"), code.outputs[0])
        assertEquals(Notebook.ImageOutput("image/png", "iVBORw0KGgo="), code.outputs[1])
        assertEquals(Notebook.TextOutput("ValueError: bad", isError = true), code.outputs[2])
    }
}
