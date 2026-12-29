# Manka module: DNS while the bypass is on. Sourced by manka.sh (POSIX sh), uses its paths and settings.

# DNS while bypass is on. The ISP resolver (and often plain DNS to public servers, which some
# ISPs intercept) answers blocked domains with a stub or nothing, then no strategy helps.
#   DNS_MODE=doh    local dnsproxy on 127.0.0.1:DNS_PORT forwarding to DNS-over-HTTPS (DNS_DOH),
#                   falls back to plain DNS_SERVER if dnsproxy does not start
#   DNS_MODE=plain  port 53 is sent to DNS_SERVER
#   DNS_MODE=system untouched
# IPv6 DNS is refused so the resolver uses IPv4. "Automatic" private DNS (DoT to the network's
# resolver) is covered too; a resolver picked by name (strict mode) is left alone.
# Waits (up to 15 s) until dnsproxy has its UDP port open. Redirecting DNS to a port nobody
# listens on yet makes Android mark the resolver broken, and it then stays unused for up to 30 min.
dns_listening() {
	_hex=$(printf ':%04X' "$DNS_PORT")
	_i=0
	while [ $_i -lt 60 ]; do
		awk -v h="$_hex" 'NR>1 && $2 ~ (h "$") { found=1; exit } END { exit !found }' \
			/proc/net/udp /proc/net/udp6 2>/dev/null && return 0
		is_running dns || return 1
		sleep 0.25
		_i=$((_i + 1))
	done
	return 1
}

# ---- Instagram on providers that null-route its address -----------------------------------
# WhatsApp has its own edge remap (lib/meta.sh); Instagram's `www.instagram.com` / `i.instagram.com`
# can be answered by a dead edge while another Meta edge serves Instagram fine, so its own names are
# pinned to a verified edge. Only Instagram's hosts are pinned; media (`*.cdninstagram.com`,
# `*.fbcdn.net`) stays DIRECT — a signed CDN URL belongs to a concrete node, not to the frontend.
# SNI and Host are unchanged, the wildcard Meta certificate accepts it. Order matters: on a network
# where 57.144.245.32 answers 404 for Instagram, another address is picked instead.
IG_EDGE_STATIC="57.144.248.34 57.144.244.34 57.144.172.34 57.144.244.1 31.13.72.36 57.144.245.32"
IG_NAMES="i.instagram.com www.instagram.com graph.instagram.com instagram.c10r.instagram.com"
IG_FIX=1

instagram_probe_ok() {
	[ -n "$(command -v curl 2>/dev/null)" ] || return 1
	_code=$(su "${TGWS_UID:-2000}" -G 3003 -c \
		"curl -s -o /dev/null -m 8 -w '%{http_code}' --connect-to ::$1: https://www.instagram.com/" 2>/dev/null)
	case "$_code" in ""|000|404) return 1 ;; *) return 0 ;; esac
}

# The first address that really serves Instagram on this network.
pick_instagram_edge() {
	[ "$IG_FIX" = 1 ] || return 1
	[ -n "$(command -v curl 2>/dev/null)" ] || return 1
	for _ip in $IG_EDGE_STATIC $META_EDGES; do
		instagram_probe_ok "$_ip" && { echo "$_ip"; return 0; }
	done
	return 1
}

write_instagram_hosts() { # file ip
	: > "$1"
	for _n in $IG_NAMES; do echo "$2 $_n" >> "$1"; done
}

# Called once the engine is running (like setup_meta_soon): pick the verified edge, (re)write the
# tiny hosts file and restart dnsproxy so it picks it up. Safe no-op when no edge answers.
setup_instagram_hosts() {
	[ "$IG_FIX" = 1 ] || return 0
	_ighosts="$RUN/instagram.hosts"
	_ig=$(pick_instagram_edge 2>/dev/null || true)
	_was=$(head -n1 "$_ighosts" 2>/dev/null | awk '{print $1}')
	if [ -n "$_ig" ]; then
		write_instagram_hosts "$_ighosts" "$_ig"
	else
		rm -f "$_ighosts"
	fi
	if [ "$_ig" != "$_was" ] || { [ -z "$_ig" ] && [ -n "$_was" ]; }; then
		log "instagram: $IG_NAMES -> ${_ig:-no reachable edge, plain DNS}"
		# Tear down MANKA_DNS before restarting dnsproxy/aidns so Android never sees
		# a closed local port and marks the resolver broken for 30 minutes.
		restart_dns
	fi
	return 0
}

start_dnsproxy() {
	[ -x "$BIN/dnsproxy" ] || { log "dnsproxy missing, reinstall the module"; return 1; }
	_lis=127.0.0.1
	[ "$HOTSPOT" = 1 ] && _lis=0.0.0.0
	_fb="https://8.8.8.8/dns-query https://1.1.1.1/dns-query https://94.140.14.14/dns-query"
	# With Smart DNS on, the ordinary resolver must also run when the user chose system/plain DNS:
	# Xray and TG WS Proxy resolve through it, and it must stay free of AI rules.
	_doh="$DNS_DOH"
	if [ -z "$_doh" ] && [ "$AI_DNS" = 1 ]; then
		_doh="https://8.8.8.8/dns-query https://1.1.1.1/dns-query"
	fi
	[ -n "$_doh" ] || return 1
	# no big hosts files: Android applies its own before a query leaves the phone, and ad-block hosts
	# files (hundreds of thousands of lines) cost dnsproxy ~250 MB and seconds of CPU at every start.
	# The only hosts file is a tiny generated one pinning Instagram's own names to a verified edge
	# (written by setup_instagram_hosts, which probes once the engine runs, not from here).
	_igen=none
	_ighosts="$RUN/instagram.hosts"
	if [ -s "$_ighosts" ]; then
		_igen=$(md5sum < "$_ighosts" | cut -d' ' -f1)
		_igargs="--hosts-file-enabled=true --hosts-files=$_ighosts"
	else
		_igargs="--hosts-file-enabled=false"
	fi
	# the fallback list is part of the signature: a module update with new fallbacks restarts dnsproxy
	_conf="$_lis $DNS_PORT $(printf '%s' "$_doh" | md5sum | cut -d' ' -f1) fb4 $_igen"
	if is_running dns && [ "$(cat "$RUN/dns.conf" 2>/dev/null)" = "$_conf" ] && dns_listening; then
		return 0
	fi
	set --
	for _u in $_doh; do set -- "$@" -u "$_u"; done
	for _u in $_fb; do set -- "$@" -f "$_u"; done
	[ $# -gt 0 ] || return 1
	# Go reads CA certificates from here (the APEX copy is the up-to-date one on Android 14+)
	_cd=
	for _d in /apex/com.android.conscrypt/cacerts /system/etc/security/cacerts; do
		[ -d "$_d" ] && _cd="$_cd:$_d"
	done
	export SSL_CERT_DIR="${_cd#:}"
	# the Go runtime keeps far more memory than a DNS forwarder needs (190 MB seen)
	export GOMEMLIMIT=48MiB GOGC=50
	start_daemon dns "$BIN/dnsproxy" "" -l "$_lis" -p "$DNS_PORT" --cache --cache-optimistic --timeout=4s \
		--upstream-mode=parallel --bootstrap=https://8.8.8.8/dns-query --bootstrap=https://1.1.1.1/dns-query \
		$_igargs "$@"
	if [ "$(await_daemon dns | tail -n1)" = ok ] && dns_listening; then
		echo "$_conf" > "$RUN/dns.conf"
		return 0
	fi
	log "dnsproxy did not start: $(tail -n 3 "$LOGDIR/dns.log" 2>/dev/null | tr '\n' ' ')"
	stop_daemon dns
	rm -f "$RUN/dns.conf"
	return 1
}

setup_dns() {
	remove_dns
	_to=
	_local_port=$DNS_PORT
	if [ "$DNS_MODE" = doh ] || [ "$AI_DNS" = 1 ]; then
		if start_dnsproxy; then
			_to=local
		else
			stop_ai_dns
		fi
	fi
	if [ "$_to" = local ]; then
		# Smart DNS: the system resolver goes to the AI instance only while its port is really open;
		# otherwise stay on the ordinary resolver (the internet keeps working, AI is just off).
		if [ "$AI_DNS" = 1 ]; then
			start_ai_dns && _local_port=$AI_DNS_PORT
		else
			stop_ai_dns
		fi
	else
		[ "$DNS_MODE" = doh ] || stop_dns
		[ "$DNS_MODE" = system ] || case "$DNS_SERVER" in *.*.*.*) _to=$DNS_SERVER ;; esac
	fi
	[ -n "$_to" ] || return 0
	_dot=0
	[ "$(settings get global private_dns_mode 2>/dev/null)" = hostname ] || _dot=1
	chain_init ipt nat MANKA_DNS OUTPUT || return 0
	ipt -t nat -A MANKA_DNS -d 127.0.0.0/8 -j RETURN
	# The Telegram proxy asks its own resolvers (see tgws_dns_args): a fallback to a public server
	# must reach it, not be redirected back into a dnsproxy whose upstream is the thing that failed.
	# Root is NOT excluded: the system resolver (netd) runs as root, and excluding it sent every
	# app's DNS past dnsproxy to the ISP (blocked names broke while the "bypass" looked fine).
	# dnsproxy's own fallbacks are DoH (port 443), which this chain does not touch.
	ipt -t nat -A MANKA_DNS -m owner --uid-owner "${TGWS_UID:-2000}" -j RETURN
	if [ "$_to" = local ]; then
		# Smart DNS probes: the Manka app queries UDP providers directly (raw sockets from its uid),
		# and aidns as root queries plain-UDP upstreams. Both must bypass our own :53 redirect;
		# netd (root, system DNS) and all normal apps still go to the local resolver.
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
		ipt -t nat -A MANKA_DNS -p udp --dport 53 -j REDIRECT --to-ports "$_local_port"
		ipt -t nat -A MANKA_DNS -p tcp --dport 53 -j REDIRECT --to-ports "$_local_port"
		# DoT to the network's resolver is refused, the system then asks port 53 (redirected above)
		if [ $_dot = 1 ] && chain_init ipt filter MANKA_DNSF OUTPUT; then
			ipt -t filter -A MANKA_DNSF -p tcp --dport 853 -j REJECT --reject-with tcp-reset
		fi
	else
		ipt -t nat -A MANKA_DNS -d "$_to" -j RETURN
		ipt -t nat -A MANKA_DNS -p udp --dport 53 -j DNAT --to-destination "$_to:53"
		ipt -t nat -A MANKA_DNS -p tcp --dport 53 -j DNAT --to-destination "$_to:53"
		[ $_dot = 1 ] && ipt -t nat -A MANKA_DNS -p tcp --dport 853 -j DNAT --to-destination "$_to:853"
	fi
	if chain_init ip6t filter MANKA_DNS6 OUTPUT; then
		ip6t -t filter -A MANKA_DNS6 -o lo -j RETURN
		ip6t -t filter -A MANKA_DNS6 -p udp --dport 53 -j REJECT
		ip6t -t filter -A MANKA_DNS6 -p tcp --dport 53 -j REJECT --reject-with tcp-reset
		[ $_dot = 1 ] && ip6t -t filter -A MANKA_DNS6 -p tcp --dport 853 -j REJECT --reject-with tcp-reset
	fi
	# hotspot clients that ask a DNS server on the internet directly (the phone's own resolver is
	# already covered above, it runs on the phone)
	if [ "$HOTSPOT" = 1 ] && chain_init ipt nat MANKA_DNSP PREROUTING; then
		# without addrtype, DNS sent to the phone's own resolver address is redirected too, which is fine
		ipt -t nat -A MANKA_DNSP -m addrtype --dst-type LOCAL -j RETURN 2>/dev/null
		if [ "$_to" = local ]; then
			ipt -t nat -A MANKA_DNSP -p udp --dport 53 -j REDIRECT --to-ports "$_local_port"
			ipt -t nat -A MANKA_DNSP -p tcp --dport 53 -j REDIRECT --to-ports "$_local_port"
		else
			ipt -t nat -A MANKA_DNSP -d "$_to" -j RETURN
			ipt -t nat -A MANKA_DNSP -p udp --dport 53 -j DNAT --to-destination "$_to:53"
			ipt -t nat -A MANKA_DNSP -p tcp --dport 53 -j DNAT --to-destination "$_to:53"
		fi
		# hotspot clients asking over IPv6 are refused, they retry over IPv4 (redirected above)
		if chain_init ip6t filter MANKA_DNSF6 FORWARD; then
			ip6t -t filter -A MANKA_DNSF6 -p udp --dport 53 -j REJECT
			ip6t -t filter -A MANKA_DNSF6 -p tcp --dport 53 -j REJECT --reject-with tcp-reset
		fi
	fi
	return 0
}

remove_dns() {
	chain_del ip6t filter MANKA_DNSF6 FORWARD
	chain_del ipt nat MANKA_DNSP PREROUTING
	chain_del ipt nat MANKA_DNS OUTPUT
	chain_del ipt filter MANKA_DNSF OUTPUT
	chain_del ip6t filter MANKA_DNS6 OUTPUT
}

# Safe zero-blackhole restart of both dnsproxy instances (drops stale DoH sockets on network
# switch or hosts update): removes MANKA_DNS before stopping daemons, then rebuilds everything.
restart_dns() {
	remove_dns
	stop_ai_dns
	stop_daemon dns
	rm -f "$RUN/dns.conf" "$RUN/aidns.conf"
	[ "$ENABLED" = 1 ] && setup_dns
}

# Periodic liveness check called from netwatch: if the redirected local DNS daemon vanished or
# closed its socket, recover cleanly instead of leaving port 53 blackholed.
dns_health_check() {
	[ "$ENABLED" = 1 ] || return 0
	[ -f "$RUN/testing" ] && return 0
	if [ "$DNS_MODE" != doh ] && [ "$AI_DNS" != 1 ]; then
		return 0
	fi
	if ! is_running dns || ! dns_listening; then
		log "dns health: ordinary dnsproxy down, restarting"
		restart_dns
		return 0
	fi
	if [ "$AI_DNS" = 1 ]; then
		_rules=$(ai_active_rules)
		if [ -n "$_rules" ] && [ -s "$_rules" ]; then
			if ! is_running aidns || ! ai_dns_listening; then
				log "dns health: aidns down, restarting"
				restart_ai_dns
			fi
		fi
	fi
}

stop_dns() {
	remove_dns
	stop_ai_dns
	stop_daemon dns
	rm -f "$RUN/dns.conf" "$RUN/dns.failed"
}
