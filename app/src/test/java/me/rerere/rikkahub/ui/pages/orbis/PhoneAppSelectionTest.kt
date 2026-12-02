package me.rerere.rikkahub.ui.pages.orbis

import org.junit.Assert.*
import org.junit.Test

class PhoneAppSelectionTest {
    @Test fun nameAndPackageSearchPreservesDistinctAppsWithTheSameLabel() {
        val apps = listOf("com.example.notes" to "便签", "org.example.notes" to "便签",
            "com.example.music" to "Music Player", "org.example.calendar" to "日历")
        assertEquals(apps.take(2), filterPhoneApps(apps, " 便签 "))
        assertEquals(listOf(apps[1]), filterPhoneApps(apps, "ORG.EXAMPLE.NOTES"))
        assertEquals(listOf(apps[2]), filterPhoneApps(apps, "mUsIc"))
        assertTrue(filterPhoneApps(apps, "没有这个应用").isEmpty())
        assertEquals(4, apps.size)
    }

    @Test fun emptySearchAndMatchingSearchReturnEveryAppBeyondFifty() {
        val apps = (0 until 180).map { "com.example.app$it" to "应用 $it" }
        assertEquals(apps, filterPhoneApps(apps, ""))
        assertEquals(apps, filterPhoneApps(apps, "   "))
        assertEquals(apps, filterPhoneApps(apps, "应用"))
        assertEquals(apps, filterPhoneApps(apps, "COM.EXAMPLE"))
    }
}
