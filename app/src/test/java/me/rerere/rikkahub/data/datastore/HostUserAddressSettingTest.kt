package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class HostUserAddressSettingTest {
    @Test fun oldDisplaySettingsKeepEmptyAddressEvenWhenNicknameIsPresent() {
        val legacy = JsonInstant.decodeFromString<DisplaySetting>("""{"userNickname":"旧昵称","showUserAvatar":false}""")
        assertEquals("", legacy.hostUserAddress)
        assertEquals("旧昵称", legacy.userNickname)
        assertFalse(legacy.showUserAvatar)
    }

    @Test fun addressIsIndependentAndNarrowMergesKeepLatestNicknameAndAppearance() {
        val latest = DisplaySetting(userNickname = "显示昵称", hostUserAddress = "旧称呼",
            userAvatar = Avatar.Emoji("☁"), orbisChatDockHidden = true,
            orbisAppearance = OrbisAppearance(userBubbleOpacity = .23f, assistantBubbleOpacity = .87f))
        assertEquals(latest.copy(hostUserAddress = "昕昕"), latest.withValidatedHostUserAddress(" 昕昕 "))
        val addressThenNickname = latest.withValidatedHostUserAddress("昕昕").withValidatedUserNickname("新昵称")
        val nicknameThenAddress = latest.withValidatedUserNickname("新昵称").withValidatedHostUserAddress("昕昕")
        assertEquals(addressThenNickname, nicknameThenAddress)
        assertEquals(latest.copy(userNickname = "新昵称", hostUserAddress = "昕昕"), addressThenNickname)
        assertEquals(addressThenNickname,
            JsonInstant.decodeFromString<DisplaySetting>(JsonInstant.encodeToString(addressThenNickname)))
    }

    @Test fun clearingAddressRestoresDefaultWithoutClearingNickname() {
        val original = DisplaySetting(userNickname = "显示昵称", hostUserAddress = "昕昕")
        assertEquals(original.copy(hostUserAddress = ""), original.withValidatedHostUserAddress("   "))
        assertEquals("昕昕", original.hostUserAddress)
    }

    @Test fun unicodeLengthIsBoundedWithoutTruncatingAndControlsAreRejected() {
        val original = DisplaySetting(hostUserAddress = "原称呼")
        for (valid in listOf("", "名".repeat(80), "😀".repeat(80), "𠮷野家")) {
            assertTrue(isValidHostUserAddress(valid))
            assertEquals(valid, original.withValidatedHostUserAddress(valid).hostUserAddress)
        }
        for (invalid in listOf("名".repeat(81), "😀".repeat(81), "a\nb", "a\tb", "a\u0000b",
            "\n昕昕", "昕昕\r", "a\u2028b", "a\u2029b")) {
            assertFalse(isValidHostUserAddress(invalid))
            try {
                original.withValidatedHostUserAddress(invalid)
                fail("Invalid addresses must be rejected without truncating or saving")
            } catch (_: IllegalArgumentException) { }
        }
        assertEquals("原称呼", original.hostUserAddress)
    }
}
