package app.manka.autoselect

import androidx.annotation.StringRes
import app.manka.R
import app.manka.core.Service
import app.manka.core.Services
import app.manka.store.Http
import app.manka.store.KitLoader
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * [engine] false: the group is not served by the DPI engine, so it must not be used to select or
 * judge a strategy (Telegram goes only through TG WS Proxy).
 */
data class TargetGroup(val id: String, @StringRes val title: Int, val urls: List<String>, val engine: Boolean = true)

object Targets {
    val groups = listOf(
        TargetGroup(
            // Measured on two networks (TrapHata / Tele2 LTE), hosts that are dead without the bypass
            // and answer through it: i.ytimg.com was dropped because no strategy opened it on either.
            "youtube", R.string.group_youtube,
            listOf(
                "https://www.youtube.com/",
                "https://www.googlevideo.com/",
                "https://yt3.ggpht.com/",
                "https://redirector.googlevideo.com/report_mapping",
                "https://youtubei.googleapis.com/",
                "https://m.youtube.com/",
                "https://youtube.googleapis.com/",
                "https://yt3.googleusercontent.com/",
            ),
        ),
        TargetGroup(
            "discord", R.string.group_discord,
            listOf(
                "https://discord.com/",
                "https://gateway.discord.gg/",
                "https://cdn.discordapp.com/",
                "https://discordapp.com/",
                "https://media.discordapp.net/",
            ),
        ),
        TargetGroup(
            "general", R.string.group_general,
            listOf(
                "https://rutracker.org/",
                // www.facebook.com lives in the dedicated "facebook" group; keeping it here too made
                // the general score count the same host twice. Instagram/Facebook are still separate.
                "https://x.com/",
                "https://www.linkedin.com/",
                "https://proton.me/",
            ),
        ),
        TargetGroup(
            "instagram", R.string.group_instagram,
            // i.instagram.com / *.cdninstagram.com are blocked by address on Tele2 (no strategy opens
            // them, see ServiceCheck.STATUS_HOSTS which keeps i.instagram.com to tell the app is down);
            // the hosts below answered through the bypass on both measured networks, so a selection can
            // reach its 90 % stop instead of walking all 53 candidates.
            listOf(
                "https://www.instagram.com/",
                "https://about.instagram.com/",
                "https://graph.facebook.com/",
                "https://b-graph.facebook.com/",
            ),
        ),
        TargetGroup(
            "facebook", R.string.group_facebook,
            listOf(
                "https://www.facebook.com/",
                "https://m.facebook.com/",
                "https://graph.facebook.com/",
                "https://b-graph.facebook.com/",
                "https://static.xx.fbcdn.net/",
                "https://scontent.xx.fbcdn.net/",
            ),
        ),
        TargetGroup(
            "tiktok", R.string.group_tiktok,
            // m.tiktok.com is blocked by address even through the bypass on TrapHata, the rest answers
            listOf(
                "https://www.tiktok.com/",
                "https://www.tiktokv.com/",
                "https://api16-normal-c-useast1a.tiktokv.com/",
                "https://p16-sign-va.tiktokcdn.com/",
                "https://v16m.tiktokcdn.com/",
            ),
        ),
        TargetGroup(
            "cdn", R.string.group_cdn,
            listOf(
                "https://cdnjs.cloudflare.com/ajax/libs/jquery/3.7.1/jquery.min.js",
                "https://speed.cloudflare.com/__down?bytes=65536",
                "https://www.cloudflare.com/",
            ),
        ),
        TargetGroup(
            "telegram", R.string.group_telegram,
            listOf(
                "https://web.telegram.org/",
                "https://telegram.org/",
                "https://t.me/",
            ),
            engine = false,
        ),
        TargetGroup(
            "gplay", R.string.group_gplay,
            listOf(
                "https://redirector.gvt1.com/",
                "https://play.googleapis.com/",
                "https://android.clients.google.com/",
            ),
            engine = false,
        ),
        TargetGroup(
            "gphotos", R.string.group_gphotos,
            listOf(
                "https://photos.fife.usercontent.google.com/",
                "https://lh3.googleusercontent.com/",
                "https://video-downloads.googleusercontent.com/",
                "https://photos.google.com/",
            ),
            engine = false,
        ),
    )

    /** Hosts from hyperion-cs "TCP 16-20" DPI checker suite (the one CDPIUI uses), best effort. */
    suspend fun dpiSuite(): List<String> = runCatching {
        KitLoader.json.parseToJsonElement(Http.text("https://hyperion-cs.github.io/dpi-checkers/ru/tcp-16-20/suite.v2.json"))
            .jsonArray.mapNotNull { it.jsonObject["host"]?.jsonPrimitive?.contentOrNull }
            .map { "https://$it/" }
    }.getOrDefault(emptyList())

    fun parseCustom(text: String): List<String> = text.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it/" }
        .distinct()

    /**
     * Test URLs of a service: its own target groups, or the roots of its first domains for a
     * user-added service (there are no curated app hosts for it).
     */
    fun forService(service: Service): List<String> =
        groups.filter { it.id in service.targetGroups }.flatMap { it.urls }
            .ifEmpty { Services.cleanTargets(service.targets) }
            .ifEmpty { service.domains.take(6).map { "https://$it/" } }
}
