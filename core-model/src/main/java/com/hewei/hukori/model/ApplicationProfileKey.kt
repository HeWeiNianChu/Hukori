package com.hewei.hukori.model

/** A serial is unique only on the device that allocated it. Android may reuse a removed user ID. */
data class ApplicationProfileKey(val directory: String, val serial: Long) {
    init {
        require(directory.length == 32 && directory.all { it in '0'..'9' || it in 'a'..'f' } && serial >= 0) {
            "应用用户标识无效"
        }
    }

    val encoded: String get() = "$directory:$serial"
    fun qualify(value: String): String = "$value@$encoded"

    /** A bare member denotes the owner of this selection. Keep equivalent spellings in their original position. */
    fun toggleMember(name: String, owner: ApplicationProfileKey?, members: Collection<String>, checked: Boolean): Set<String> {
        val qualified = qualify(name)
        val local = this == owner
        val result = LinkedHashSet<String>(members.size)
        var found = false
        for (member in members) {
            if (member == qualified || local && member == name) {
                if (checked && !found) result.add(member)
                found = true
            } else result.add(member)
        }
        if (checked && !found) result.add(qualified)
        return result
    }

    companion object {
        fun parse(text: String): ApplicationProfileKey? {
            if (text.length !in 34..52 || text[32] != ':') return null
            val directory = text.substring(0, 32)
            if (!directory.all { it in '0'..'9' || it in 'a'..'f' }) return null
            val digits = text.substring(33)
            val serial = digits.toLongOrNull() ?: return null
            return if (serial >= 0 && digits == serial.toString()) ApplicationProfileKey(directory, serial) else null
        }
    }
}

/** Bare names remain relative to the execution user. Only built-in set references may have a profile. */
data class ApplicationReference(val name: String, val profile: ApplicationProfileKey?) {
    companion object {
        const val MAX_LENGTH = ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH + 53
        private fun parse(value: String, maxNameLength: Int = ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH,
            validName: (String) -> Boolean): ApplicationReference? {
            if (value.length > maxNameLength + 53) return null
            val at = value.indexOf('@')
            if (at < 0) return if (validName(value)) ApplicationReference(value, null) else null
            val name = value.substring(0, at)
            if (!validName(name)) return null
            val profile = ApplicationProfileKey.parse(value.substring(at + 1)) ?: return null
            return ApplicationReference(name, profile)
        }
        fun application(value: String) = parse(value, validName = ApplicationActions::validPackage)
        fun process(value: String) = parse(value, 255) { name ->
            name.isNotEmpty() && name.length <= 255 && name.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_.:" }
        }
        fun validApplication(value: String) = application(value) != null
        fun set(value: String): ApplicationReference? = parse(value, validName = ApplicationSetCapabilities::validId)?.takeIf {
            it.profile == null || ApplicationSetCapabilities.isBuiltin(it.name)
        }
    }
}
