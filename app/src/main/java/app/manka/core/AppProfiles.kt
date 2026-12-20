package app.manka.core

/** How an Android package is handled by Manka. No automation is attached implicitly. */
enum class AppProfileKind { SERVICE, TELEGRAM, AI, XRAY, BROWSER, UNKNOWN }

/**
 * Static package → Manka profile mapping. It describes where the user can manage the app, not
 * whether the app is currently reachable: dynamic status must come from the real service check.
 */
data class AppProfileInfo(
    val packageName: String,
    val kind: AppProfileKind,
    /** Existing service/group id, or null for AI/Xray/browser/unknown. */
    val profileId: String? = null,
    val title: String = "",
)

object AppProfiles {
    private val exact: Map<String, AppProfileInfo> = buildMap {
        fun add(kind: AppProfileKind, profile: String?, title: String, vararg pkgs: String) {
            for (p in pkgs) put(p, AppProfileInfo(p, kind, profile, title))
        }
        add(AppProfileKind.SERVICE, "discord", "Discord", "com.discord", "com.discord.dev", "com.discord.beta")
        add(AppProfileKind.SERVICE, "youtube", "YouTube", "com.google.android.youtube", "com.google.android.apps.youtube.music")
        add(AppProfileKind.SERVICE, "instagram", "Instagram", "com.instagram.android", "com.instagram.barcelona", "com.instagram.lite")
        add(AppProfileKind.SERVICE, "facebook", "Facebook", "com.facebook.katana", "com.facebook.lite", "com.facebook.wakizashi")
        add(AppProfileKind.SERVICE, "tiktok", "TikTok", "com.zhiliaoapp.musically", "com.zhiliaoapp.musically.go", "com.ss.android.ugc.trill")
        add(
            AppProfileKind.TELEGRAM, null, "Telegram",
            "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus", "org.thunderdog.challegram",
        )
        add(
            AppProfileKind.AI, null, "AI Smart DNS",
            "com.openai.chatgpt", "com.anthropic.claude", "com.google.android.apps.bard", "com.google.android.googlequicksearchbox",
            "ai.perplexity.app.android", "com.microsoft.copilot", "ai.x.grok", "com.deepseek.chat", "com.rx.geminipro",
        )
        add(
            AppProfileKind.BROWSER, null, "Browser",
            "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "org.mozilla.firefox", "org.mozilla.firefox_beta",
            "com.microsoft.emmx", "com.brave.browser", "com.sec.android.app.sbrowser", "org.chromium.chrome", "com.yandex.browser",
        )
    }

    private val prefixes = listOf(
        "com.google.android.youtube" to AppProfileInfo("", AppProfileKind.SERVICE, "youtube", "YouTube"),
        "com.instagram.android" to AppProfileInfo("", AppProfileKind.SERVICE, "instagram", "Instagram"),
        "com.facebook.katana" to AppProfileInfo("", AppProfileKind.SERVICE, "facebook", "Facebook"),
        "com.zhiliaoapp.musically" to AppProfileInfo("", AppProfileKind.SERVICE, "tiktok", "TikTok"),
        "org.telegram." to AppProfileInfo("", AppProfileKind.TELEGRAM, null, "Telegram"),
        "org.telegram.messenger" to AppProfileInfo("", AppProfileKind.TELEGRAM, null, "Telegram"),
    )

    /**
     * @param xrayCaptured package is in the active Xray proxy app set. Xray intercepts the whole
     * selected UID, so its route is shown first even when the app also has a service profile.
     */
    fun classify(packageName: String, xrayCaptured: Boolean = false): AppProfileInfo {
        val pkg = packageName.trim().lowercase()
        if (xrayCaptured) return AppProfileInfo(pkg, AppProfileKind.XRAY, "proxy", "Xray · ключ пользователя")
        exact[pkg]?.let { return it.copy(packageName = pkg) }
        val p = prefixes.firstOrNull { pkg.startsWith(it.first) }?.second
        if (p != null) return p.copy(packageName = pkg)
        // Unknown packages stay honestly unknown. The label comes from PackageManager in the UI.
        return AppProfileInfo(pkg, AppProfileKind.UNKNOWN, null, "")
    }

    /** Existing tab/screen that owns configuration for the mapped profile. Unknown stays on Apps. */
    fun managementRoute(info: AppProfileInfo): String = when (info.kind) {
        AppProfileKind.AI -> "ai"
        AppProfileKind.TELEGRAM -> "telegram"
        AppProfileKind.XRAY -> "proxy"
        AppProfileKind.SERVICE -> "services"
        AppProfileKind.BROWSER, AppProfileKind.UNKNOWN -> "apps"
    }
}
