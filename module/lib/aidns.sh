# Manka module: Smart DNS for AI services (aidns). Sourced by manka.sh (POSIX sh), uses its paths and settings.
#
# The app probes DoH providers and writes per-service domain rules to $AI_RULES, one rule per line:
#   [/chatgpt.com/api.openai.com/]https://us.geohide.ru/dns-query
# aidns is a second dnsproxy with its own port: the system resolver is redirected to it only while
# the rules are active, and the ordinary resolver on $DNS_PORT stays free of AI rules for Xray/TGWS.

AI_RULES=$DATA/ai/upstreams.txt
AI_PROFILES=$DATA/ai/profiles

# Rules follow the current network profile: wifi base, mobile, or one Wi-Fi SSID (wifi_<md5[8]>).
# An existing empty profile file is an explicit "off here" marker and must not inherit generic wifi.
# Old installations without profiles/ keep using the single legacy upstreams.txt.
ai_active_rules() {
	_k=$(current_key 2>/dev/null)
	case "$_k" in
		wifi|mobile|wifi_????????)
			if [ -f "$AI_PROFILES/$_k.txt" ]; then printf '%s\n' "$AI_PROFILES/$_k.txt"; return 0; fi
			if [ "$_k" != wifi ] && [ -f "$AI_PROFILES/wifi.txt" ]; then printf '%s\n' "$AI_PROFILES/wifi.txt"; return 0; fi
			;;
	esac
	[ -s "$AI_RULES" ] && printf '%s\n' "$AI_RULES"
}

ai_dns_rules_mask() {
	[ -s "$1" ] && md5sum < "$1" || echo none
}

# waits until aidns has its UDP port open (same reason as dns_listening: never redirect to a dead port)
ai_dns_listening() {
	_hex=$(printf ':%04X' "$AI_DNS_PORT")
	_i=0
	while [ $_i -lt 60 ]; do
		awk -v h="$_hex" 'NR>1 && $2 ~ (h "$") { found=1; exit } END { exit !found }' \
			/proc/net/udp /proc/net/udp6 2>/dev/null && return 0
		is_running aidns || return 1
		sleep 0.25
		_i=$((_i + 1))
	done
	return 1
}

start_ai_dns() {
	_rules=$(ai_active_rules)
	if [ "$AI_DNS" != 1 ] || [ -z "$_rules" ] || [ ! -s "$_rules" ]; then
		stop_ai_dns
		return 1
	fi
	if [ ! -x "$BIN/dnsproxy" ]; then
		log "aidns: dnsproxy missing, reinstall the module"
		stop_ai_dns
		return 1
	fi
	_lis=127.0.0.1
	[ "$HOTSPOT" = 1 ] && _lis=0.0.0.0
	# Default upstream AND bootstrap are DoH by IP (port 443): plain-UDP bootstrap (8.8.8.8:53)
	# was caught by MANKA_DNS and looped back into aidns itself, stalling startup by 8+ seconds.
	_def="$DNS_DOH"
	[ -n "$_def" ] || _def="https://8.8.8.8/dns-query https://1.1.1.1/dns-query"
	_fb="https://8.8.8.8/dns-query https://1.1.1.1/dns-query https://94.140.14.14/dns-query"
	_igen=none
	_ighosts="$RUN/instagram.hosts"
	if [ -s "$_ighosts" ]; then
		_igen=$(md5sum < "$_ighosts" | cut -d' ' -f1)
		_igargs="--hosts-file-enabled=true --hosts-files=$_ighosts"
	else
		_igargs="--hosts-file-enabled=false"
	fi
	_defhash=$(printf '%s' "$_def" | md5sum | cut -d' ' -f1)
	_conf="$_lis $AI_DNS_PORT $(ai_dns_rules_mask "$_rules") $_defhash fb5 $_igen $HOTSPOT"
	if is_running aidns && [ "$(cat "$RUN/aidns.conf" 2>/dev/null)" = "$_conf" ] && ai_dns_listening; then
		return 0
	fi
	stop_daemon aidns
	rm -f "$RUN/aidns.conf"
	set -- -l "$_lis" -p "$AI_DNS_PORT" --cache --cache-optimistic --timeout=4s \
		--upstream-mode=parallel --bootstrap=https://8.8.8.8/dns-query --bootstrap=https://1.1.1.1/dns-query \
		$_igargs
	for _u in $_def; do set -- "$@" -u "$_u"; done
	for _u in $_fb; do set -- "$@" -f "$_u"; done
	while IFS= read -r _r || [ -n "$_r" ]; do
		case "$_r" in
			\[*) set -- "$@" -u "$_r" ;;
		esac
	done < "$_rules"
	_cd=
	for _d in /apex/com.android.conscrypt/cacerts /system/etc/security/cacerts; do
		[ -d "$_d" ] && _cd="$_cd:$_d"
	done
	export SSL_CERT_DIR="${_cd#:}"
	export GOMEMLIMIT=48MiB GOGC=50
	start_daemon aidns "$BIN/dnsproxy" "" "$@"
	if [ "$(await_daemon aidns | tail -n1)" = ok ] && ai_dns_listening; then
		echo "$_conf" > "$RUN/aidns.conf"
		log "aidns started on 127.0.0.1:$AI_DNS_PORT"
		return 0
	fi
	log "aidns did not start: $(tail -n 3 "$LOGDIR/aidns.log" 2>/dev/null | tr '\n' ' ')"
	stop_daemon aidns
	rm -f "$RUN/aidns.conf"
	return 1
}

stop_ai_dns() {
	stop_daemon aidns
	rm -f "$RUN/aidns.conf" "$RUN/aidns.failed"
}

# Last-resort safety net if aidns keeps crashing: point the system resolver back to the ordinary
# dnsproxy (preserving APP_UID/AI_PLAIN exemptions), or tear down MANKA_DNS completely if dns is
# also dead so Android never gets stuck with "DNS unavailable".
ai_dns_fallback() {
	if ! is_running dns || ! dns_listening; then
		log "aidns keeps crashing and ordinary dns is down: removing MANKA_DNS"
		remove_dns
		return 0
	fi
	log "aidns keeps crashing: switching system DNS back to port $DNS_PORT"
	ipt -t nat -F MANKA_DNS 2>/dev/null || return 0
	ipt -t nat -A MANKA_DNS -d 127.0.0.0/8 -j RETURN
	ipt -t nat -A MANKA_DNS -m owner --uid-owner "${TGWS_UID:-2000}" -j RETURN
	if [ -n "$APP_UID" ]; then
		ipt -t nat -A MANKA_DNS -m owner --uid-owner "$APP_UID" -p udp --dport 53 -j RETURN
		ipt -t nat -A MANKA_DNS -m owner --uid-owner "$APP_UID" -p tcp --dport 53 -j RETURN
	fi
	for _ip in $AI_PLAIN; do
		case "$_ip" in
			*.*.*.*)
				ipt -t nat -A MANKA_DNS -d "$_ip" -p udp --dport 53 -j RETURN
				ipt -t nat -A MANKA_DNS -d "$_ip" -p tcp --dport 53 -j RETURN
				;;
		esac
	done
	ipt -t nat -A MANKA_DNS -p udp --dport 53 -j REDIRECT --to-ports "$DNS_PORT"
	ipt -t nat -A MANKA_DNS -p tcp --dport 53 -j REDIRECT --to-ports "$DNS_PORT"
	if ipt -t nat -S MANKA_DNSP >/dev/null 2>&1; then
		ipt -t nat -F MANKA_DNSP
		ipt -t nat -A MANKA_DNSP -m addrtype --dst-type LOCAL -j RETURN 2>/dev/null
		ipt -t nat -A MANKA_DNSP -p udp --dport 53 -j REDIRECT --to-ports "$DNS_PORT"
		ipt -t nat -A MANKA_DNSP -p tcp --dport 53 -j REDIRECT --to-ports "$DNS_PORT"
	fi
}

# Zero-blackhole restart: move MANKA_DNS away from AI_DNS_PORT *before* stopping aidns so no DNS
# packet ever hits a closed port during restart.
restart_ai_dns() {
	[ "$AI_DNS" = 1 ] || return 0
	remove_dns
	stop_daemon aidns
	rm -f "$RUN/aidns.conf"
	start_ai_dns >/dev/null 2>&1 || true
	setup_dns
}
