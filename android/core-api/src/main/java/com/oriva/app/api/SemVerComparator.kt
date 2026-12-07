package com.oriva.app.api

/**
 * Three-way consistent SemVer parser and comparator matching §1.2 of the v2.8.0 spec.
 */
object SemVerComparator {

    enum class ReleaseComparison {
        UP_TO_DATE,
        UPDATE_AVAILABLE,
        UPGRADE_REQUIRED,
        SERVER_BEHIND,
        UNKNOWN,
    }

    data class ParsedVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val prerelease: String?,
    ) : Comparable<ParsedVersion> {
        override fun compareTo(other: ParsedVersion): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            if (prerelease == null && other.prerelease == null) return 0
            if (prerelease == null) return 1
            if (other.prerelease == null) return -1
            return comparePrerelease(prerelease, other.prerelease)
        }
    }

    private val SEMVER_REGEX = Regex(
        "^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-([0-9A-Za-z.-]{1,32}))?(?:\\+[0-9A-Za-z.-]{1,32})?$"
    )

    fun parse(raw: String?): ParsedVersion? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val match = SEMVER_REGEX.matchEntire(trimmed) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        val preRaw = match.groupValues[4].takeIf { it.isNotEmpty() }
        val pre = if (preRaw == "bridge") null else preRaw
        return ParsedVersion(major, minor, patch, pre)
    }

    fun compare(
        clientVersion: String?,
        minClientVersion: String?,
        recommendedClientVersion: String?,
        serverVersion: String?,
    ): ReleaseComparison {
        val client = parse(clientVersion) ?: return ReleaseComparison.UNKNOWN
        val min = parse(minClientVersion)
        val recommended = parse(recommendedClientVersion)
        val server = parse(serverVersion)
        if (min != null && client < min) return ReleaseComparison.UPGRADE_REQUIRED
        if (server != null && client > server) return ReleaseComparison.SERVER_BEHIND
        if (recommended != null && client < recommended) return ReleaseComparison.UPDATE_AVAILABLE
        if (recommended != null && client == recommended) return ReleaseComparison.UP_TO_DATE
        return if (server != null && client == server) ReleaseComparison.UP_TO_DATE else ReleaseComparison.UNKNOWN
    }

    private fun comparePrerelease(a: String, b: String): Int {
        val segA = a.split('.')
        val segB = b.split('.')
        val limit = minOf(segA.size, segB.size)
        for (i in 0 until limit) {
            val sa = segA[i]
            val sb = segB[i]
            val numA = sa.isNotEmpty() && sa.all { it in '0'..'9' }
            val numB = sb.isNotEmpty() && sb.all { it in '0'..'9' }
            val c = when {
                numA && numB -> compareNumericStrings(sa, sb)
                numA -> -1
                numB -> 1
                else -> sa.compareTo(sb)
            }
            if (c != 0) return c
        }
        return segA.size.compareTo(segB.size)
    }

    private fun compareNumericStrings(a: String, b: String): Int {
        val sa = a.trimStart('0').ifEmpty { "0" }
        val sb = b.trimStart('0').ifEmpty { "0" }
        if (sa.length != sb.length) return sa.length.compareTo(sb.length)
        return sa.compareTo(sb)
    }
}
