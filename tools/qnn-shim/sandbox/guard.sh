# guard.sh <cmd...>: run, kill own child tree (by pid) if MemAvailable < 450 MB
"$@" & P=$!
while kill -0 $P 2>/dev/null; do
  a=$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo)
  if [ "$a" -lt 450 ]; then echo "GUARD: MemAvailable ${a}MB, killing $P tree"; for c in $(pgrep -P $P); do for d in $(pgrep -P $c); do kill $d; done; kill $c; done; kill $P; fi
  sleep 2
done
