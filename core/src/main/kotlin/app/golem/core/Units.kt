package app.golem.core

/** Units encoded in column names, e.g. "loop_voltage_v" or "plasma_current_A". */
object Units {
    private val SUFFIXES = mapOf(
        "v" to "V", "V" to "V", "mV" to "mV", "kV" to "kV",
        "a" to "A", "A" to "A", "kA" to "kA", "mA" to "mA",
        "T" to "T", "mT" to "mT",
        "ms" to "ms", "us" to "µs", "s" to "s",
        "pa" to "Pa", "Pa" to "Pa", "mPa" to "mPa", "mpa" to "mPa",
        "W" to "W", "kW" to "kW", "K" to "K", "Hz" to "Hz", "C" to "°C",
    )

    /** ("loop_voltage_v") → ("loop_voltage", "V"); no recognised suffix → (name, null). */
    fun split(column: String): Pair<String, String?> {
        val i = column.lastIndexOf('_')
        if (i <= 0) return column to null
        val unit = SUFFIXES[column.substring(i + 1)] ?: return column to null
        return column.substring(0, i) to unit
    }
}
