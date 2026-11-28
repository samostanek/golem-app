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

    /** Rates such as "ramp_v_s" (V/s). */
    private val RATES = mapOf("v_s" to "V/s", "a_s" to "A/s", "pa_s" to "Pa/s", "mpa_s" to "mPa/s")

    /** ("loop_voltage_v") → ("loop_voltage", "V"); no recognised suffix → (name, null). */
    fun split(column: String): Pair<String, String?> {
        val parts = column.split('_')
        if (parts.size >= 3) RATES[parts.takeLast(2).joinToString("_")]?.let { return parts.dropLast(2).joinToString("_") to it }
        val i = column.lastIndexOf('_')
        if (i <= 0) return column to null
        val unit = SUFFIXES[column.substring(i + 1)] ?: return column to null
        return column.substring(0, i) to unit
    }

    private val PREFIXED = mapOf(
        "kA" to ("A" to 1e3), "mA" to ("A" to 1e-3), "kV" to ("V" to 1e3), "mV" to ("V" to 1e-3),
        "mT" to ("T" to 1e-3), "kW" to ("W" to 1e3), "mPa" to ("Pa" to 1e-3), "kHz" to ("Hz" to 1e3),
    )

    /** "kA" → ("A", 1000): the unit without its prefix and the factor to it; plain units → (unit, 1). */
    fun base(unit: String): Pair<String, Double> = PREFIXED[unit] ?: (unit to 1.0)
}
