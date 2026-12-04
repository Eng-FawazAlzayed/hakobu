package app.hakobu.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaNamerTest {
    private fun f(path: String, size: Long = 1_000_000_000): SavedFile {
        val folder = path.substringBeforeLast('/', "")
        return SavedFile(ref = "ref:$path", folder = folder, name = path.substringAfterLast('/'), size = size)
    }

    private fun targets(plan: ScrapePlan) = plan.steps.associate { it.file.name to "${it.folder}/${it.name}" }

    @Test
    fun movieGetsTitleYearFolderAndName() {
        val files = listOf(
            f("Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.x265-GRP/Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.x265-GRP.mkv"),
            f("Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.x265-GRP/Dune.Part.Two.2024.en.srt", 50_000),
            f("Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.x265-GRP/Sample/sample-dune.mkv", 20_000_000),
        )
        val guess = MediaNamer.guess("Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.x265-GRP", files)
        assertEquals(MediaKind.MOVIE, guess.kind)
        assertEquals("Dune Part Two", guess.title)
        assertEquals(2024, guess.year)
        assertFalse(guess.ambiguous)
        val t = targets(MediaNamer.plan("", files, guess))
        assertEquals("Dune Part Two (2024)/Dune Part Two (2024).mkv", t["Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.x265-GRP.mkv"])
        assertEquals("Dune Part Two (2024)/Dune Part Two (2024).en.srt", t["Dune.Part.Two.2024.en.srt"])
        assertEquals("Dune Part Two (2024)/Other/sample-dune.mkv", t["sample-dune.mkv"])
    }

    @Test
    fun singleFileMovieUnderAParentFolderKeepsTheParent() {
        val files = listOf(f("Films/The.Matrix.1999.1080p.BluRay.x264.mp4"))
        val guess = MediaNamer.guess("The.Matrix.1999.1080p.BluRay.x264.mp4", files)
        assertEquals("The Matrix", guess.title)
        assertEquals(1999, guess.year)
        assertEquals("Films/The Matrix (1999)/The Matrix (1999).mp4", targets(MediaNamer.plan("Films", files, guess))["The.Matrix.1999.1080p.BluRay.x264.mp4"])
    }

    @Test
    fun titleThatStartsWithAYearKeepsIt() {
        val guess = MediaNamer.guess("2001.A.Space.Odyssey.1968.1080p.BluRay", listOf(f("x/2001.A.Space.Odyssey.1968.1080p.BluRay.mkv")))
        assertEquals("2001 A Space Odyssey", guess.title)
        assertEquals(1968, guess.year)
    }

    @Test
    fun seasonPackBecomesSeasonFoldersWithEpisodeNames() {
        val root = "The.Bear.S02.1080p.WEB.h264-GRP"
        val files = listOf(
            f("$root/The.Bear.S02E01.Beef.1080p.WEB.h264-GRP.mkv"),
            f("$root/The.Bear.S02E02.Pasta.1080p.WEB.h264-GRP.mkv"),
            f("$root/Subs/The.Bear.S02E01.Beef.1080p.WEB.h264-GRP/2_English.srt", 40_000),
            f("$root/GRP.nfo", 2_000),
        )
        val guess = MediaNamer.guess(root, files)
        assertEquals(MediaKind.SHOW, guess.kind)
        assertEquals("The Bear", guess.title)
        assertEquals(null, guess.year)
        val t = targets(MediaNamer.plan("", files, guess))
        assertEquals("The Bear/Season 02/The Bear - S02E01.mkv", t["The.Bear.S02E01.Beef.1080p.WEB.h264-GRP.mkv"])
        assertEquals("The Bear/Season 02/The Bear - S02E02.mkv", t["The.Bear.S02E02.Pasta.1080p.WEB.h264-GRP.mkv"])
        assertEquals("The Bear/Season 02/The Bear - S02E01.English.srt", t["2_English.srt"])
        assertEquals("The Bear/GRP.nfo", t["GRP.nfo"])
    }

    @Test
    fun showYearAndMultiEpisodeAndOtherSpellings() {
        val files = listOf(
            f("Doctor Who 2005/Doctor.Who.2005.S01E01E02.720p.mkv"),
            f("Doctor Who 2005/Doctor Who 2005 1x03.avi"),
            f("Doctor Who 2005/Doctor.Who.2005.S00E01.Special.mkv"),
        )
        val guess = MediaNamer.guess("Doctor Who 2005", files)
        assertEquals(MediaKind.SHOW, guess.kind)
        assertEquals("Doctor Who", guess.title)
        assertEquals(2005, guess.year)
        val t = targets(MediaNamer.plan("", files, guess))
        assertEquals("Doctor Who (2005)/Season 01/Doctor Who (2005) - S01E01-E02.mkv", t["Doctor.Who.2005.S01E01E02.720p.mkv"])
        assertEquals("Doctor Who (2005)/Season 01/Doctor Who (2005) - S01E03.avi", t["Doctor Who 2005 1x03.avi"])
        assertEquals("Doctor Who (2005)/Specials/Doctor Who (2005) - S00E01.mkv", t["Doctor.Who.2005.S00E01.Special.mkv"])
    }

    @Test
    fun animeAbsoluteNumbersAreFlaggedForReviewAndUseTheChosenSeason() {
        val files = listOf(
            f("[SubsPlease] Sousou no Frieren (01-28) (1080p) [Batch]/[SubsPlease] Sousou no Frieren - 05 (1080p) [A1B2C3D4].mkv"),
            f("[SubsPlease] Sousou no Frieren (01-28) (1080p) [Batch]/[SubsPlease] Sousou no Frieren - 06v2 (1080p) [A1B2C3D5].mkv"),
        )
        val guess = MediaNamer.guess("[SubsPlease] Sousou no Frieren (01-28) (1080p) [Batch]", files)
        assertEquals(MediaKind.SHOW, guess.kind)
        assertEquals("Sousou no Frieren", guess.title)
        assertTrue(guess.ambiguous)
        val t = targets(MediaNamer.plan("", files, guess.copy(season = 2)))
        assertEquals("Sousou no Frieren/Season 02/Sousou no Frieren - S02E05.mkv", t["[SubsPlease] Sousou no Frieren - 05 (1080p) [A1B2C3D4].mkv"])
        assertEquals("Sousou no Frieren/Season 02/Sousou no Frieren - S02E06.mkv", t["[SubsPlease] Sousou no Frieren - 06v2 (1080p) [A1B2C3D5].mkv"])
    }

    @Test
    fun movieWithoutAYearIsFlagged() {
        val guess = MediaNamer.guess("Some.Home.Video.mkv", listOf(f("Some.Home.Video.mkv")))
        assertEquals(MediaKind.MOVIE, guess.kind)
        assertEquals("Some Home Video", guess.title)
        assertTrue(guess.ambiguous)
    }

    @Test
    fun filesAlreadyInPlaceAreNotMoved() {
        val files = listOf(f("Heat (1995)/Heat (1995).mkv"))
        val guess = MediaNamer.guess("Heat (1995)", files)
        assertEquals("Heat", guess.title)
        assertEquals(1995, guess.year)
        assertTrue(MediaNamer.plan("", files, guess).steps.isEmpty())
    }

    @Test
    fun colonsBecomeDashes() {
        val files = listOf(f("x.mkv"))
        val guess = MediaNamer.guess("x", files).copy(title = "Star Wars: Andor", year = 2022, kind = MediaKind.MOVIE)
        assertEquals("Star Wars - Andor (2022)/Star Wars - Andor (2022).mkv", targets(MediaNamer.plan("", files, guess))["x.mkv"])
    }

    @Test
    fun episodeNamesAreSafeOnWindowsAndAndroid() {
        val files = listOf(f("What If...? S01/What.If.S01E01.mkv"))
        val guess = MediaNamer.guess("What If...? S01", files).copy(title = "What If...?")
        assertEquals("What If/Season 01/What If - S01E01.mkv", targets(MediaNamer.plan("", files, guess))["What.If.S01E01.mkv"])
    }
}
