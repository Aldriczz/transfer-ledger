#!/usr/bin/env bash
# Runs Prometheus, Alertmanager and Grafana next to the demo until you press Ctrl+C. Everything listens on
# 127.0.0.1. Needs "scripts/get-tools.sh monitoring" once.
set -euo pipefail
cd "$(dirname "$0")/.."

[[ -d tools/grafana ]] || { echo "Run this first: bash scripts/get-tools.sh monitoring" >&2; exit 1; }
root="$PWD"
# Grafana is a Windows program there and does not know paths like /c/work.
[[ "$(uname -s)" == MINGW* ]] && root="$(cygpath -m "$PWD")"
data="$root/build/monitoring"
mkdir -p "$data"
trap 'kill $(jobs -p) 2>/dev/null; wait' EXIT

tools/prometheus/prometheus --config.file=monitoring/prometheus.yml --storage.tsdb.path="$data/prometheus" \
  --storage.tsdb.retention.time=1d --web.listen-address=127.0.0.1:9090 >"$data/prometheus.log" 2>&1 &
# Without the empty cluster address it would open a port for other computers, to form a cluster.
tools/alertmanager/alertmanager --config.file=monitoring/alertmanager.yml --storage.path="$data/alertmanager" \
  --web.listen-address=127.0.0.1:9093 --cluster.listen-address= >"$data/alertmanager.log" 2>&1 &

others="$(find tools/grafana/data/plugins-bundled -mindepth 1 -maxdepth 1 ! -name prometheus ! -name canvas -exec basename {} \; | paste -sd, -)"
export DASHBOARDS="$root/helm/transfer-ledger/files"
# Everybody on this computer may look, and nobody can log in. Grafana sends nothing out. Of its bundled
# plugins, each a process of its own, it starts only the one for Prometheus.
GF_SERVER_HTTP_ADDR=127.0.0.1 GF_SERVER_HTTP_PORT=3300 \
  GF_PATHS_DATA="$data/grafana" GF_PATHS_LOGS="$data/grafana" GF_PATHS_PROVISIONING="$root/monitoring/grafana/provisioning" \
  GF_AUTH_ANONYMOUS_ENABLED=true GF_AUTH_ANONYMOUS_ORG_ROLE=Viewer GF_AUTH_DISABLE_LOGIN_FORM=true GF_AUTH_BASIC_ENABLED=false \
  GF_SECURITY_DISABLE_INITIAL_ADMIN_CREATION=true GF_PLUGINS_PREINSTALL_DISABLED=true \
  GF_PLUGINS_DISABLE_PLUGINS="$others" \
  GF_ANALYTICS_REPORTING_ENABLED=false GF_ANALYTICS_CHECK_FOR_UPDATES=false GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES=false \
  GF_NEWS_NEWS_FEED_ENABLED=false \
  tools/grafana/bin/grafana server --homepath tools/grafana >"$data/grafana.log" 2>&1 &

echo "Dashboard      http://localhost:3300/d/transfer-ledger"
echo "Alerts         http://localhost:9093"
echo "Prometheus     http://localhost:9090/alerts"
echo "Logs           build/monitoring/*.log"
echo "Ctrl+C stops all three. Grafana needs up to a minute for its first start."
wait -n
echo "One of them stopped. See its log." >&2
exit 1
