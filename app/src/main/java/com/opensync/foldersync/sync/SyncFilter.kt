package com.opensync.foldersync.sync

/**
 * Include/exclude matching using simple comma-separated glob patterns (`*`, `?`).
 * Patterns ending in `/` match directory names; all other patterns match file names.
 */
class SyncFilter(includeCsv: String, excludeCsv: String, private val ignoreDotFiles: Boolean = false) {

    private val includes = parse(includeCsv)
    private val excludes = parse(excludeCsv)
    private val includedFiles = includes.filterNot(GlobPattern::directoryOnly)
    private val includedDirectories = includes.filter(GlobPattern::directoryOnly)

    /** Provides the accepts file result required by the sync filter component. */
    fun acceptsFile(name: String): Boolean {
        if (ignoreDotFiles && name.startsWith('.')) return false
        if (excludes.any { !it.directoryOnly && it.regex.matches(name) }) return false
        if (includedFiles.isEmpty()) return true
        return includedFiles.any { it.regex.matches(name) }
    }

    /** Provides the excludes dir result required by the sync filter component. */
    fun excludesDir(name: String): Boolean = ignoreDotFiles && name.startsWith('.') ||
        excludes.any { it.directoryOnly && it.regex.matches("$name/") }

    /** Applies directory blacklists and any slash-terminated directory whitelist patterns. */
    fun acceptsDirectory(name: String): Boolean = !excludesDir(name) &&
        (includedDirectories.isEmpty() || includedDirectories.any { it.regex.matches("$name/") })

    /** Parses the input from its encoded representation. */
    private fun parse(csv: String): List<GlobPattern> =
        csv.split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { glob -> GlobPattern(glob.endsWith('/'), globToRegex(glob)) }

    private data class GlobPattern(val directoryOnly: Boolean, val regex: Regex)

    /** Provides the glob to regex result required by the sync filter component. */
    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("(?i)^")
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '{', '}', '[', ']', '\\' ->
                    sb.append('\\').append(c)
                else -> sb.append(c)
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }
}
