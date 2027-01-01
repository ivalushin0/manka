package app.manka

import app.manka.core.Applier
import app.manka.core.Args
import app.manka.core.NetLists
import app.manka.core.Profiles
import app.manka.core.ProxyConfig
import app.manka.core.Service
import app.manka.core.Services
import app.manka.core.Z1ToZ2
import app.manka.store.KitCleaner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The parts where a mistake does not crash but silently breaks the bypass. */
class CoreLogicTest {

    @Test
    fun ports() {
        assertEquals("80,443,50000:50100", Args.ports("80, 443,50000-50100,abc,443,"))
        assertEquals("", Args.ports("nonsense"))
    }

    @Test
    fun split() {
        assertEquals(listOf("--a=1", "two words", "", "x"), Args.split("--a=1 \"two words\" '' x"))
    }

    /** The module computes the same key with md5sum (lib/engine.sh current_key): the real home networks. */
    @Test
    fun profiles() {
        assertEquals("wifi_172becb8", Profiles.wifiKey("TrapHata"))
        assertEquals("wifi_ca23c420", Profiles.wifiKey("NordFox"))
        assertEquals(Profiles.WIFI, Profiles.parent("wifi_172becb8"))
        assertEquals(Profiles.WIFI, Profiles.parent(Profiles.MOBILE))
        assertNull(Profiles.parent(Profiles.WIFI))
        assertEquals(Profiles.MOBILE, Profiles.keyOf("mobile", "TrapHata"))
        assertEquals("wifi_172becb8", Profiles.keyOf("wifi", "TrapHata"))
        assertEquals(Profiles.WIFI, Profiles.keyOf("wifi", null))
    }

    @Test
    fun mergeServiceStrategies() {
        val main = Services.Part(
            listOf("--lua-init=@a.lua", "--filter-tcp=80,443", "--hostlist-exclude=/x/exclude.txt", "--lua-desync=fake", "--new", "--filter-udp=443", "--lua-desync=fake"),
            "80,443", "443",
        )
        val yt = Services.Scoped(
            "/lists/svc-youtube.txt",
            Services.Part(
                listOf("--lua-init=@a.lua", "--filter-tcp=443", "--hostlist=/kit/list.txt", "--lua-desync=multisplit", "--new", "--filter-udp=50000-50100", "--lua-desync=fake"),
                "443", "443,50000-50100",
            ),
            keepVoice = false,
        )
        val r = Services.merge(main, listOf(yt), excluded = listOf("/lists/svc-youtube.txt"))
        val blocks = r.args.joinToString(" ").split(" --new ")
        // the global option once, at the start
        assertEquals(1, r.args.count { it == "--lua-init=@a.lua" })
        assertEquals("--lua-init=@a.lua", r.args.first())
        // the service first, limited to its own list; its hostless UDP profile (voice/games) dropped
        assertTrue(blocks[0], blocks[0].contains("--hostlist=/lists/svc-youtube.txt") && !blocks[0].contains("/kit/list.txt"))
        assertFalse(r.args.contains("--filter-udp=50000-50100"))
        // the main strategy without the service
        assertTrue(blocks.drop(1).all { it.contains("--hostlist-exclude=/lists/svc-youtube.txt") })
        assertEquals(3, blocks.size)
        assertEquals("443,80", r.tcpPorts)
        assertEquals("443", r.udpPorts)
    }

    @Test
    fun customServices() {
        assertEquals("example.com", Services.normalizeDomain("https://www.Example.com/path?x=1"))
        assertEquals("cdn.example.com", Services.normalizeDomain(" *.CDN.example.com. "))
        assertEquals("example.com", Services.normalizeDomain("example.com:8443"))
        // not hosts: no dot, bad labels, empty
        assertEquals("", Services.normalizeDomain("localhost"))
        assertEquals("", Services.normalizeDomain("bad_host.example"))
        assertEquals("", Services.normalizeDomain(""))
        assertEquals(listOf("a.com", "b.org"), Services.parseDomains("a.com, https://b.org/x\nA.com"))

        val raw = Services.serializeCustom(
            listOf(
                Service("custom-1", "Music", listOf("spotify.com", "scdn.co"), emptyList()),
                // an empty domain list is never saved: there is nothing to scope the strategy to
                Service("custom-2", "Broken", emptyList(), emptyList()),
            ),
        )
        assertEquals("custom-1\tMusic\tspotify.com,scdn.co", raw)
        val parsed = Services.parseCustom(raw)
        assertEquals(1, parsed.size)
        assertEquals("Music", parsed[0].title)
        assertEquals(listOf("spotify.com", "scdn.co"), parsed[0].domains)
        assertEquals("custom-1", Services.byId("custom-1", raw)?.id)
        assertNull(Services.byId("custom-2", raw))
        // meta is one service although the home screen checks Instagram and Facebook separately
        assertEquals("meta", Services.serviceForGroup("instagram")?.id)
        assertEquals("meta", Services.serviceForGroup("facebook")?.id)
        assertEquals("youtube", Services.serviceForGroup("youtube")?.id)
    }

    @Test
    fun mergeBlobNamesAcrossStrategies() {
        fun part(path: String) = Services.Part(
            listOf(
                "--blob=z1_aaaa:@/kits/$path/fake.bin",
                "--filter-tcp=443",
                "--lua-desync=desync:tls_client_hello=z1_aaaa:repeats=2",
            ),
            "443", "443",
        )
        // two kits share the hash name but point at different files, one repeats the same file
        val r = Services.merge(
            main = part("main"),
            services = listOf(
                Services.Scoped("/lists/svc-a.txt", part("a"), keepVoice = false),
                Services.Scoped("/lists/svc-b.txt", part("a"), keepVoice = false),
            ),
            excluded = listOf("/lists/svc-a.txt", "/lists/svc-b.txt"),
        )
        val blobs = r.args.filter { it.startsWith("--blob=") }
        // the main file and one copy of the shared service file; nfqws2 refuses duplicate names
        assertEquals(2, blobs.size)
        assertEquals(blobs.size, blobs.map { it.removePrefix("--blob=").substringBefore(':') }.distinct().size)
        assertEquals(1, blobs.count { it.endsWith("/main/fake.bin") })
        assertEquals(1, blobs.count { it.endsWith("/a/fake.bin") })
        // the shared service file keeps the name, the main kit gets a fresh one
        val blocks = r.args.joinToString(" ").split(" --new ")
        assertTrue(blocks.first { "--hostlist=/lists/svc-a.txt" in it }.contains("tls_client_hello=z1_aaaa:"))
        assertTrue(blocks.first { "--hostlist=/lists/svc-b.txt" in it }.contains("tls_client_hello=z1_aaaa:"))
        assertTrue(blocks.last().contains("tls_client_hello=z1_aaaa_1"))
    }

    @Test
    fun mergeSkipsNoActionProfiles() {
        // YtDisBystro starts its presets with a "leave these hosts alone" profile (netrogat list):
        // scoped to a service it would be the first match and switch the bypass off completely
        val svc = Services.Scoped(
            "/lists/svc-discord.txt",
            Services.Part(
                listOf(
                    "--filter-tcp=80,443", "--hostlist=/kits/List/netrogat.txt", "--new",
                    "--filter-tcp=443", "--hostlist=/kits/List/netrogat.txt", "--lua-desync=fake", "--new",
                    "--filter-udp=443", "--hostlist=/kits/List/netrogat.txt", "--lua-desync=multisplit",
                ),
                "80,443", "443",
            ),
            keepVoice = false,
        )
        val main = Services.Part(listOf("--filter-tcp=443", "--lua-desync=fake"), "443", "443")
        val r = Services.merge(main, listOf(svc), excluded = listOf("/lists/svc-discord.txt"))
        val scoped = r.args.joinToString(" ").split(" --new ").filter { "/lists/svc-discord.txt" in it && !it.contains("exclude") }
        assertEquals(2, scoped.size)
        assertTrue(scoped.all { "--lua-desync=" in it })

        // a strategy without a single action profile leaves the service to the main strategy
        val onlyNoop = Services.Scoped(
            "/lists/svc-x.txt",
            Services.Part(listOf("--filter-tcp=80,443", "--hostlist=/kits/List/netrogat.txt"), "80,443", ""),
            keepVoice = false,
        )
        val r2 = Services.merge(main, listOf(onlyNoop), excluded = listOf("/lists/svc-x.txt"))
        assertFalse(r2.args.any { it == "--hostlist-exclude=/lists/svc-x.txt" })
        assertEquals(0, r2.args.count { it == "--hostlist=/lists/svc-x.txt" })

        // "do not process" is still taken out of the main strategy
        val r3 = Services.merge(main, emptyList(), excluded = listOf("/lists/svc-x.txt"), off = listOf("/lists/svc-x.txt"))
        assertTrue(r3.args.any { it == "--hostlist-exclude=/lists/svc-x.txt" })
    }

    @Test
    fun mergeListOnly() {
        val main = Services.Part(listOf("--filter-tcp=443", "--lua-desync=fake"), "443", "443")
        val r = Services.merge(
            main,
            emptyList(),
            excluded = emptyList(),
            listOnly = listOf("/data/adb/manka/lists/SNZEFL041.txt", "/data/adb/manka/lists/manka-custom.txt"),
        )
        val blocks = r.args.joinToString(" ").split(" --new ")
        assertTrue(blocks.isNotEmpty())
        assertTrue(blocks.all { it.contains("--hostlist=/data/adb/manka/lists/SNZEFL041.txt") })
        assertTrue(blocks.all { it.contains("--hostlist=/data/adb/manka/lists/manka-custom.txt") })
        // empty list-only = process everything but the exclusions, as before
        val r2 = Services.merge(main, emptyList(), excluded = emptyList())
        assertFalse(r2.args.any { it.startsWith("--hostlist=") })
        // safe routing with no installed subscriptions passes a non-matching sink list, so the
        // general profile can never fall back to catch-all processing; explicit service lists remain.
        val svc = Services.Scoped(
            "/lists/svc-youtube.txt",
            Services.Part(listOf("--filter-tcp=443", "--lua-desync=fake"), "443", "443"),
            keepVoice = false,
        )
        val r3 = Services.merge(
            main,
            listOf(svc),
            excluded = listOf("/lists/svc-youtube.txt"),
            off = listOf("/lists/svc-youtube.txt"),
            listOnly = listOf("/lists/manka-none.txt"),
        )
        val blocks3 = r3.args.joinToString(" ").split(" --new ")
        assertEquals(2, blocks3.size)
        assertTrue(blocks3[0].contains("--hostlist=/lists/svc-youtube.txt"))
        assertFalse(blocks3[0].contains("--hostlist=/lists/manka-none.txt"))
        assertTrue(blocks3[1].contains("--hostlist=/lists/manka-none.txt"))
        assertTrue(blocks3[1].contains("--hostlist-exclude=/lists/svc-youtube.txt"))
    }

    @Test
    fun netLists() {        assertTrue(NetLists.DEFAULT.complete)
        assertEquals(ProxyConfig.GEMINI_DOMAINS, NetLists.DEFAULT.geminiDomains)
        assertEquals("pclead.co.uk", NetLists.DEFAULT.tgwsCfDomains.first())
        // malformed entries are dropped, an emptied list rejects the whole download
        val parsed = NetLists.parse(
            """{"version":3,"meta_nets":["31.13.24.0/21","; rm -rf /"],"meta_edges":["57.144.249.32"],
               "tgws_dc_ips":["2:149.154.167.220"],"tgws_cf_domains":["good.example","Bad Domain!"],
               "gemini_domains":["gemini.google.com","bad domain"]}""",
        )
        assertNotNull(parsed)
        assertEquals(listOf("31.13.24.0/21"), parsed!!.metaNets)
        assertEquals(listOf("good.example"), parsed.tgwsCfDomains)
        assertEquals(listOf("gemini.google.com"), parsed.geminiDomains)
        assertNull(NetLists.parse("""{"version":2,"meta_nets":[],"meta_edges":["1.1.1.1"],"tgws_dc_ips":["2:1.1.1.1"],"gemini_domains":["a.b"]}"""))
        assertNull(NetLists.parse("not json"))
    }

    /** net/manka-net.json is what phones download: it must parse and not be older than the built-in lists. */
    @Test
    fun netListsFileInRepo() {
        val f = listOf(File("../net/manka-net.json"), File("net/manka-net.json")).first { it.exists() }
        val lists = NetLists.parse(f.readText())
        assertNotNull("net/manka-net.json does not parse or misses a list", lists)
        assertTrue(lists!!.version >= NetLists.DEFAULT.version)
    }

    @Test
    fun kitCleaner() {
        val kit = Files.createTempDirectory("kit").toFile()
        fun put(path: String, text: String = "x") = File(kit, path).apply { parentFile?.mkdirs(); writeText(text) }
        put("general.json", """{"startup_string":"--hostlist=%LISTS%list-general.txt --dpi-desync-fake-quic=%BIN%quic_1.bin"}""")
        put("lists/list-general.txt")
        put("bak/list-general.txt")
        put("bin/quic_1.bin")
        put("bin/quic_2.bin")
        put("bin/WinDivert64.sys")
        put("utils/test zapret.ps1")
        put("hosts")
        put("README.md")
        put("LICENSE.txt")
        KitCleaner.clean(kit)
        val left = kit.walk().filter { it.isFile }.map { it.relativeTo(kit).invariantSeparatorsPath }.toSet()
        assertEquals(setOf("general.json", "lists/list-general.txt", "bin/quic_1.bin", "README.md", "LICENSE.txt"), left)
        KitCleaner.keepMetaOnly(kit)
        val meta = kit.walk().filter { it.isFile }.map { it.relativeTo(kit).invariantSeparatorsPath }.toSet()
        assertEquals(setOf("general.json", "README.md", "LICENSE.txt"), meta)
        kit.deleteRecursively()
    }

    @Test
    fun z1ToZ2DupAvoidsEmptyHandshakeOnHttp() {
        val r = Z1ToZ2.convert(
            listOf(
                "--filter-tcp=80",
                "--dpi-desync=fake,multisplit",
                "--dpi-desync-fooling=md5sig",
                "--dup=2",
                "--dup-fooling=md5sig",
                "--dup-cutoff=n3",
            ),
        )
        assertEquals(emptyList<String>(), r.errors)
        val sendIdx = r.args.indexOfFirst { it.startsWith("--lua-desync=send:") }
        assertTrue("expected --lua-desync=send", sendIdx > 1)
        assertEquals("--out-range=<n3", r.args[sendIdx - 1])
        assertEquals("--payload=known", r.args[sendIdx - 2])

        // --dpi-desync-any-protocol or --dup-replace still keeps --payload=all
        val rAny = Z1ToZ2.convert(
            listOf("--filter-udp=1024-65535", "--dpi-desync=fake", "--dpi-desync-any-protocol=1", "--dup=2", "--dup-cutoff=n3"),
        )
        val sendAnyIdx = rAny.args.indexOfFirst { it.startsWith("--lua-desync=send:") }
        assertEquals("--payload=all", rAny.args[sendAnyIdx - 2])

        val rRep = Z1ToZ2.convert(
            listOf("--filter-tcp=80", "--dpi-desync=fake", "--dup=2", "--dup-replace=1", "--dup-cutoff=n3"),
        )
        val sendRepIdx = rRep.args.indexOfFirst { it.startsWith("--lua-desync=send:") }
        assertEquals("--payload=all", rRep.args[sendRepIdx - 2])
    }

    @Test
    fun defaultExcludeCoversSamsungFota() {
        val hosts = Applier.DEFAULT_EXCLUDE.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        assertTrue("ospserver.net" in hosts)
        assertTrue("samsungdm.com" in hosts)
        assertTrue("samsungdms.net" in hosts)
    }
}
