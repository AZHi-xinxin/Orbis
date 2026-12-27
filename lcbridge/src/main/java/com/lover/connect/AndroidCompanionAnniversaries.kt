package com.lover.connect

import android.content.Context
import android.content.SharedPreferences
import java.time.LocalDate
import java.util.WeakHashMap

private val cachedAnniversaryStores = WeakHashMap<SharedPreferences, CompanionAnniversaries>()

internal fun companionAnniversaries(prefs: SharedPreferences): CompanionAnniversaries =
    synchronized(cachedAnniversaryStores) {
        cachedAnniversaryStores.getOrPut(prefs) {
            CompanionAnniversaries(
                read = { prefs.getString("anniversaries", null) },
                write = { value -> prefs.edit().putString("anniversaries", value).commit() },
            )
        }
    }

/** Read-only helper for host prompt/card surfaces; never modifies or creates anniversary records. */
fun readAllAnniversaries(context: Context): List<AnniversaryItem> {
    val prefs = context.applicationContext.getSharedPreferences("lc_config", Context.MODE_PRIVATE)
    return companionAnniversaries(prefs).snapshot().items
}

/** Read-only helper returning anniversaries whose opted-in advance countdown reminder hits [today]. */
fun readDueAnniversaryReminders(
    context: Context,
    today: LocalDate = LocalDate.now(),
): List<DueAnniversaryReminder> = dueAnniversaryReminders(readAllAnniversaries(context), today)
