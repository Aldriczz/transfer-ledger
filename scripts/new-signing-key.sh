#!/usr/bin/env bash
# Makes a private key for signing tokens: bash scripts/new-signing-key.sh FOLDER [2026-12-24T1200Z]
# The second argument is the moment (UTC) from which it signs. To replace a key, choose a moment at least ten
# minutes ahead, so that all services know the new key before the first token uses it.
set -euo pipefail

folder="${1:?a folder for the key}"
from="${2:-$(date -u +%Y-%m-%dT%H%MZ)}"
[[ "$from" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{4}Z$ ]] || { echo "Not a moment like 2026-12-24T1200Z: $from" >&2; exit 1; }

mkdir -p "$folder"
umask 077
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$folder/$from.pem"
echo "$folder/$from.pem"
