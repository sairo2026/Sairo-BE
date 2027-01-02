set -u
awk '/^MemAvailable:/ {a=int($2/1024)} /^SwapTotal:/ {t=$2} /^SwapFree:/ {f=$2} END {printf "H|%d|%d\n", a, (t-f)/1024}' /proc/meminfo
names=$(docker ps -a --format '{{.Names}} {{.State}}' | awk '$1 ~ /^sairo-api(-ops)?(-alt)?-1$/ && $2 != "exited" && $2 != "created" {print $1}' | sort)
for name in $names; do
  used=$(docker stats --no-stream --format '{{.MemUsage}}' "$name" | sed 's, / .*,,')
  heap=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$name" | sed -n 's/^JAVA_TOOL_OPTIONS=.*-Xmx\([0-9]*\)m.*/\1/p')
  echo "S|$name|$used|$heap|$(docker inspect -f '{{.RestartCount}}|{{.State.OOMKilled}}|{{.State.Status}}' "$name")"
done
echo "end reached"
