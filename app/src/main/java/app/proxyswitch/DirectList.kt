package app.proxyswitch

/**
 * The names that are connected directly instead of being handed to the local proxy.
 *
 * [under] holds names that count with everything under them (`qq.com` is also `mp.weixin.qq.com`, and `cn` is every
 * name that ends in `.cn`); [exact] holds names that count only as written.
 */
class DirectList(private val under: Set<String>, private val exact: Set<String>) {
    val size: Int get() = under.size + exact.size

    fun holds(host: String): Boolean {
        val name = clean(host) ?: return false
        if (name in exact) return true
        var rest = name
        while (true) {
            if (rest in under) return true
            val dot = rest.indexOf('.')
            if (dot < 0) return false
            rest = rest.substring(dot + 1)
        }
    }

    operator fun plus(other: DirectList) = DirectList(under + other.under, exact + other.exact)

    companion object {
        val EMPTY = DirectList(emptySet(), emptySet())

        /**
         * A name as it is compared: lower case, without the dot some clients end it with. An address is not a name
         * and is never on the list: where it leads is the local proxy's own rules to decide.
         */
        fun clean(host: String): String? {
            val name = host.trim().trimEnd('.').lowercase()
            if (name.isEmpty() || ':' in name || name.any { it.isWhitespace() }) return null
            if (name.all { it.isDigit() || it == '.' }) return null
            return name
        }

        /** One entry a line: a name with everything under it, or `=name` for that name only. `#` starts a comment. */
        fun parse(lines: Sequence<String>): DirectList {
            val under = HashSet<String>()
            val exact = HashSet<String>()
            for (raw in lines) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith('=')) clean(line.substring(1))?.let { exact += it } else clean(line.removePrefix("*.").removePrefix("."))?.let { under += it }
            }
            return DirectList(under, exact)
        }

        /**
         * What a person typed, as the entries it is understood as: separated by spaces, commas or new lines, an
         * address pasted whole cut down to its name, and what is not a name left out.
         */
        fun entries(text: String): List<String> = text.split(' ', ',', ';', '\n', '\r', '\t').mapNotNull { word ->
            val only = word.startsWith('=')
            val name = clean(word.removePrefix("=").substringAfter("://").substringBefore('/').substringBefore(':').removePrefix("*.").removePrefix("."))
            name?.let { if (only) "=$it" else it }
        }.distinct()

        fun typed(text: String): DirectList = parse(entries(text).asSequence())
    }
}
