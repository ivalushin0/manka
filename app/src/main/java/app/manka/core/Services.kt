package app.manka.core

/**
 * Per-service strategies for zapret / zapret2: every service can get its own strategy, limited to
 * the service's domains, while the main strategy of the profile handles everything else.
 */
data class Service(
    val id: String,
    val title: String,
    /** Hostlist of the service (subdomains match too). */
    val domains: List<String>,
    /** Auto selection target groups (see Targets) that check the service. */
    val targetGroups: List<String>,
    /** Keep hostname-less UDP profiles (voice) of the service strategy. */
    val keepVoice: Boolean = false,
    /** User-discovered HTTP(S) targets; when empty a custom service checks roots of its domains. */
    val targets: List<String> = emptyList(),
    /** Android packages whose traffic can be handled by the per-service ByeDPI helper (`playdpi`). */
    val packages: Set<String> = emptySet(),
    /** Subset of CDN hosts that `playdpi` applies ByeDPI desync to (leaving billing/auth APIs direct). */
    val playHosts: List<String> = emptyList(),
    /** Default preset id when the user has not explicitly configured this service (null = main strategy). */
    val defaultPresetId: String? = null,
)

object Services {
    /** Stored instead of a preset id: the service is not processed at all. */
    const val OFF = "off"

    val all = listOf(
        Service(
            "youtube", "YouTube",
            listOf(
                "youtube.com", "youtu.be", "youtube-nocookie.com", "youtubekids.com", "googlevideo.com",
                "ytimg.com", "ggpht.com", "youtubei.googleapis.com", "youtube.googleapis.com",
                "youtubeembeddedplayer.googleapis.com", "yt3.googleusercontent.com", "jnn-pa.googleapis.com",
                "wide-youtube.l.google.com", "youtube-ui.l.google.com", "yt-video-upload.l.google.com", "ytimg.l.google.com",
            ),
            listOf("youtube"),
        ),
        Service(
            "meta", "Instagram / Facebook",
            listOf(
                "instagram.com", "cdninstagram.com", "instagr.am", "ig.me", "igsonar.com", "igcdn.com",
                "facebook.com", "facebook.net", "fbcdn.net", "fb.com", "fb.me", "fbsbx.com", "messenger.com",
                "threads.net", "threads.com",
            ),
            listOf("instagram", "facebook"),
        ),
        Service(
            "tiktok", "TikTok",
            listOf(
                "tiktok.com", "tiktokv.com", "tiktokcdn.com", "tiktokcdn-us.com", "tiktokcdn-eu.com", "ttwstatic.com",
                "tiktokw.us", "byteoversea.com", "byteoversea.net", "ibytedtos.com", "ibyteimg.com", "ipstatp.com",
                "muscdn.com", "musical.ly", "tiktokd.org", "tiktokd.net", "tik-tokapi.com",
            ),
            listOf("tiktok"),
        ),
        Service(
            "discord", "Discord",
            listOf(
                "discord.com", "discord.gg", "discord.app", "discord.co", "discord.dev", "discord.gift", "discord.new",
                "discord.media", "discordapp.com", "discordapp.net", "discordcdn.com", "discordstatus.com", "dis.gd",
                "discord-attachments-uploads-prd.storage.googleapis.com",
            ),
            listOf("discord"),
            keepVoice = true,
        ),
        Service(
            "gplay", "Google Play",
            listOf(
                "gvt1.com", "gvt2.com", "gvt3.com", "play.googleapis.com",
                "android.clients.google.com", "googlevideo.com",
            ),
            listOf("gplay"),
            packages = setOf("com.android.vending", "com.android.providers.downloads"),
            playHosts = listOf("gvt1.com", "googlevideo.com"),
            defaultPresetId = Strategies.PLAY_DEFAULT_ID,
        ),
        Service(
            "gphotos", "Google Photos",
            listOf(
                "photos.google.com", "photos.fife.usercontent.google.com",
                "lh3.googleusercontent.com", "video-downloads.googleusercontent.com",
                "googleusercontent.com", "googlevideo.com",
            ),
            listOf("gphotos"),
            packages = setOf("com.google.android.apps.photos"),
            playHosts = listOf("googleusercontent.com", "photos.fife.usercontent.google.com", "googlevideo.com"),
            defaultPresetId = Strategies.PLAY_DEFAULT_ID,
        ),
    )

    /** Id prefix of a service the user added on the Services screen. */
    const val CUSTOM = "custom-"

    /** Built-in services plus the user's own ones (see [parseCustom]). */
    fun withCustom(raw: String): List<Service> = all + parseCustom(raw)

    fun byId(id: String?, customRaw: String = ""): Service? = withCustom(customRaw).firstOrNull { it.id == id }

    /** The home screen checks Instagram and Facebook separately; both belong to the "meta" service. */
    fun serviceForGroup(id: String, customRaw: String = ""): Service? = byId(
        when (id) {
            "instagram", "facebook" -> "meta"
            else -> id
        },
        customRaw,
    )

    fun isCustom(s: Service) = s.id.startsWith(CUSTOM)

    fun newCustomId() = CUSTOM + java.util.UUID.randomUUID().toString().take(8)

    /**
     * A user service is one line: id<TAB>title<TAB>comma separated domains. A tab and a comma
     * cannot appear in a host name, so the format needs no JSON and stays readable for backups.
     */
    fun parseCustom(raw: String): List<Service> = raw.lineSequence().mapNotNull { line ->
        val parts = line.split('\t')
        if (parts.size < 3) return@mapNotNull null
        val id = parts[0].trim()
        val title = parts[1].trim()
        val domains = parts[2].split(',').map(::normalizeDomain).filter { it.isNotEmpty() }.distinct()
        if (!id.startsWith(CUSTOM) || title.isEmpty() || domains.isEmpty()) null
        else Service(id, title, domains, emptyList(), targets = if (parts.size >= 4) cleanTargets(parts[3].split(' ')) else emptyList())
    }.distinctBy { it.id }.toList()

    /** Keeps only bounded http(s) targets, de-duplicated in input order. */
    fun cleanTargets(raw: List<String>): List<String> = raw.asSequence()
        .map { it.trim() }
        .filter { it.length in 8..500 && (it.startsWith("https://") || it.startsWith("http://")) && ' ' !in it && '\t' !in it && '\n' !in it }
        .distinct().take(40).toList()

    fun serializeCustom(services: List<Service>): String = services
        .filter { it.id.startsWith(CUSTOM) && it.title.isNotBlank() && it.domains.isNotEmpty() }
        .joinToString("\n") { s ->
            val base = s.id + "\t" + s.title.replace('\t', ' ').replace('\n', ' ') + "\t" + s.domains.joinToString(",")
            if (s.targets.isEmpty()) base else base + "\t" + cleanTargets(s.targets).joinToString(" ")
        }

    /** "https://www.Example.com/path" -> "example.com"; "" when the input is not a host name. */
    fun normalizeDomain(input: String): String {
        var s = input.trim().lowercase()
        if (s.isEmpty()) return ""
        s = s.substringAfter("://", s)
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.removePrefix("*.").removePrefix(".").removeSuffix(".")
        // a port is not part of a hostlist entry; IPv6 is not supported by the domain lists anyway
        s = s.substringBefore(':')
        s = s.removePrefix("www.")
        if (s.isEmpty() || '.' !in s || s.length > 253) return ""
        val label = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
        if (!s.split('.').all { it.length <= 63 && label.matches(it) }) return ""
        return s
    }

    /** Splits free-form input (lines, commas, spaces) into valid, unique domains. */
    fun parseDomains(text: String): List<String> =
        text.split(Regex("[\\s,;]+")).map(::normalizeDomain).filter { it.isNotEmpty() }.distinct()

    fun listPath(id: String) = "${Paths.LISTS}/svc-$id.txt"

    fun listContent(s: Service) = s.domains.joinToString("\n", postfix = "\n")

    // ------------------------------------------------------------------ Discord voice (UDP)

    const val VOICE_PORTS = "19294:19344,50000:50100"

    /** Profile for Discord voice / STUN (the same idea as Flowseal's configs). */
    fun voiceArgs(engine: Engine): List<String> = when (engine) {
        Engine.ZAPRET -> listOf(
            "--filter-udp=19294-19344,50000-50100", "--filter-l7=discord,stun",
            "--dpi-desync=fake", "--dpi-desync-repeats=6",
        )
        Engine.ZAPRET2 -> listOf(
            "--filter-udp=19294-19344,50000-50100", "--filter-l7=discord,stun",
            "--payload=discord_ip_discovery,stun",
            "--lua-desync=fake:blob=0x00000000000000000000000000000000:repeats=6",
        )
        Engine.BYEDPI -> emptyList()
    }

    // ------------------------------------------------------------------ merging command lines

    data class Part(val args: List<String>, val tcpPorts: String, val udpPorts: String)

    /** A service strategy limited to the hostlist at [list]. */
    data class Scoped(val list: String, val part: Part, val keepVoice: Boolean)

    /** Options that select traffic by host / address: replaced by the service hostlist. */
    private val SCOPE = listOf(
        "--hostlist=", "--hostlist-domains=", "--hostlist-exclude=", "--hostlist-exclude-domains=",
        "--hostlist-auto=", "--hostlist-auto-", "--ipset=", "--ipset-ip=", "--ipset-exclude=", "--ipset-exclude-ip=",
    )

    /** Options that are global for the whole process and must appear once. */
    private val GLOBAL = listOf(
        "--blob=", "--lua-init=", "--ctrack-timeouts=", "--ctrack-disable", "--ipcache-lifetime=",
        "--ipcache-hostname", "--writeable",
    )

    /**
     * Options that actually modify packets. A kit profile with none of them is a deliberate
     * "leave these hosts alone" entry (YtDisBystro's netrogat list), and scoping it to a service
     * would switch the bypass off for that whole service — the first matching profile wins.
     */
    private fun isAction(a: String) =
        a.startsWith("--dpi-desync") || a.startsWith("--lua-desync") || a == "--copy" ||
            a.startsWith("--copy") || a == "--drop" || a.startsWith("--drop")

    private fun hasAction(block: List<String>) = block.any { isAction(it) }

    private fun isScope(a: String) = SCOPE.any { a.startsWith(it) }
    private fun isGlobal(a: String) = GLOBAL.any { a == it || a.startsWith(it) }

    /** Ports a set of profiles needs for [proto]; a profile without any port filter needs [fallback]. */
    private fun portsOf(blocks: List<List<String>>, proto: String, fallback: String): String =
        Args.ports(
            blocks.mapNotNull { b ->
                b.firstOrNull { it.startsWith("--filter-$proto=") }?.substringAfter('=')
                    ?: fallback.takeIf { b.none { it.startsWith("--filter-tcp=") || it.startsWith("--filter-udp=") } }
            }.joinToString(","),
        )

    private fun blocks(args: List<String>): List<List<String>> {
        val out = mutableListOf<MutableList<String>>(mutableListOf())
        for (a in args) if (a == "--new") out += mutableListOf<String>() else out.last() += a
        return out.filter { b -> b.any { !isGlobal(it) } }
    }

    /** UDP-only profile for ports other than 443 without any host filter: voice, games. */
    private fun isHostless(block: List<String>): Boolean {
        if (block.any { isScope(it) }) return false
        if (block.any { it.startsWith("--filter-tcp=") }) return false
        val udp = block.firstOrNull { it.startsWith("--filter-udp=") } ?: return false
        return udp.substringAfter('=').split(',').none { it == "443" }
    }

    /**
     * Services first (limited to their hostlists), then [main] with every service in [excluded]
     * taken out. nfqws uses the first matching profile, so the order matters. Lists in [off]
     * ("do not process this service") are always taken out of the main strategy.
     */
    fun merge(
        main: Part?,
        services: List<Scoped>,
        excluded: List<String>,
        extra: List<List<String>> = emptyList(),
        off: List<String> = emptyList(),
        /** list-only mode: only hosts in these lists are processed; empty = process everything else */
        listOnly: List<String> = emptyList(),
    ): Part {
        val globals = LinkedHashSet<String>()
        val out = mutableListOf<List<String>>()
        fun collectGlobals(args: List<String>) = args.filter { isGlobal(it) }.forEach { globals += it }

        // nfqws2 keeps blob names in one global namespace. Two kits often ship the same file
        // under the same hash name, and the engine exits at startup on a duplicate. An identical
        // definition is reused; a different file under a taken name is renamed together with its
        // references inside that strategy (they look like "tls_client_hello=z1_...").
        val blobs = HashMap<String, String>()
        val blobByValue = HashMap<String, String>()
        var blobSeq = 0
        fun blobName(name: String, value: String): String {
            blobByValue[value]?.let { return it }
            val unique = if (name !in blobs) name else {
                var n: String
                do {
                    blobSeq++
                    n = "${name}_$blobSeq"
                } while (n in blobs)
                n
            }
            blobs[unique] = value
            blobByValue[value] = unique
            return unique
        }
        fun prepare(args: List<String>): List<String> {
            val rename = LinkedHashMap<String, String>()
            for (a in args) {
                if (!a.startsWith("--blob=")) continue
                val def = a.removePrefix("--blob=")
                val name = def.substringBefore(':', "")
                if (name.isEmpty()) continue
                rename[name] = blobName(name, def.substringAfter(':', ""))
            }
            if (rename.all { (old, new) -> old == new }) return args
            return args.map { a ->
                var r = a
                for ((old, new) in rename) if (old != new) {
                    r = r.replace(Regex("(?<![A-Za-z0-9_])${Regex.escape(old)}(?![A-Za-z0-9_])"), new)
                }
                r
            }
        }

        val svcTcp = mutableListOf<String>()
        val svcUdp = mutableListOf<String>()
        for (s in services) {
            val prepared = prepare(s.part.args)
            collectGlobals(prepared)
            val kept = mutableListOf<List<String>>()
            for (b in blocks(prepared)) {
                val body = b.filter { !isGlobal(it) }
                // a "leave these hosts alone" profile cannot be scoped to a service: it would be the
                // first match for the service and switch the bypass off for it entirely
                if (!hasAction(body)) continue
                if (isHostless(body)) {
                    if (s.keepVoice) kept += body
                    continue
                }
                kept += body.filter { !isScope(it) } + "--hostlist=${s.list}"
            }
            out += kept
            // ports of the profiles that are left, not the whole preset (a game filter adds 444-65535)
            svcTcp += portsOf(kept, "tcp", s.part.tcpPorts)
            svcUdp += portsOf(kept, "udp", s.part.udpPorts).split(',').filter { it != "443" || "443" in s.part.udpPorts.split(',') }.joinToString(",")
        }
        if (main != null) {
            // a service whose strategy gave no usable profile at all must keep the main strategy,
            // so only the hostlists that really appear above are taken out of the main blocks
            val scoped = out.flatten().filter { it.startsWith("--hostlist=") }
                .map { it.removePrefix("--hostlist=") }.toSet()
            val keep = (excluded.filter { it in scoped } + off).distinct()
            val prepared = prepare(main.args)
            collectGlobals(prepared)
            for (b in blocks(prepared)) {
                out += b.filter { !isGlobal(it) } + keep.map { "--hostlist-exclude=$it" } +
                    listOnly.map { "--hostlist=$it" }
            }
        }
        out += extra.filter { it.isNotEmpty() }

        val args = globals.toList() + out.flatMapIndexed { i, b -> if (i == 0) b else listOf("--new") + b }
        val tcp = Args.ports((svcTcp + listOfNotNull(main?.tcpPorts)).joinToString(","))
        val udp = Args.ports((svcUdp + listOfNotNull(main?.udpPorts)).joinToString(","))
        return Part(args, tcp, udp)
    }
}
