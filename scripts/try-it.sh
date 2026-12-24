#!/usr/bin/env bash
# Makes a transfer, a refund, payouts to a bank that misbehaves, and a decision by two operators. Stops with an error if an answer is wrong.
# Used by hand for the demo and by the workflow as a smoke test.
set -euo pipefail

LEDGER_URL="${LEDGER_URL:-http://localhost:3200}"
STATEMENT_URL="${STATEMENT_URL:-http://localhost:3201}"
SITI_ACCOUNT="00000000-0000-4000-8000-0000000000a2"
BUDI_ACCOUNT="00000000-0000-4000-8000-0000000000a3"
KEY="try-it-$(date +%s)-$RANDOM"

fail() { echo "FAILED: $1" >&2; exit 1; }

# Prints the text value of one field of a flat JSON answer.
field() { sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p"; }

login() {
  curl -fsS "$LEDGER_URL/auth/token" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"password\":\"demo-password\"}" | field accessToken
}

# transfer AMOUNT prints the answer, then the status code on its own line.
transfer() {
  curl -sS -w '\n%{http_code}' "$LEDGER_URL/transfers" -H "Authorization: Bearer $SITI" \
    -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' \
    -d "{\"fromAccountId\":\"$SITI_ACCOUNT\",\"toAccountId\":\"$BUDI_ACCOUNT\",\"amount\":$1,\"description\":\"Lunch\"}"
}

SITI="$(login siti)"
OPERATOR="$(login operator)"

# scripts/traffic.sh may have emptied the wallet.
curl -fsS -o /dev/null "$LEDGER_URL/transfers" -H "Authorization: Bearer $OPERATOR" -H "Idempotency-Key: $KEY-top-up" \
  -H 'Content-Type: application/json' \
  -d "{\"fromAccountId\":\"00000000-0000-4000-8000-0000000000a1\",\"toAccountId\":\"$SITI_ACCOUNT\",\"amount\":100000,\"description\":\"Top-up\"}"

echo "1. Siti sends 25000 rupiah to Budi"
first="$(transfer 25000)"
echo "$first"
[[ "$first" == *$'\n201' ]] || fail "the transfer was not created"

echo "2. The same request again: same id, and no second transfer"
second="$(transfer 25000)"
echo "$second"
[[ "$second" == "$first" ]] || fail "the retry gave a different answer"

echo "3. The same key with another amount is refused"
third="$(transfer 99000)"
echo "$third"
[[ "$third" == *$'\n409' ]] || fail "a changed request was not refused"

echo "4. The statement, built by the other service from Kafka"
id="$(echo "$first" | field id)"
for attempt in $(seq 1 30); do
  statement="$(curl -sS "$STATEMENT_URL/accounts/$SITI_ACCOUNT/statement?limit=100" -H "Authorization: Bearer $SITI")"
  [[ "$statement" == *"$id"* ]] && break
  [[ "$attempt" == 30 ]] && fail "the transfer did not reach the statement"
  sleep 1
done
grep -o "{[^{}]*${id}[^{}]*}" <<<"$statement"
[[ "$(grep -o "$id" <<<"$statement" | wc -l)" -eq 1 ]] || fail "the transfer is on the statement twice"

# post PATH TOKEN KEY BODY prints the answer, then the status code on its own line.
post() {
  curl -sS -w '\n%{http_code}' "$LEDGER_URL$1" -H "Authorization: Bearer $2" -H "Idempotency-Key: $3" \
    -H 'Content-Type: application/json' -d "$4"
}

payout() {
  post /payouts "$SITI" "$KEY-$1" "{\"fromAccountId\":\"$SITI_ACCOUNT\",\"bankCode\":\"BCA\",\"accountNumber\":\"$2\",\"amount\":$3}"
}

# The simulated bank can be told to fail, but only with the demo profile.
bank_fault() {
  curl -fsS -o /dev/null -X PUT "$LEDGER_URL/operations/bank/fault" -H "Authorization: Bearer $OPERATOR" \
    -H 'Content-Type: application/json' -d "{\"fault\":\"$1\"}"
}
trap 'bank_fault NONE' EXIT

# number PATH FIELD, from an operator endpoint
number() {
  curl -fsS "$LEDGER_URL$1" -H "Authorization: Bearer $OPERATOR" | sed -n "s/.*\"$2\":\([0-9]*\).*/\1/p"
}

# Had the bank paid anything twice, it would stay ahead of the books for ever. Other payouts, for example from
# traffic.sh, make a difference for a moment only.
bank_and_books_agree() {
  for attempt in $(seq 1 150); do
    bank="$(number /operations/bank paidTotal)"
    books="$(number /operations/overview paidOut)"
    [[ -n "$bank" && "$bank" == "$books" ]] && return
    sleep 0.4
  done
  fail "the bank says it paid $bank and the books say $books (the simulated bank also forgets its payments when it restarts)"
}

# wait_for_payout ID STATE
wait_for_payout() {
  for attempt in $(seq 1 40); do
    answer="$(curl -fsS "$LEDGER_URL/payouts/$1" -H "Authorization: Bearer $SITI")"
    [[ "$(echo "$answer" | field state)" == "$2" ]] && echo "$answer" && return
    sleep 0.5
  done
  fail "the payout did not become $2: $answer"
}

echo "5. Budi gives 5000 back, but cannot give back more than he got"
BUDI="$(login budi)"
refund="$(post "/transfers/$id/refunds" "$BUDI" "$KEY-refund" '{"amount":5000}')"
echo "$refund"
[[ "$refund" == *$'\n201' ]] || fail "the refund was not created"
too_much="$(post "/transfers/$id/refunds" "$BUDI" "$KEY-refund-2" '{"amount":20001}')"
echo "$too_much"
[[ "$too_much" == *'"code":"refund_exceeds_payment"'* ]] || fail "the refund was too large and not refused"

echo "6. A payout. The bank pays and then goes silent, so the ledger cannot know"
bank_fault SILENT_AFTER_PAYING
payout_id="$(payout silent 1234567890 10000 | field id)"
wait_for_payout "$payout_id" PAID
bank_fault NONE
bank_and_books_agree
echo "The bank paid once: its total and our books agree."

echo "7. A payout to an account that does not exist. The money comes back"
wait_for_payout "$(payout rejected 0001234567 10000 | field id)" FAILED

echo "8. The bank never answers about a payout, so two people decide"
bank_fault SILENT_WITHOUT_PAYING
open="$(payout decide 1234567890 10000 | field id)"
proposal_answer() {
  post "/operations/payouts/$open/proposals" "$OPERATOR" - '{"outcome":"FAILED","reason":"The bank help desk has no such payment"}'
}
for attempt in $(seq 1 60); do
  answer="$(proposal_answer)"
  # Refused until the payout is stuck, and for the seconds in which a worker is asking the bank.
  [[ "$answer" == *'"code":"too_early"'* || "$answer" == *'"code":"bank_is_being_asked"'* ]] || break
  sleep 1
done
echo "$answer"
[[ "$answer" == *$'\n201' ]] || fail "the proposal was not accepted"
proposal="$(sed -n 's/.*"id":\([0-9]*\).*/\1/p' <<<"$answer")"
alone="$(post "/operations/proposals/$proposal/review" "$OPERATOR" - '{"approve":true}')"
echo "$alone"
[[ "$alone" == *'"code":"second_person_needed"'* ]] || fail "one person decided alone"
OPERATOR2="$(login operator2)"
for attempt in $(seq 1 30); do
  approved="$(post "/operations/proposals/$proposal/review" "$OPERATOR2" - '{"approve":true}')"
  [[ "$approved" == *'"code":"bank_is_being_asked"'* ]] || break
  sleep 1
done
[[ "$approved" == *204 ]] || fail "the second person could not approve: $approved"
wait_for_payout "$open" FAILED
bank_fault NONE
bank_and_books_agree

echo "9. The statement of the bank, compared line by line with our payouts"
statement="$(post /operations/bank-statement/read "$OPERATOR" - '')"
echo "$statement"
[[ "$statement" == *'"agrees":true'* ]] || fail "the statement of the bank and the books differ"

echo "10. Reconciliation: postings sum to zero, match the balances and the open payouts"
report="$(curl -fsS "$LEDGER_URL/reconciliation" -H "Authorization: Bearer $OPERATOR")"
echo "$report"
[[ "$report" == *'"balanced":true'* ]] || fail "the ledger does not balance"

echo "11. Logging out ends the token"
logout="$(post /auth/logout "$SITI" - '')"
after="$(curl -sS -o /dev/null -w '%{http_code}' "$LEDGER_URL/accounts" -H "Authorization: Bearer $SITI")"
case "${logout: -3} $after" in
  "204 401") echo "The token does not work any more." ;;
  "503 200") echo "Redis is not running, so the token works until its time is over. The answer said so." ;;
  *) fail "logout answered $logout, and the token then got $after" ;;
esac

echo "All checks passed."
