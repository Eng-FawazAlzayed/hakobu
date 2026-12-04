package app.hakobu.core

import app.hakobu.core.debrid.fileKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TorrentFilesTest {
    private fun ben(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test
    fun multiFileTorrentListsEachFileInsideItsFolderAndSkipsPadding() {
        // d4:infod5:filesl d6:lengthi100e4:pathl5:S01E18:ep1.mkveee ... e4:name4:Showee
        val bytes = ben(
            "d8:announce3:url4:infod5:filesl" +
                "d6:lengthi100e4:pathl6:Season5:a.mkvee" +
                "d4:attr1:p6:lengthi12e4:pathl4:.pad2:12ee" +
                "d6:lengthi7e4:pathl5:b.srtee" +
                "e4:name4:Show12:piece lengthi16384e6:pieces0:ee"
        )
        val meta = TorrentFiles.parse(bytes)
        assertEquals("Show", meta.name)
        assertEquals(listOf(TorrentFile("Season/a.mkv", 100), TorrentFile("b.srt", 7)), meta.files)
        assertEquals(107, meta.files.sumOf { it.size })
    }

    @Test
    fun singleFileTorrentIsOneFileNamedAfterTheTorrent() {
        val meta = TorrentFiles.parse(ben("d4:infod6:lengthi4096e4:name9:Movie.mkv12:piece lengthi16384e6:pieces0:ee"))
        assertEquals("Movie.mkv", meta.name)
        assertEquals(listOf(TorrentFile("Movie.mkv", 4096)), meta.files)
    }

    @Test
    fun utf8NamesArePreferredAndBrokenDataIsRejected() {
        val meta = TorrentFiles.parse(ben("d4:infod6:lengthi1e4:name3:abc10:name.utf-87:運.txtee"))
        assertEquals("運.txt", meta.name)
        assertFailsWith<IllegalArgumentException> { TorrentFiles.parse(ben("d4:infod6:lengthi1e")) }
        assertFailsWith<IllegalArgumentException> { TorrentFiles.parse(ben("not a torrent")) }
    }

    @Test
    fun keysMatchTheDebridKeysAndAllMeansNoFilter() {
        val files = listOf(TorrentFile("Season/a.mkv", 100), TorrentFile("b.srt", 7))
        assertEquals(fileKey("a.mkv", 100), files[0].key)
        assertNull(TorrentFiles.wanted(files, files.map { it.key }.toSet()))
        assertEquals(setOf(fileKey("b.srt", 7)), TorrentFiles.wanted(files, setOf(files[1].key)))
    }

    @Test
    fun layoutKeepsOnlyTheWantedFiles() {
        val layout = TorrentLayout("Show", listOf("Show/Season/a.mkv", "Show/b.srt"), listOf(100, 7))
        assertEquals(listOf(true, true), layout.keep(null))
        assertEquals(listOf(false, true), layout.keep(setOf(fileKey("b.srt", 7))))
        assertEquals(listOf(TorrentTarget("Show/b.srt", "Show", "b.srt")), layout.targets("", setOf(fileKey("b.srt", 7))))
    }
}
