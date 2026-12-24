#!/usr/bin/env bash
# Downloads programs into tools/. Nothing is installed.
#   get-tools.sh              Jaeger (shows traces) and k6 (load tests)
#   get-tools.sh monitoring   Prometheus, Alertmanager and Grafana, about 1 GB on the disk
# All of them come from their official releases and are compared with the published checksums.
set -euo pipefail

JAEGER=2.23.0
K6=2.4.0
PROMETHEUS=3.17.0
ALERTMANAGER=0.35.1
GRAFANA=13.4.1_50820429376

cd "$(dirname "$0")/.."
mkdir -p tools
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

case "$(uname -s)" in
  Linux) os=linux k6_os=linux k6_ext=tar.gz exe="" ;;
  Darwin) os=darwin k6_os=macos k6_ext=zip exe="" ;;
  MINGW* | MSYS*) os=windows k6_os=windows k6_ext=zip exe=.exe ;;
  *) echo "Unknown system: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64) arch=amd64 ;;
  arm64 | aarch64) arch=arm64 ;;
  *) echo "Unknown processor: $(uname -m)" >&2; exit 1 ;;
esac

sha() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

# check FILE LIST NAME: stops unless the list has this name with the checksum of the file.
check() {
  grep -E "^$(sha "$1") [ *]$3\$" "$2" >/dev/null || { echo "Wrong checksum for $3" >&2; exit 1; }
}

if [[ "${1:-}" == monitoring ]]; then
  for program in "prometheus $PROMETHEUS" "alertmanager $ALERTMANAGER"; do
    read -r tool version <<<"$program"
    echo "$tool $version"
    name="$tool-$version.$os-$arch"
    url="https://github.com/prometheus/$tool/releases/download/v$version"
    curl -fsSL "$url/$name.tar.gz" -o "$work/$tool"
    curl -fsSL "$url/sha256sums.txt" -o "$work/$tool.txt"
    check "$work/$tool" "$work/$tool.txt" "$name.tar.gz"
    rm -rf "tools/$tool"
    mkdir "tools/$tool"
    tar -xzf "$work/$tool" -C "tools/$tool" --strip-components=1
  done

  echo "Grafana $GRAFANA"
  url="https://dl.grafana.com/grafana/release/${GRAFANA%_*}/grafana_${GRAFANA}_${os}_$arch.tar.gz"
  curl -fsSL "$url" -o "$work/grafana"
  [[ "$(curl -fsSL "$url.sha256")" == "$(sha "$work/grafana")"* ]] || { echo "Wrong checksum for Grafana" >&2; exit 1; }
  rm -rf tools/grafana
  mkdir tools/grafana
  tar -xzf "$work/grafana" -C tools/grafana --strip-components=1
  echo "Ready in tools/"
  exit
fi

echo "Jaeger $JAEGER"
name="jaeger-$JAEGER-$os-$arch"
url="https://github.com/jaegertracing/jaeger/releases/download/v$JAEGER"
curl -fsSL "$url/$name.tar.gz" -o "$work/jaeger.tar.gz"
curl -fsSL "$url/$name.sha256sum.txt" -o "$work/jaeger.txt"
tar -xzf "$work/jaeger.tar.gz" -C "$work"
# This list has the checksum of the program inside the archive.
check "$work/$name/jaeger$exe" "$work/jaeger.txt" "$name/jaeger$exe"
mv "$work/$name/jaeger$exe" tools/

echo "k6 $K6"
name="k6-v$K6-$k6_os-$arch"
url="https://github.com/grafana/k6/releases/download/v$K6"
curl -fsSL "$url/$name.$k6_ext" -o "$work/k6"
curl -fsSL "$url/k6-v$K6-checksums.txt" -o "$work/k6.txt"
check "$work/k6" "$work/k6.txt" "$name.$k6_ext"
if [[ "$k6_ext" == zip ]]; then unzip -q "$work/k6" -d "$work"; else tar -xzf "$work/k6" -C "$work"; fi
mv "$work/$name/k6$exe" tools/

echo "Ready in tools/"
