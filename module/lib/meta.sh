# Manka module: WhatsApp address remap. Sourced by manka.sh (POSIX sh), uses its paths and settings.

# ---------------------------------------------------------------- Meta address remap (see META_FIX)

remove_meta() {
	chain_del ipt nat MANKA_META OUTPUT
	chain_del ip6t filter MANKA_META6 OUTPUT
	rm -f "$RUN/meta_ip"
}

# An edge is usable only when it answers TLS with a WhatsApp name. A TCP handshake is not enough:
# on these networks the SYN gets through while the TLS to a WhatsApp SNI is cut, so `nc -z` picks a
# dead edge and every WhatsApp connection goes there (the same trap as with Telegram's own front).
# The check runs as the shell user, through the bypass, exactly like the WhatsApp apps' traffic.
meta_edge_ok() {
	if command -v curl >/dev/null 2>&1; then
		_code=$(su "${TGWS_UID:-2000}" -G 3003 -c \
			"curl -s -o /dev/null -m 8 -w '%{http_code}' --connect-to ::$1: https://g.whatsapp.net/" 2>/dev/null)
		case "$_code" in
			2*|3*) return 0 ;;
			*) return 1 ;;
		esac
	fi
	timeout 4 nc -z -w 3 "$1" 443 >/dev/null 2>&1
}

# the first edge address that really serves WhatsApp on this network
pick_meta_edge() {
	for _ip in $META_EDGES; do
		meta_edge_ok "$_ip" && { echo "$_ip"; return 0; }
		log "meta: $_ip accepts TCP but not WhatsApp TLS"
	done
	return 1
}

# Only for the WhatsApp apps (META_UIDS): the 57.144.x edges serve WhatsApp alone, any other Meta
# host name (Instagram, Facebook) gets a stub 404 there, and their own addresses are reachable.
setup_meta() {
	remove_meta
	[ "$META_FIX" = 1 ] && [ -n "$META_UIDS" ] || return 0
	# ByeDPI: the apps' connections are made by ciadpi (root), they cannot be told apart
	if [ "$ENGINE" = byedpi ]; then
		log "meta: not with ByeDPI"
		return 0
	fi
	_edge=$(pick_meta_edge) || { log "meta: no reachable edge address, remap off"; return 1; }
	chain_init ipt nat MANKA_META OUTPUT || return 1
	for _u in $META_UIDS; do
		for _n in $META_NETS; do
			ipt -t nat -A MANKA_META -p tcp -d "$_n" -m owner --uid-owner "$_u" -j DNAT --to-destination "$_edge"
		done
	done
	if chain_init ip6t filter MANKA_META6 OUTPUT; then
		for _u in $META_UIDS; do
			for _n in $META_NETS6; do
				ip6t -t filter -A MANKA_META6 -p tcp -d "$_n" -m owner --uid-owner "$_u" -j REJECT --reject-with tcp-reset
			done
		done
	fi
	echo "$_edge" > "$RUN/meta_ip"
	log "meta: WhatsApp ($META_UIDS) goes to $_edge"
}

# setup_meta is called right after the engine starts, when its first packets may still be dropped:
# retry once in the background instead of leaving WhatsApp without a remap for half an hour.
# Instagram is picked up at the same time (lib/dns.sh, setup_instagram_hosts).
setup_meta_soon() {
	if setup_meta; then
		setup_instagram_hosts
		return 0
	fi
	( sleep 20; sh "$SELF" meta-check </dev/null >/dev/null 2>&1 ) &
	setup_instagram_hosts
}

# The edge can die during the day (the ISP cuts another address): re-pick it when it stops answering
# WhatsApp TLS. Called from the periodic check, so WhatsApp recovers without a network change.
meta_check() {
	[ "$ENGINE" = byedpi ] && return 0
	# during a selection the checker is outside the main queue, the TLS test would be misleading
	[ -f "$RUN/testing" ] && return 0
	if [ "$META_FIX" = 1 ] && [ -n "$META_UIDS" ]; then
		_cur=$(cat "$RUN/meta_ip" 2>/dev/null)
		if [ -z "$_cur" ] || ! meta_edge_ok "$_cur"; then
			log "meta: edge ${_cur:-none} no longer answers WhatsApp, re-picking"
			setup_meta
		fi
	fi
	if [ "$IG_FIX" = 1 ]; then
		_ig=$(head -n1 "$RUN/instagram.hosts" 2>/dev/null | awk '{print $1}')
		if [ -z "$_ig" ] || ! instagram_probe_ok "$_ig"; then
			setup_instagram_hosts
		fi
	fi
}
