# Manka module: per-service transparent ByeDPI helper (`playdpi`) for Google Play & Google Photos.
# Sourced by manka.sh (POSIX sh), uses its paths and settings.
#
# Russian ISPs drop TLS ClientHello and QUIC to Google Global Cache (*.gvt1.com, *.googlevideo.com,
# *.googleusercontent.com) and break IPv6 on photos.fife.usercontent.google.com. When a package-backed
# service in the Services screen is assigned a ByeDPI preset (the default for Google Play and Google
# Photos), Applier writes `<key>.play.uids` and `<key>.play.args` per network profile, and `playdpi`
# (~3.5 MB RAM, 0% idle CPU) applies that ByeDPI strategy transparently only to those UIDs/hosts.

PLAY_DEFAULT_HOSTS=":gvt1.com googlevideo.com googleusercontent.com photos.fife.usercontent.google.com"

play_uids() {
	_uf="$PROFILES/$KEY.play.uids"
	if [ -f "$_uf" ]; then
		cat "$_uf" 2>/dev/null
		return 0
	fi
	if [ -n "$PLAY_UIDS" ]; then
		echo "$PLAY_UIDS"
		return 0
	fi
	# Fallback before the app rewrites profiles after a module update
	[ -r /data/system/packages.list ] || return 0
	awk '$1 == "com.android.vending" || $1 == "com.android.providers.downloads" || $1 == "com.google.android.apps.photos" { print $2 }' /data/system/packages.list 2>/dev/null | sort -u
}

play_args_file() {
	_af="$PROFILES/$KEY.play.args"
	[ -s "$_af" ] && echo "$_af" || echo ""
}

play_sum() {
	_af=$(play_args_file)
	if [ -n "$_af" ]; then
		( echo "$PLAY_PORT"; cat "$_af" ) | cksum | awk '{ print $1 }'
	else
		printf '%s\n%s\n' "$PLAY_PORT" "$PLAY_DEFAULT_HOSTS" | cksum | awk '{ print $1 }'
	fi
}

# Active UIDs handled by playdpi (respecting explicit Xray proxy assignment)
play_active_uids() {
	[ "$ENABLED" = 1 ] && [ -x "$BIN/ciadpi" ] || return 0
	for _u in $(play_uids); do
		if [ "$PROXY" = 1 ]; then
			case " $PROXY_UIDS " in *" $_u "*) continue ;; esac
		fi
		echo "$_u"
	done
}

remove_play_rules() {
	chain_del ipt nat MANKA_PLAY OUTPUT
	chain_del ipt filter MANKA_PLAYF OUTPUT
	chain_del ip6t filter MANKA_PLAY6 OUTPUT
}

stop_play() {
	# Remove redirect rules BEFORE stopping playdpi so Play Store / Photos never hit connection refused
	remove_play_rules
	stop_daemon playdpi
	rm -f "$RUN/playdpi.sum"
}

setup_play() {
	if [ "$ENABLED" != 1 ] || [ ! -x "$BIN/ciadpi" ]; then
		stop_play
		return 0
	fi
	_uids=$(play_active_uids | tr '\n' ' ')
	_uids=$(echo "$_uids")
	if [ -z "$_uids" ]; then
		stop_play
		return 0
	fi
	_af=$(play_args_file)
	_sum=$(play_sum)
	if is_running playdpi && [ "$_sum" != "$(cat "$RUN/playdpi.sum" 2>/dev/null)" ]; then
		# Strategy changed: unhook rules first so no packets hit a closed port during restart
		remove_play_rules
		stop_daemon playdpi
	fi
	if ! is_running playdpi; then
		if [ -n "$_af" ]; then
			start_daemon playdpi "$BIN/ciadpi" "$_af" -E -i 127.0.0.1 -p "$PLAY_PORT"
		else
			start_daemon playdpi "$BIN/ciadpi" "" -E -i 127.0.0.1 -p "$PLAY_PORT" -H "$PLAY_DEFAULT_HOSTS" -o2 -a1 -At,r -f-1 -r1+s -a1
		fi
		echo "$_sum" > "$RUN/playdpi.sum"
	fi
	# Wait briefly for playdpi to bind before redirecting traffic to it
	_i=0
	while [ $_i -lt 20 ]; do
		is_running playdpi && break
		sleep 0.1
		_i=$((_i + 1))
	done
	if ! is_running playdpi; then
		log "play: playdpi failed to start, leaving Play Store / Photos direct"
		remove_play_rules
		return 1
	fi
	chain_init ipt nat MANKA_PLAY OUTPUT || { remove_play_rules; return 1; }
	ipt -t nat -A MANKA_PLAY -o lo -j RETURN
	skip_private ipt nat MANKA_PLAY dst
	for _u in $_uids; do
		ipt -t nat -A MANKA_PLAY -p tcp --dport 443 -m owner --uid-owner "$_u" -j REDIRECT --to-ports "$PLAY_PORT"
	done
	# Reject UDP:443 (QUIC) so Cronet uses TCP -> playdpi instead of stalling 30s on TSPU-dropped QUIC
	if chain_init ipt filter MANKA_PLAYF OUTPUT; then
		ipt -t filter -A MANKA_PLAYF -o lo -j RETURN
		skip_private ipt filter MANKA_PLAYF dst
		for _u in $_uids; do
			ipt -t filter -A MANKA_PLAYF -p udp --dport 443 -m owner --uid-owner "$_u" -j REJECT
		done
	fi
	# On kernels without IPv6 NAT (HAS_NAT6=0), reset IPv6 :443 so Cronet falls back immediately
	# (<1ms) to IPv4 -> playdpi instead of stalling on dead IPv6 GGC / FIFE clusters
	if chain_init ip6t filter MANKA_PLAY6 OUTPUT; then
		ip6t -t filter -A MANKA_PLAY6 -o lo -j RETURN
		skip_private ip6t filter MANKA_PLAY6 dst
		for _u in $_uids; do
			ip6t -t filter -A MANKA_PLAY6 -p udp --dport 443 -m owner --uid-owner "$_u" -j REJECT
			if [ "$HAS_NAT6" != 1 ]; then
				ip6t -t filter -A MANKA_PLAY6 -p tcp --dport 443 -m owner --uid-owner "$_u" -j REJECT --reject-with tcp-reset
			fi
		done
	fi
	log "play: per-service ByeDPI active for uids ($_uids) on 127.0.0.1:$PLAY_PORT"
	return 0
}
