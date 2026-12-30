# Manka module: network watcher. Sourced by manka.sh (POSIX sh), uses its paths and settings.


# Cheap fingerprint of the current network: default route plus the MAC of its gateway (two Wi-Fi
# networks can share the same addresses, their routers do not share a MAC). No binder calls.
net_sig() {
	_r=$(ip route get 1.1.1.1 2>/dev/null | head -n1 | sed 's/ uid [0-9]*//')
	_gw=$(echo "$_r" | sed -n 's/.* via \([^ ]*\).*/\1/p')
	_dv=$(echo "$_r" | sed -n 's/.* dev \([^ ]*\).*/\1/p')
	echo "$_r $(ip neigh show dev "$_dv" 2>/dev/null | grep "^$_gw " | sed -n 's/.* lladdr \([^ ]*\).*/\1/p')"
}

# Switches the profile when the network changes. "ip monitor" was tried first, but on Android its
# output is block-buffered: events arrived minutes late. A 10 s check is cheap and the sleep does
# not wake a suspended phone.
netwatch() {
	_last=$(net_sig)
	_nt=0
	_nm=0
	_nd=0
	while :; do
		sleep 10
		[ -f "$RUN/testing" ] && continue
		# blocks change on the same network too: DNS liveness every 60 s, WhatsApp/Instagram
		# edges every 5 min, Telegram's direct addresses every 30 min
		_nt=$((_nt + 1))
		_nm=$((_nm + 1))
		_nd=$((_nd + 1))
		if [ $_nd -ge 6 ]; then
			_nd=0
			sh "$SELF" dns-check </dev/null >/dev/null 2>&1
		fi
		if [ $_nt -ge 180 ]; then
			_nt=0
			sh "$SELF" tgws-check </dev/null >/dev/null 2>&1
		fi
		if [ $_nm -ge 30 ]; then
			_nm=0
			sh "$SELF" meta-check </dev/null >/dev/null 2>&1
		fi
		_sig=$(net_sig)
		_cur=$(current_key)
		_run=$(cat "$RUN/key" 2>/dev/null)
		# Skip only when both route signature is unchanged AND active profile matches current network
		if [ "$_sig" = "$_last" ] && [ "$_cur" = "$_run" ]; then
			continue
		fi
		if [ "$_cur" = "$_run" ]; then
			_last=$_sig
			continue
		fi
		# A flap (Wi-Fi -> mobile -> Wi-Fi in a few seconds) must not restart the engine and both
		# proxies three times: apply only after the new key has held for ~8 s.
		# Do NOT save _last before debounce succeeds — otherwise a Wi-Fi SSID transition during
		# those 8 s leaves Manka stuck on the old profile forever.
		_k=$_cur
		_st=0
		while [ $_st -lt 4 ]; do
			sleep 2
			[ "$(current_key)" = "$_k" ] || break
			_st=$((_st + 1))
		done
		[ "$(current_key)" = "$_k" ] || continue
		log "network changed: $_k"
		sh "$SELF" net-apply </dev/null >/dev/null 2>&1
		_last=$(net_sig)
	done
}
