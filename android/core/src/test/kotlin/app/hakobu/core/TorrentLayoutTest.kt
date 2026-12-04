package app.hakobu.core

import kotlin.test.Test
import kotlin.test.assertEquals

class TorrentLayoutTest {
    @Test
    fun multiFileTorrentKeepsItsSubFoldersUnderTheTorrentName() {
        val layout = TorrentLayout("Sintel", listOf("Sintel/Sintel.mp4", "Sintel/Sintel.de.srt", "Sintel/extras/poster.jpg"))
        assertEquals(
            listOf(
                TorrentTarget("Sintel/Sintel.mp4", "Sintel", "Sintel.mp4"),
                TorrentTarget("Sintel/Sintel.de.srt", "Sintel", "Sintel.de.srt"),
                TorrentTarget("Sintel/extras/poster.jpg", "Sintel/extras", "poster.jpg"),
            ),
            layout.targets(""),
        )
    }

    @Test
    fun singleFileTorrentGetsAFolderWithoutTheExtensionAndAParentFolderIsKept() {
        val layout = TorrentLayout("Movie (2024).mkv", listOf("Movie (2024).mkv"))
        assertEquals(listOf(TorrentTarget("Movie (2024).mkv", "Films/Movie (2024)", "Movie (2024).mkv")), layout.targets("Films"))
    }

    @Test
    fun theSnapshotIsPlainKotlinDataSoItOutlivesTheNativeTorrent() {
        // The move used to read libtorrent's file list after the torrent was removed from the session (std::bad_alloc).
        // TorrentLayout copies names into Kotlin strings first; changing the source list later must not affect it.
        val paths = mutableListOf("T/a.bin", "T/b.bin")
        val layout = TorrentLayout.of("T", paths.size) { paths[it] }
        paths.clear()
        assertEquals(2, layout.targets("").size)
    }
}
