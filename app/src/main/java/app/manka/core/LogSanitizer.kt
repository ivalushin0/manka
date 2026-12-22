package app.manka.core

/** Redacts secrets from exported diagnostics. Works on any text, so reports/logs can be shared safely. */
object LogSanitizer {
    private val patterns = listOf(
        // scheme://user:password@host or query keys carrying secrets
        Regex("""(?i)((?:vless|vmess|trojan|ss|ssr|hysteria2?|hy2|tuic|wireguard|vpn|xray)://)([^\s"'<>]+)""") to "$1<REDACTED>",
        Regex("""(?i)((?:password|passwd|secret|token|access[_-]?token|refresh[_-]?token|authorization|proxy[_-]?key|tgws[_-]?secret|api[_-]?key|private[_-]?key)\s*[=:]\s*)([^\s,;]+)""") to "$1<REDACTED>",
        Regex("""(?i)(Bearer\s+)([A-Za-z0-9._~+/=-]{8,})""") to "$1<REDACTED>",
        Regex("""(?i)(tgws\.secret\s*[:=]\s*)(\S+)""") to "$1<REDACTED>",
        Regex("""(?i)(--secret\s+)(\S+)""") to "$1<REDACTED>",
        Regex("""(?i)(--(?:password|token|key|auth)\s+)(\S+)""") to "$1<REDACTED>",
    )

    fun redact(text: String): String {
        var out = text
        for ((re, replacement) in patterns) out = re.replace(out, replacement)
        return out
    }

    /** Settings suitable for support bundles: no proxy key or Telegram secret, no device-install bookkeeping. */
    fun redactSettings(exportJson: String, secrets: Collection<String> = emptyList()): String {
        var out = redact(exportJson)
        for (secret in secrets) if (secret.length >= 6) out = out.replace(secret, "<REDACTED>")
        return out
    }
}
