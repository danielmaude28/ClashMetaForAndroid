#!/system/bin/sh
# cfr.sh start|stop|status  (dijalankan sebagai root)
DIR=/data/local/tmp/cfaroot
PID=$DIR/mihomo.pid
IFS_HS="wlan+ ap+ swlan+ softap+ rndis+ ncm+ bt-pan"
LAN="10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 255.255.255.255/32"
TP="-j TPROXY --on-port 7894 --tproxy-mark 1"

running() { [ -f $PID ] && kill -0 "$(cat $PID)" 2>/dev/null; }

clear_rules() {
  for i in $IFS_HS; do iptables -t mangle -D PREROUTING -i $i -j CFR_HS 2>/dev/null; done
  iptables -t mangle -D PREROUTING -j CFR_PRE 2>/dev/null
  iptables -t mangle -D OUTPUT -j CFR_OUT 2>/dev/null
  iptables -t nat -D OUTPUT -j CFR_DNS 2>/dev/null
  iptables -t nat -D PREROUTING -j CFR_HSDNS 2>/dev/null
  for c in CFR_HS CFR_PRE CFR_OUT; do iptables -t mangle -F $c 2>/dev/null; iptables -t mangle -X $c 2>/dev/null; done
  for c in CFR_DNS CFR_HSDNS; do iptables -t nat -F $c 2>/dev/null; iptables -t nat -X $c 2>/dev/null; done
  for h in OUTPUT INPUT FORWARD; do ip6tables -D $h -j CFR_V6 2>/dev/null; done
  ip6tables -F CFR_V6 2>/dev/null; ip6tables -X CFR_V6 2>/dev/null
  ip rule del fwmark 1 table 100 2>/dev/null
  ip route flush table 100 2>/dev/null
}

stop() { clear_rules; running && kill "$(cat $PID)"; rm -f $PID; }
fail() { echo "GAGAL: $1"; tail -n 20 $DIR/run.log; stop; exit 1; }
run() { "$@" || fail "$*"; }

start() {
  cd $DIR || exit 1
  chmod 700 mihomo
  nohup ./mihomo -d $DIR -f $DIR/config.yaml > run.log 2>&1 </dev/null &
  echo $! > $PID
  sleep 5
  running || fail "mihomo mati"

  run ip rule add fwmark 1 table 100 pref 100
  run ip route add local 0.0.0.0/0 dev lo table 100

  run iptables -t mangle -N CFR_OUT
  run iptables -t mangle -A CFR_OUT -m mark --mark 6666 -j RETURN
  run iptables -t mangle -A CFR_OUT -m addrtype --dst-type LOCAL -j RETURN
  run iptables -t mangle -N CFR_HS
  run iptables -t mangle -A CFR_HS -m addrtype --dst-type LOCAL -j RETURN
  for n in 127.0.0.0/8 $LAN; do
    run iptables -t mangle -A CFR_OUT -d $n -j RETURN
    run iptables -t mangle -A CFR_HS -d $n -j RETURN
  done
  run iptables -t mangle -N CFR_PRE
  for p in tcp udp; do
    run iptables -t mangle -A CFR_OUT -p $p --dport 53 -j RETURN
    run iptables -t mangle -A CFR_OUT -p $p -j MARK --set-mark 1
    run iptables -t mangle -A CFR_PRE -p $p -m mark --mark 1 $TP
    run iptables -t mangle -A CFR_HS -p $p --dport 53 -j RETURN
    run iptables -t mangle -A CFR_HS -p $p $TP
  done

  run iptables -t nat -N CFR_DNS
  run iptables -t nat -A CFR_DNS -m mark --mark 6666 -j RETURN
  run iptables -t nat -N CFR_HSDNS
  for p in udp tcp; do
    run iptables -t nat -A CFR_DNS -p $p --dport 53 -j REDIRECT --to-ports 1053
    for i in $IFS_HS; do run iptables -t nat -A CFR_HSDNS -i $i -p $p --dport 53 -j REDIRECT --to-ports 1053; done
  done

  run ip6tables -N CFR_V6
  run ip6tables -A CFR_V6 -p icmpv6 -j RETURN
  run ip6tables -A CFR_V6 -i lo -j RETURN
  run ip6tables -A CFR_V6 -j REJECT

  run iptables -t mangle -A PREROUTING -j CFR_PRE
  for i in $IFS_HS; do run iptables -t mangle -A PREROUTING -i $i -j CFR_HS; done
  run iptables -t mangle -A OUTPUT -j CFR_OUT
  run iptables -t nat -A OUTPUT -j CFR_DNS
  run iptables -t nat -I PREROUTING -j CFR_HSDNS
  # OUTPUT: hanya paket keluar selain loopback
  run ip6tables -I OUTPUT ! -o lo -j CFR_V6
  run ip6tables -I FORWARD -j CFR_V6
  echo "Mode Root aktif"
}

case "$1" in
  start) stop; start ;;
  stop) stop; ip6tables -D OUTPUT ! -o lo -j CFR_V6 2>/dev/null; ip6tables -F CFR_V6 2>/dev/null; ip6tables -X CFR_V6 2>/dev/null; echo "Berhenti" ;;
  status) running && echo "mihomo jalan" || echo "mihomo mati" ;;
esac
