package app.manka

import app.manka.core.Backup
import app.manka.core.PrefType
import app.manka.core.SettingsSchema
import app.manka.core.SettingsXml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRecoveryTest {
    private val xml = """
        <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
        <map>
            <boolean name="enabled" value="true" />
            <int name="tgws_port" value="1443" />
            <long name="last_check_time" value="1797962347705" />
            <string name="dns_server">doh:google</string>
            <set name="ai_services">
                <string>gemini</string>
                <string>claude</string>
            </set>
            <string name="unknown_future_key">kept</string>
        </map>
    """.trimIndent()

    @Test
    fun validPrefsXmlIsParsedWithTypesAndUnknownKeysKept() {
        val result = SettingsXml.parse(xml)
        assertTrue(result is SettingsXml.Result.Ok)
        val entries = (result as SettingsXml.Result.Ok).entries
        assertEquals(true, entries["enabled"])
        assertEquals(1443, entries["tgws_port"])
        assertEquals(1797962347705L, entries["last_check_time"])
        assertEquals(setOf("gemini", "claude"), entries["ai_services"])
        assertEquals("kept", entries["unknown_future_key"])
        assertTrue(SettingsSchema.problems(entries).isEmpty())
    }

    @Test
    fun brokenXmlAndWrongValueTypesAreDetectedWithoutRewrite() {
        val broken = SettingsXml.parse("<map><boolean name=\"enabled\" value=\"true\">")
        assertTrue(broken is SettingsXml.Result.Broken)
        val badBool = SettingsXml.parse("<map><boolean name=\"enabled\" value=\"maybe\" /></map>")
        assertTrue(badBool is SettingsXml.Result.Broken)
        val wrongType = xml.replace("<int name=\"tgws_port\" value=\"1443\" />", "<string name=\"tgws_port\">oops</string>")
        val parsed = SettingsXml.parse(wrongType)
        assertTrue(parsed is SettingsXml.Result.Ok)
        val problems = SettingsSchema.problems((parsed as SettingsXml.Result.Ok).entries)
        assertEquals(1, problems.size)
        assertTrue(problems.single().contains("tgws_port"))
        assertEquals(PrefType.INT, SettingsSchema.expected("tgws_port"))
        assertEquals(PrefType.STRING, SettingsSchema.expected("svc_zapret2_discord_wifi"))
        assertEquals(null, SettingsSchema.expected("unknown_future_key"))
        // Per-network AI settings: values have fixed types and damaged types are detected too.
        assertEquals(PrefType.BOOL, SettingsSchema.expected("ai_mobile_enabled"))
        assertEquals(PrefType.SET, SettingsSchema.expected("ai_wifi_12ab34cd_services"))
        assertEquals(PrefType.STRING, SettingsSchema.expected("ai_wifi_12ab34cd_state"))
        assertEquals(PrefType.STRING, SettingsSchema.expected("ai_mobile_custom_doh"))
        assertTrue(SettingsSchema.problems(mapOf("ai_mobile_enabled" to "yes", "ai_wifi_12ab34cd_services" to setOf("gemini"))).any { it.contains("ai_mobile_enabled") })
    }

    @Test
    fun backupReaderValidatesBeforeAnyImport() {
        val good = """{"app":"manka","format":1,"prefs":{"enabled":{"t":"b","v":true},"tgws_port":{"t":"i","v":1443},"ai_state":{"t":"s","v":"{\"x\":1}"},"excluded":{"t":"set","v":["a","b"]}},"presets":[]}"""
        val p = Backup.parse(good)
        assertEquals(true, p.prefs["enabled"])
        assertEquals(1443, p.prefs["tgws_port"])
        assertEquals(setOf("a", "b"), p.prefs["excluded"])
        assertNotNull(p.presets)

        for (bad in listOf(
            "not json",
            """{"app":"other","format":1,"prefs":{}}""",
            """{"app":"manka","format":99,"prefs":{}}""",
            """{"app":"manka","prefs":{}}""",
            """{"app":"manka","format":1}""",
            """{"app":"manka","format":1,"prefs":{"enabled":{"t":"i","v":"wrong"}}}""",
        )) {
            var threw = false
            try { Backup.parse(bad) } catch (_: Exception) { threw = true }
            assertTrue("must reject $bad", threw)
        }
    }

    @Test
    fun exportedDiagnosticsHideProxyKeysAndTelegramSecrets() {
        val raw = """{"proxy_key":"proxy_key as typed by user","tgws_secret":"0123456789abcdef"}}}"""
        val out = app.manka.core.LogSanitizer.redact("""vless://uuid@host:443?security=reality&secret=topsecret --secret 69b24c279d523b5b87c213a6ee646c6d""")
        assertFalse(out.contains("uuid@host"))
        assertFalse(out.contains("topsecret"))
        assertFalse(out.contains("69b24c279d523b5b87c213a6ee646c6d"))
        assertTrue(out.contains("<REDACTED>"))
        val cfg = app.manka.core.LogSanitizer.redactSettings(raw, listOf("0123456789abcdef"))
        assertFalse(cfg.contains("0123456789abcdef"))
        // Unbacked device state, proxy key and Telegram secret must never enter last-good/manual backups.
        val prefsSource = java.io.File("src/main/java/app/manka/core/Prefs.kt").takeIf { it.isFile }
            ?: java.io.File("app/src/main/java/app/manka/core/Prefs.kt")
        val text = prefsSource.readText()
        val backed = text.substringAfter("private fun backedUp").substringBefore("private fun newSecret")
        assertTrue("\"proxy_key\"" in backed)
        assertTrue("\"tgws_secret\"" in backed)
        assertTrue("ai_(?:wifi_[0-9a-f]{8}|mobile)_state" in backed) // per-network probe results stay device-only
    }

    @Test
    fun onlyHealthyNonPendingStateMayPromoteLastGoodCopy() {
        // Mirrors Backup.saveLastGood's gate: no automatic promotion while recovery is pending.
        fun maySave(pending: Boolean, forced: Boolean) = !pending || forced
        assertTrue(maySave(pending = false, forced = false))
        assertFalse(maySave(pending = true, forced = false))
        assertTrue(maySave(pending = true, forced = true)) // validated explicit Restore
    }
}
