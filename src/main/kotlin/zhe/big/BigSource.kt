package zhe.big

/**
 * A readable BIG archive, however its bytes are backed: fully in memory
 * ([BigArchive]) or streamed from a file on disk ([StreamedBigArchive],
 * which reads only the header + index up front and fetches each entry's
 * bytes on demand). Consumers in the render stack program against this
 * surface so a scene can be built from archives far larger than the heap
 * (slice 11: the phone ran out of memory holding W3DZH + W3D + Textures
 * as byte arrays at once).
 *
 * Lookup semantics are identical for every implementation: names are
 * case-insensitive and '/' and '\\' are the same separator.
 */
interface BigSource {
    val magic: String
    val declaredSize: Long
    val firstFileOffset: Long
    val entries: List<BigEntry>

    /** Case-insensitive lookup; '/' and '\\' are treated as the same separator. */
    fun find(name: String): BigEntry?

    fun contains(name: String): Boolean

    /** The entry's raw bytes (a fresh array the caller may keep). */
    fun extract(entry: BigEntry): ByteArray

    /** The named entry's raw bytes, or null when absent. */
    fun extract(name: String): ByteArray?
}

/** The one name normalization every BIG implementation shares. */
internal fun normalizeBigName(name: String): String =
    name.replace('/', '\\').trim().lowercase()
