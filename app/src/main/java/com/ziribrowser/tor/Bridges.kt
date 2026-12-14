package com.ziribrowser.tor

/**
 * Tor bridge lines the person pasted. Only plain bridges (`IP:port` with an optional 40-character fingerprint) are accepted:
 * the ones that need a separate transport program (obfs4, snowflake, webtunnel) can't run inside Ziri, and a strict format
 * also means nothing a person pastes can add its own settings to the Tor configuration file.
 */
object Bridges {
    private val plain = Regex("""^(?:Bridge\s+)?((?:\d{1,3}(?:\.\d{1,3}){3})|(?:\[[0-9A-Fa-f:]{2,39}\])):(\d{1,5})(?:\s+([0-9A-Fa-f]{40}))?$""")

    /** The cleaned-up lines, or null if any non-empty line isn't a valid plain bridge. An empty text is a valid empty list. */
    fun parse(text: String): List<String>? {
        val out = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim().replace(Regex("\\s+"), " ")
            if (line.isEmpty()) continue
            val m = plain.matchEntire(line) ?: return null
            val host = m.groupValues[1]
            val port = m.groupValues[2].toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            if (!host.startsWith("[") && host.split('.').any { (it.toIntOrNull() ?: 256) > 255 }) return null
            val fp = m.groupValues[3].uppercase()
            out += if (fp.isEmpty()) "$host:$port" else "$host:$port $fp"
        }
        return out.distinct()
    }
}
