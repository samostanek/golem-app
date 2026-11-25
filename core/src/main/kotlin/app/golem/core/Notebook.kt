package app.golem.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A Jupyter notebook reduced to what the app renders. */
data class Notebook(val cells: List<Cell>) {
    sealed interface Cell
    data class Markdown(val text: String) : Cell
    data class Code(val source: String, val executionCount: Int?, val outputs: List<Output>) : Cell
    data class Raw(val text: String) : Cell

    sealed interface Output
    data class TextOutput(val text: String, val isError: Boolean = false) : Output
    /** A base64-encoded image (PNG or JPEG). */
    data class ImageOutput(val mime: String, val base64: String) : Output
    data class HtmlOutput(val html: String) : Output
    data class SvgOutput(val svg: String) : Output

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Parses nbformat 4 JSON; null if it isn't a notebook. */
        fun parse(text: String): Notebook? = try {
            val root = json.parseToJsonElement(text) as? JsonObject
            root?.arr("cells")?.mapNotNull { (it as? JsonObject)?.let(::cell) }?.let(::Notebook)
        } catch (e: Exception) {
            null
        }

        private fun cell(o: JsonObject): Cell? {
            val source = joined(o["source"])
            return when (o.str("cell_type")) {
                "markdown" -> Markdown(source)
                "code" -> Code(
                    source,
                    o.str("execution_count")?.toIntOrNull(),
                    o.arr("outputs")?.mapNotNull { (it as? JsonObject)?.let(::output) }.orEmpty(),
                )
                "raw" -> Raw(source)
                else -> null
            }
        }

        private fun output(o: JsonObject): Output? = when (o.str("output_type")) {
            "stream" -> TextOutput(stripAnsi(joined(o["text"])), isError = o.str("name") == "stderr")
            "error" -> TextOutput(
                stripAnsi(o.arr("traceback")?.joinToString("\n") { it.str().orEmpty() } ?: "${o.str("ename")}: ${o.str("evalue")}"),
                isError = true,
            )
            "execute_result", "display_data" -> {
                val data = o.obj("data") ?: return null
                when {
                    data["image/png"] != null -> ImageOutput("image/png", joined(data["image/png"]).replace("\n", ""))
                    data["image/jpeg"] != null -> ImageOutput("image/jpeg", joined(data["image/jpeg"]).replace("\n", ""))
                    data["image/svg+xml"] != null -> SvgOutput(joined(data["image/svg+xml"]))
                    data["text/html"] != null -> HtmlOutput(joined(data["text/html"]))
                    data["text/plain"] != null -> TextOutput(stripAnsi(joined(data["text/plain"])))
                    else -> null
                }
            }
            else -> null
        }

        /** nbformat stores multi-line strings either as one string or as a list of lines. */
        private fun joined(e: JsonElement?): String = when (e) {
            is JsonArray -> e.joinToString("") { it.str().orEmpty() }
            is JsonPrimitive -> e.str().orEmpty()
            else -> ""
        }
    }
}
