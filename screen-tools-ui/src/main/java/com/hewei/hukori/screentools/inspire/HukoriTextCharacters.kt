package com.hewei.hukori.screentools.inspire

/** Code-point boundaries, with combining/emoji sequences kept selectable as one visible unit. */
object HukoriTextCharacters {
    fun split(text: String): List<String> {
        require(text.length <= com.hewei.hukori.model.ScreenToolWorkerProtocol.MAX_TEXT_UNITS)
        val result = ArrayList<String>()
        var start = 0
        var index = 0
        var previous = -1
        var regionalCount = 0
        while (index < text.length) {
            val point = text.codePointAt(index)
            val regional = point in 0x1F1E6..0x1F1FF
            val category = Character.getType(point)
            val continued = index == 0 || previous == 0x200D || point == 0x200D ||
                (previous == 13 && point == 10) || category == Character.NON_SPACING_MARK.toInt() ||
                category == Character.COMBINING_SPACING_MARK.toInt() || category == Character.ENCLOSING_MARK.toInt() ||
                point in 0xFE00..0xFE0F || point in 0xE0100..0xE01EF || point in 0x1F3FB..0x1F3FF ||
                point in 0xE0020..0xE007F || (regional && regionalCount % 2 == 1)
            if (!continued) { result.add(text.substring(start, index)); start = index }
            regionalCount = if (regional) regionalCount + 1 else 0
            previous = point
            index += Character.charCount(point)
        }
        if (start < text.length) result.add(text.substring(start))
        return result
    }
}
