package app.hakobu.core

/** Debrid keys read from a small .env-style file the user imports once (never bundled in the app). */
data class ImportedKeys(val realDebrid: String?, val torBox: String?) {
    val isEmpty get() = realDebrid == null && torBox == null
}

object KeyFile {
    private val RD = setOf("REALDEBRID_TOKEN", "REAL_DEBRID_TOKEN", "RD_TOKEN", "REALDEBRID_KEY", "REALDEBRID_API_TOKEN")
    private val TB = setOf("TORBOX_KEY", "TORBOX_API_KEY", "TORBOX_TOKEN", "TB_KEY")

    /** "KEY=value" lines; blank lines, # comments, "export " and quotes are fine. Empty values are ignored. */
    fun parse(text: String): ImportedKeys {
        var rd: String? = null
        var tb: String? = null
        for (raw in text.removePrefix("﻿").lines()) {
            val line = raw.trim().removePrefix("export ").trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=').takeIf { it > 0 } ?: continue
            val key = line.substring(0, eq).trim().uppercase()
            val value = line.substring(eq + 1).trim().removeSurrounding("\"").removeSurrounding("'").trim()
            if (value.isEmpty()) continue
            when (key) {
                in RD -> rd = value
                in TB -> tb = value
            }
        }
        return ImportedKeys(rd, tb)
    }
}
