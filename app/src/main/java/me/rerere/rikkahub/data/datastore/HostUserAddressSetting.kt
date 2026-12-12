package me.rerere.rikkahub.data.datastore

import me.rerere.ai.ui.HostUserAddress

/** This is presentation data only; it never supplies a role or an approval identity. */
fun isValidHostUserAddress(value: String): Boolean = HostUserAddress.isValid(value)

/** Merge only the address into the latest display preferences, leaving the nickname independent. */
internal fun DisplaySetting.withValidatedHostUserAddress(value: String): DisplaySetting {
    require(isValidHostUserAddress(value)) {
        "系统注入称呼最多 80 个字，且不能包含换行或控制字符。"
    }
    return copy(hostUserAddress = HostUserAddress.normalize(value))
}
