package com.hewei.hukori.runtime

/** Immutable terminal documents only. A page never causes the whole document to be encoded again. */
internal class ResultEncodingCache(private val capacityBytes: Long) {
    private val values = LinkedHashMap<String, String>(16, .75f, true)
    private var bytes = 0L

    @Synchronized fun get(id: String, encode: () -> String): String {
        values[id]?.let { return it }
        val value = encode()
        val size = value.length.toLong() * 2
        if (size <= capacityBytes) {
            values[id] = value
            bytes += size
            while (bytes > capacityBytes || values.size > 64) {
                val iterator = values.entries.iterator()
                bytes -= iterator.next().value.length.toLong() * 2
                iterator.remove()
            }
        }
        return value
    }

    @Synchronized fun remove(id: String) { values.remove(id)?.let { bytes -= it.length.toLong() * 2 } }
}
