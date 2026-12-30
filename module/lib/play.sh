# Manka module: Google Play & Google Photos CDN bypass. Sourced by manka.sh (POSIX sh), uses its paths and settings.
#
# Russian ISPs (MGTS/MTS, Tele2, etc.) drop TLS ClientHello and QUIC to Google Global Cache
# servers (*.gvt1.com, *.googlevideo.com, *.googleusercontent.com) and break IPv6 on
# photos.fife.usercontent.google.com. Google Play / DownloadManager / Google Photos are excluded
# from the general DPI engine so Play APIs/billing stay intact, while a lightweight transparent
# ByeDPI helper (`playdpi`, ~1.5 MB RAM, 0% idle CPU) applies TCP OOB (`-o2`) ONLY to those
# Google media/download CDN domains.

PLAY_HOSTS=":gvt1.com googlevideo.com googleusercontent.com photos.fife.usercontent.google.com"

play_uids() {
	if [ -n "$PLAY_UIDS" ]; then
		echo "$PLAY_UIDS"
		return 0
	fi
	# Fallback before the app rewrites settings.conf after a module update
	[ -r /data/system/packages.list ] || return 0
	awk '$1 == "com.android.vending" || $1 == "com.android.providers.downloads" || $1 == "com.google.android.apps.photos" { print $2 }' /data/system/packages.list 2>/dev/null | sort -u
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
	if ! is_running playdpi; then
		start_daemon playdpi "$BIN/ciadpi" "" -E -i 127.0.0.1 -p "$PLAY_PORT" -H "$PLAY_HOSTS" -o2 -a1 -At,r -f-1 -r1+s -a1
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
	log "play: Google Play/Photos CDN bypass active for uids ($_uids) on 127.0.0.1:$PLAY_PORT"
	return 0
}
