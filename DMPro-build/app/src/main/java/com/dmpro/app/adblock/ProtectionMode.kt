package com.dmpro.app.adblock

enum class ProtectionMode(
    val key: String,
    val label: String,
) {
    BASIC("basic", "Basic"),
    MID("mid", "Mid"),
    AGGRESSIVE("aggressive", "Aggressive");

    fun atLeast(other: ProtectionMode): Boolean = ordinal >= other.ordinal

    companion object {
        fun fromKey(value: String?): ProtectionMode =
            entries.firstOrNull { it.key.equals(value, ignoreCase = true) } ?: MID
    }
}

data class BlockDecision(
    val blocked: Boolean,
    val source: String = "",
    val reason: String = "",
)
