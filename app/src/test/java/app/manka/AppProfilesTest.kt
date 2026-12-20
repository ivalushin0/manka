package app.manka

import app.manka.core.AppProfileKind
import app.manka.core.AppProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppProfilesTest {
    @Test
    fun knownPackagesMapToExistingProfiles() {
        assertEquals("discord", AppProfiles.classify("com.discord").profileId)
        assertEquals("youtube", AppProfiles.classify("com.google.android.youtube").profileId)
        assertEquals("instagram", AppProfiles.classify("com.instagram.android").profileId)
        assertEquals("facebook", AppProfiles.classify("com.facebook.katana").profileId)
        assertEquals("tiktok", AppProfiles.classify("com.zhiliaoapp.musically").profileId)
        assertEquals(AppProfileKind.TELEGRAM, AppProfiles.classify("org.telegram.messenger.web").kind)
        assertEquals(AppProfileKind.AI, AppProfiles.classify("com.openai.chatgpt").kind)
        assertEquals(AppProfileKind.AI, AppProfiles.classify("com.google.android.googlequicksearchbox").kind)
        assertEquals(AppProfileKind.BROWSER, AppProfiles.classify("com.android.chrome").kind)
    }

    @Test
    fun activeXrayCaptureWinsAndLeadsToProxyProfile() {
        val info = AppProfiles.classify("com.discord", xrayCaptured = true)
        assertEquals(AppProfileKind.XRAY, info.kind)
        assertEquals("proxy", info.profileId)
        assertEquals("proxy", AppProfiles.managementRoute(info))
        assertEquals("ai", AppProfiles.managementRoute(AppProfiles.classify("com.anthropic.claude")))
        assertEquals("telegram", AppProfiles.managementRoute(AppProfiles.classify("org.telegram.messenger")))
    }

    @Test
    fun unknownAndCaseDoNotInventAWorkingProfile() {
        val u = AppProfiles.classify("com.example.unknown.bank")
        assertEquals(AppProfileKind.UNKNOWN, u.kind)
        assertNull(u.profileId)
        assertEquals("com.discord", AppProfiles.classify(" COM.DISCORD ").packageName)
        assertEquals("apps", AppProfiles.managementRoute(u))
    }
}
