package com.lover.connect

import android.content.SharedPreferences

internal fun companionAnniversaries(prefs: SharedPreferences) = CompanionAnniversaries(
    read = { prefs.getString("anniversaries", null) },
    write = { value -> prefs.edit().putString("anniversaries", value).commit() },
)
