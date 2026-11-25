package app.golem.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.golem.core.GolemApi
import app.golem.core.Notebook
import app.golem.data.AppGraph
import app.golem.data.ShotRepository
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Zoomable image (PNG, JPEG, SVG, BMP…). Pinch to zoom, drag to pan, double-tap to reset. */
@Composable
fun ImageScreen(path: String, nav: Nav) {
    FileScaffold(path.substringAfterLast('/'), GolemApi.BASE + path, nav) { mod ->
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        val transform = rememberTransformableState { zoom, pan, _ ->
            scale = (scale * zoom).coerceIn(1f, 12f)
            offset = if (scale == 1f) Offset.Zero else offset + pan
        }
        Box(
            mod.fillMaxSize().background(Color.White)
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { scale = 1f; offset = Offset.Zero }) }
                .transformable(transform),
        ) {
            SubcomposeAsyncImage(
                model = GolemApi.BASE + path,
                contentDescription = path.substringAfterLast('/'),
                contentScale = ContentScale.Fit,
                loading = { Loaded(Load.Loading) {} },
                error = { Text("Couldn't load the image.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) },
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                },
            )
        }
    }
}

/**
 * An HTML report (analysis.html, Conductor's module pages) in a WebView. Requests to the GOLEM
 * server go through the app's HTTP client, so they share its cache and its trust in the HARICA
 * root; links elsewhere open in the browser.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HtmlScreen(path: String, nav: Nav) {
    val context = LocalContext.current
    val http = remember { AppGraph.get(context).http }
    val url = GolemApi.BASE + path
    FileScaffold(path.substringAfterLast('/'), url, nav) { mod ->
        AndroidView(
            modifier = mod.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (request.url.host == GOLEM_HOST) return false
                            openInBrowser(ctx, request.url.toString())
                            return true
                        }

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            val u = request.url
                            if (u.host != GOLEM_HOST || request.method != "GET") return null
                            return try {
                                val resp = http.newCall(Request.Builder().url(u.buildUpon().scheme("https").build().toString()).build()).execute()
                                val type = resp.header("Content-Type") ?: "application/octet-stream"
                                WebResourceResponse(
                                    type.substringBefore(';').trim(),
                                    Regex("charset=([^;]+)").find(type)?.groupValues?.get(1),
                                    resp.code, resp.message.ifEmpty { "OK" },
                                    mapOf("Access-Control-Allow-Origin" to "*"),
                                    resp.body?.byteStream(),
                                )
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }
                    loadUrl(url)
                }
            },
        )
    }
}

private const val GOLEM_HOST = "golem.fjfi.cvut.cz"

/** A Jupyter notebook rendered as cells: markdown, code with its outputs (text, figures, errors). */
@Composable
fun NotebookScreen(path: String, repo: ShotRepository, nav: Nav) {
    val nb = rememberLoad(path) {
        withContext(Dispatchers.Default) {
            Notebook.parse(repo.api.text(path) ?: error("File not found")) ?: error("Not a Jupyter notebook")
        }
    }
    FileScaffold(path.substringAfterLast('/'), GolemApi.BASE + path, nav) { mod ->
        Column(mod) {
            FullScreenLoaded(nb) {
                val cells = (nb as Load.Ok).value.cells
                LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
                    items(cells) { cell -> NotebookCell(cell) }
                }
            }
        }
    }
}

@Composable
private fun NotebookCell(cell: Notebook.Cell) {
    when (cell) {
        is Notebook.Markdown -> MarkdownText(cell.text, Modifier.padding(vertical = 6.dp))
        is Notebook.Raw -> Text(cell.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        is Notebook.Code -> Column(Modifier.padding(vertical = 6.dp)) {
            if (cell.source.isNotBlank()) {
                Text(
                    "In [${cell.executionCount ?: " "}]",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                )
                SelectionContainer(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(6.dp))
                        .horizontalScroll(rememberScrollState()).padding(8.dp),
                ) { Text(cell.source, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp, softWrap = false) }
            }
            cell.outputs.forEach { NotebookOutput(it) }
        }
    }
}

@Composable
private fun NotebookOutput(o: Notebook.Output) {
    when (o) {
        is Notebook.TextOutput -> SelectionContainer(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp)) {
            Text(
                o.text.trimEnd(), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false,
                color = if (o.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
        is Notebook.ImageOutput -> {
            val bmp = remember(o.base64) {
                runCatching { Base64.decode(o.base64, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull()
            }
            if (bmp != null) Image(
                bmp.asImageBitmap(), null,
                Modifier.fillMaxWidth().padding(top = 4.dp).background(Color.White),
                contentScale = ContentScale.FillWidth,
            )
        }
        is Notebook.SvgOutput -> SubcomposeAsyncImage(
            model = "data:image/svg+xml;base64," + Base64.encodeToString(o.svg.toByteArray(), Base64.NO_WRAP),
            contentDescription = null, modifier = Modifier.fillMaxWidth().background(Color.White),
        )
        is Notebook.HtmlOutput -> Text(
            "(HTML output: open the notebook's analysis.html to see it)",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Just enough Markdown for notebook prose: headings, bullets, **bold**, `code`. */
@Composable
fun MarkdownText(md: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        md.lines().forEach { raw ->
            val line = raw.trimEnd()
            val heading = Regex("^(#{1,6})\\s+(.*)").find(line)
            when {
                heading != null -> Text(
                    heading.groupValues[2],
                    style = when (heading.groupValues[1].length) {
                        1 -> MaterialTheme.typography.headlineSmall
                        2 -> MaterialTheme.typography.titleLarge
                        else -> MaterialTheme.typography.titleMedium
                    },
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                )
                line.isBlank() -> Box(Modifier.padding(top = 4.dp))
                else -> {
                    val bullet = Regex("^\\s*[-*+]\\s+").find(line)
                    Text(inline(if (bullet != null) "•  " + line.substring(bullet.range.last + 1) else line), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

private fun inline(s: String) = buildAnnotatedString {
    var i = 0
    val re = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`|\\$([^$]+)\\$")
    for (m in re.findAll(s)) {
        append(s.substring(i, m.range.first))
        when {
            m.groupValues[1].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(m.groupValues[1]) }
            m.groupValues[2].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(m.groupValues[2]) }
            else -> withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append(m.groupValues[3]) } // LaTeX shown as written
        }
        i = m.range.last + 1
    }
    append(s.substring(i))
}

/** A PDF rendered page by page with Android's PdfRenderer. */
@Composable
fun PdfScreen(path: String, nav: Nav) {
    val context = LocalContext.current
    val graph = remember { AppGraph.get(context) }
    val doc = rememberLoad(path) { graph.download(path)?.let { PdfDoc.open(it) } ?: error("File not found") }
    DisposableEffect(doc) { onDispose { (doc as? Load.Ok)?.value?.close() } }
    FileScaffold(path.substringAfterLast('/'), GolemApi.BASE + path, nav) { mod ->
        Column(mod) {
            FullScreenLoaded(doc) {
                val pdf = (doc as Load.Ok).value
                LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                    itemsIndexed(List(pdf.pageCount) { it }) { _, i ->
                        val page = rememberLoad("$path#$i") { pdf.render(i, 1440) }
                        Loaded(page) { bmp ->
                            Image(bmp.asImageBitmap(), "Page ${i + 1}", Modifier.fillMaxWidth().padding(8.dp).background(Color.White), contentScale = ContentScale.FillWidth)
                        }
                    }
                }
            }
        }
    }
}

/** PdfRenderer is not thread-safe; pages are rendered one at a time. */
class PdfDoc private constructor(private val fd: ParcelFileDescriptor) {
    private val renderer = PdfRenderer(fd)
    val pageCount: Int get() = renderer.pageCount

    suspend fun render(index: Int, widthPx: Int): Bitmap = withContext(Dispatchers.IO) {
        synchronized(renderer) {
            renderer.openPage(index).use { p ->
                val bmp = Bitmap.createBitmap(widthPx, (widthPx.toFloat() * p.height / p.width).toInt(), Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            }
        }
    }

    fun close() {
        synchronized(renderer) { renderer.close() }
        fd.close()
    }

    companion object {
        fun open(file: java.io.File) = PdfDoc(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
    }
}
