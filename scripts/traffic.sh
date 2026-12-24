#!/usr/bin/env bash
# Makes small random payments, refunds and payouts in the demo until you press Ctrl+C, so the operations
# page has something to show. This is not a load test. For that, see load/payments.js.
set -euo pipefail

LEDGER_URL="${LEDGER_URL:-http://localhost:3200}"
A="00000000-0000-4000-8000-0000000000a2"
B="00000000-0000-4000-8000-0000000000a3"
OUTSIDE="00000000-0000-4000-8000-0000000000a1"

login() {
  curl -fsS "$LEDGER_URL/auth/token" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"password\":\"demo-password\"}" | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p'
}

# post PATH TOKEN BODY prints the id in the answer. A low balance is normal here and not an error.
post() {
  curl -sS "$LEDGER_URL$1" -H "Authorization: Bearer $2" -H "Idempotency-Key: traffic-$RANDOM$RANDOM$RANDOM" \
    -H 'Content-Type: application/json' -d "$3" | sed -n 's/^{"id":"\([^"]*\)".*/\1/p'
}

amount() { echo $(((RANDOM % 20 + 1) * 500)); }

pay() { post /transfers "$1" "{\"fromAccountId\":\"$2\",\"toAccountId\":\"$3\",\"amount\":$(amount),\"description\":\"Traffic\"}"; }
payout() { post /payouts "$1" "{\"fromAccountId\":\"$2\",\"bankCode\":\"$3\",\"accountNumber\":\"$((RANDOM % 9 + 1))$RANDOM$RANDOM$RANDOM\",\"amount\":$(amount)}"; }

echo "Ctrl+C stops it."
round=0
while true; do
  # A token is valid for 30 minutes.
  if ((round++ % 600 == 0)); then SITI="$(login siti)"; BUDI="$(login budi)"; OPERATOR="$(login operator)"; fi
  # Payouts take money out for good, so new money has to come in.
  if ((round % 60 == 0)); then
    for wallet in "$A" "$B"; do
      post /transfers "$OPERATOR" "{\"fromAccountId\":\"$OUTSIDE\",\"toAccountId\":\"$wallet\",\"amount\":100000,\"description\":\"Top-up\"}" >/dev/null
    done
  fi
  case $((RANDOM % 6)) in
    0 | 1) pay "$SITI" "$A" "$B" >/dev/null ;;
    2) pay "$BUDI" "$B" "$A" >/dev/null ;;
    3)
      id="$(pay "$SITI" "$A" "$B")"
      [[ -n "$id" ]] && post "/transfers/$id/refunds" "$BUDI" '{"amount":500}' >/dev/null ;;
    4) payout "$SITI" "$A" BCA >/dev/null ;;
    5) payout "$BUDI" "$B" BNI >/dev/null ;;
  esac
  sleep "${PAUSE:-1}"
done
