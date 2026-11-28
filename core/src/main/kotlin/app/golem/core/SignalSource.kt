package app.golem.core

/** Something the interactive plot can read windows of: a CSV on the server, or series in memory. */
interface SignalSource {
    /** Names of the value columns. */
    val columns: List<String>
    val tFirst: Float
    val tLast: Float

    /** About [n] samples of value column [column] in [lo]..[hi]. */
    suspend fun window(lo: Float = tFirst, hi: Float = tLast, column: Int = 0, n: Int = CsvSource.SAMPLES): List<Sample>
}

/** Series already in memory (e.g. from discharge.json), one sample list per column. */
class MemorySource(override val columns: List<String>, private val data: List<List<Sample>>) : SignalSource {
    override val tFirst: Float = data.filter { it.isNotEmpty() }.minOfOrNull { it.first().t } ?: 0f
    override val tLast: Float = data.filter { it.isNotEmpty() }.maxOfOrNull { it.last().t } ?: 1f

    override suspend fun window(lo: Float, hi: Float, column: Int, n: Int): List<Sample> {
        val s = data.getOrNull(column) ?: return emptyList()
        val inside = s.filter { it.t in lo..hi }
        return if (inside.size <= n * CsvSource.FULL_RES_FACTOR) inside else CsvSource.downsample(inside, n)
    }

    companion object {
        fun of(set: SeriesSet) = MemorySource(set.columns.map { it.name }, set.columns.map { it.samples })
    }
}

/** [inner] with values multiplied by [factor] (e.g. kA shown as A next to an A trace). */
class ScaledSource(private val inner: SignalSource, private val factor: Float) : SignalSource by inner {
    override suspend fun window(lo: Float, hi: Float, column: Int, n: Int): List<Sample> =
        inner.window(lo, hi, column, n).map { Sample(it.t, it.v * factor) }
}
