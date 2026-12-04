package app.hakobu.core

import app.hakobu.core.debrid.fileKey

/** One file inside a torrent: its path below the torrent's own folder, and its size. */
data class TorrentFile(val path: String, val size: Long) {
    /** Matches the same file on Real-Debrid, TorBox and libtorrent (base name + size). */
    val key: String get() = fileKey(path, size)
}

/** A torrent's name and its files, read from the .torrent data (or a debrid service's file list). */
data class TorrentMeta(val name: String, val files: List<TorrentFile>)

object TorrentFiles {
    /** Reads the file list from .torrent bytes. Padding files are left out. Throws IllegalArgumentException on bad data. */
    fun parse(bytes: ByteArray): TorrentMeta {
        val root = try {
            Bencode(bytes).read() as? Map<*, *>
        } catch (e: IndexOutOfBoundsException) {
            throw IllegalArgumentException("Not a valid .torrent file", e)
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("Not a valid .torrent file", e)
        } ?: throw IllegalArgumentException("Not a valid .torrent file")
        val info = root["info"] as? Map<*, *> ?: throw IllegalArgumentException("The .torrent file has no info section")
        val name = text(info["name.utf-8"]) ?: text(info["name"]) ?: "torrent"
        val list = info["files"] as? List<*>
        val files = if (list == null) {
            listOf(TorrentFile(name, info["length"] as? Long ?: throw IllegalArgumentException("The .torrent file has no size")))
        } else {
            list.mapNotNull { f ->
                f as? Map<*, *> ?: return@mapNotNull null
                val parts = ((f["path.utf-8"] ?: f["path"]) as? List<*>).orEmpty().mapNotNull { text(it) }
                val padding = (text(f["attr"]) ?: "").contains('p') || parts.firstOrNull() == ".pad" ||
                    parts.lastOrNull()?.startsWith("_____padding_file") == true
                if (parts.isEmpty() || padding) null else TorrentFile(parts.joinToString("/"), f["length"] as? Long ?: 0)
            }
        }
        return TorrentMeta(name, files)
    }

    /** The fileKey()s to download; null when everything is picked (so no filter is applied). */
    fun wanted(files: List<TorrentFile>, picked: Set<String>): Set<String>? =
        if (files.all { it.key in picked }) null else files.map { it.key }.filter { it in picked }.toSet()

    private fun text(v: Any?): String? = (v as? ByteArray)?.toString(Charsets.UTF_8)
}

/** Minimal bencode reader: strings come back as ByteArray, integers as Long, lists and dictionaries as List/Map. */
private class Bencode(private val b: ByteArray) {
    private var i = 0

    fun read(): Any = when (b[i].toInt().toChar()) {
        'i' -> { i++; val end = indexOf('e'); String(b, i, end - i, Charsets.US_ASCII).toLong().also { i = end + 1 } }
        'l' -> { i++; buildList { while (b[i].toInt().toChar() != 'e') add(read()) }.also { i++ } }
        'd' -> {
            i++
            val m = LinkedHashMap<String, Any>()
            while (b[i].toInt().toChar() != 'e') {
                val k = read() as? ByteArray ?: throw IllegalArgumentException("Not a valid .torrent file")
                m[k.toString(Charsets.UTF_8)] = read()
            }
            i++
            m
        }
        in '0'..'9' -> {
            val colon = indexOf(':')
            val len = String(b, i, colon - i, Charsets.US_ASCII).toInt()
            if (len < 0 || colon + 1 + len > b.size) throw IllegalArgumentException("Not a valid .torrent file")
            b.copyOfRange(colon + 1, colon + 1 + len).also { i = colon + 1 + len }
        }
        else -> throw IllegalArgumentException("Not a valid .torrent file")
    }

    private fun indexOf(c: Char): Int {
        var j = i
        while (b[j].toInt().toChar() != c) j++
        return j
    }
}
