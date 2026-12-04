package app.hakobu.core

import kotlin.test.Test
import kotlin.test.assertEquals

class TorrentPickTest {
    private val paths = listOf("Sintel/Sintel.mp4", "Sintel/Sintel.en.srt", "Sintel/poster.jpg")
    private val sizes = listOf(129_241_752L, 1_514L, 46_115L)

    @Test
    fun nothingPickedMeansEveryFile() {
        assertEquals(listOf(true, true, true), TorrentPick.mask(paths, sizes, null))
    }

    @Test
    fun keepsOnlyThePickedFilesByTheSameKeyDebridUses() {
        val files = paths.indices.map { TorrentFileEntry(it, paths[it], sizes[it]) }
        val wanted = setOf(files[0].key, files[2].key)
        assertEquals(listOf(true, false, true), TorrentPick.mask(paths, sizes, wanted))
        assertEquals("Sintel.mp4|129241752", files[0].key)
    }
}
