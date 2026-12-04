package app.hakobu.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeyFileTest {
    @Test
    fun readsBothKeysInCommonSpellings() {
        val k = KeyFile.parse("﻿# my keys\r\nexport REALDEBRID_TOKEN=\"abc123\"\r\n\r\ntorbox_api_key = 'tb-9'\r\nOTHER=x\r\n")
        assertEquals(ImportedKeys("abc123", "tb-9"), k)
        assertEquals("tm-1", KeyFile.parse("TMDB_API_KEY=tm-1").tmdb)
    }

    @Test
    fun emptyValuesAndJunkAreIgnored() {
        assertTrue(KeyFile.parse("REALDEBRID_TOKEN=\nTORBOX_KEY=\nnot a line\n=nothing").isEmpty)
        assertEquals(ImportedKeys(null, "k"), KeyFile.parse("TORBOX_KEY=k"))
    }
}
