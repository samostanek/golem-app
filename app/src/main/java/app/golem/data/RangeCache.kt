package app.golem.data

import app.golem.core.Resp
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Keeps answers to Range requests of published shot files on disk. OkHttp's cache never
 * stores partial responses, so without this every plot of every shot (≈ 80 kB of sampled
 * rows per signal) was downloaded again after each app start. Shot files don't change once
 * published; a pull-to-refresh of a shot drops its entries ([removeShot]).
 */
class RangeCache(private val dir: File, private val maxBytes: Long) {
    private val lock = Any()

    /** Only numbered shot folders; "0/" (latest) changes. */
    fun accepts(path: String) = SHOT_PATH.matches(path)

    fun get(path: String, range: String): Resp? = synchronized(lock) {
        val f = file(path, range)
        if (!f.isFile) return null
        try {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val partial = inp.readBoolean()
                val total = inp.readLong().takeIf { it >= 0 }
                val type = inp.readUTF().ifEmpty { null }
                val body = inp.readBytes().toString(Charsets.UTF_8)
                f.setLastModified(System.currentTimeMillis())
                Resp(body = body, contentType = type, partial = partial, totalSize = total)
            }
        } catch (e: Exception) {
            f.delete()
            null
        }
    }

    fun put(path: String, range: String, resp: Resp) = synchronized(lock) {
        dir.mkdirs()
        val f = file(path, range)
        val tmp = File(dir, f.name + ".part")
        runCatching {
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeBoolean(resp.partial)
                out.writeLong(resp.totalSize ?: -1)
                out.writeUTF(resp.contentType.orEmpty())
                out.write(resp.body.toByteArray(Charsets.UTF_8))
            }
            tmp.renameTo(f)
            trim()
        }.onFailure { tmp.delete() }
    }

    fun removeShot(n: Int) = synchronized(lock) { dir.listFiles { f -> f.name.startsWith("${n}_") }?.forEach { it.delete() } }

    fun size(): Long = synchronized(lock) { dir.listFiles()?.sumOf { it.length() } ?: 0 }

    fun clear() = synchronized(lock) { dir.deleteRecursively() }

    private fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= maxBytes) break
            total -= f.length()
            f.delete()
        }
    }

    private fun file(path: String, range: String): File {
        val shot = path.substringBefore('/')
        val digest = MessageDigest.getInstance("SHA-1").digest("$path\n$range".toByteArray())
        return File(dir, shot + "_" + digest.joinToString("") { "%02x".format(it) })
    }

    companion object {
        private val SHOT_PATH = Regex("[1-9][0-9]*/.+[^/]")
    }
}
