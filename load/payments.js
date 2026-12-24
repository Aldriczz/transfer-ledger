// Load test against the running demo. Everything runs on one computer, so the numbers compare two versions
// of the code on that computer. They do not say what a server would do.
//
//   bash scripts/get-tools.sh                         once
//   ./gradlew demo -Pload-test                     in another terminal
//   tools/k6 run -e DURATION=10s load/payments.js     warm-up, not counted
//   tools/k6 run load/payments.js                     300 payments a second for one minute
//   tools/k6 run -e VUS=32 load/payments.js           as fast as 32 clients can go
//
// It fails when requests fail or get slow, when statements fall behind, or when the ledger does not balance afterwards.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const LEDGER = __ENV.LEDGER_URL || 'http://127.0.0.1:3200';
const STATEMENTS = __ENV.STATEMENT_URL || 'http://127.0.0.1:3201';
const RATE = Number(__ENV.RATE || 300);
const VUS = Number(__ENV.VUS || 0);
const DURATION = __ENV.DURATION || '60s'; // in seconds
const PAYOUT_SHARE = Number(__ENV.PAYOUT_SHARE || 0);
const ACCOUNTS = 100;
const PARTITIONS = 3;
const FUNDING = '00000000-0000-4000-8000-0000000000a1';

const statementDelay = new Trend('statement_delay_seconds');
const outboxWaiting = new Trend('outbox_waiting');
const consumerLag = new Trend('consumer_lag');
const catchUpSeconds = new Trend('catch_up_seconds');
const balanced = new Rate('ledger_balanced');

export const options = {
  setupTimeout: '3m',
  teardownTimeout: '10m',
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    payments: VUS > 0
      ? { executor: 'constant-vus', vus: VUS, duration: DURATION, exec: 'pay' }
      // An open model: new payments arrive also when earlier ones are slow, as real customers do.
      : { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 50, maxVUs: 400, exec: 'pay' },
    watch: { executor: 'constant-vus', vus: 1, duration: DURATION, exec: 'watch' },
    // A statement can be far behind at the end, and that is the longest wait of all.
    customer: { executor: 'constant-vus', vus: 1, duration: DURATION, gracefulStop: '5m', exec: 'customer' },
  },
  thresholds: {
    'http_req_failed{scenario:payments}': ['rate<0.001'],
    'http_req_duration{scenario:payments}': ['p(95)<100'],
    'statement_delay_seconds': ['max<5'],
    'dropped_iterations': ['count<1'],
    'ledger_balanced': ['rate==1'],
  },
};

const json = (token, key) => ({
  headers: { 'Content-Type': 'application/json', ...(token && { Authorization: `Bearer ${token}` }), ...(key && { 'Idempotency-Key': key }) },
});

function login(username) {
  const response = http.post(`${LEDGER}/auth/token`, JSON.stringify({ username, password: 'demo-password' }), json(''));
  if (response.status !== 200) throw new Error(`login failed: ${response.status} ${response.body}`);
  return response.json('accessToken');
}

function openAccounts(token, operator, count = ACCOUNTS) {
  const ids = [];
  for (let i = 0; i < count; i++) {
    const id = http.post(`${LEDGER}/accounts`, JSON.stringify({ name: 'Load test' }), json(token)).json('id');
    const funded = http.post(`${LEDGER}/transfers`,
      JSON.stringify({ fromAccountId: FUNDING, toAccountId: id, amount: 1000000000 }), json(operator, `fund-${id}`));
    if (funded.status !== 201) throw new Error(`funding failed: ${funded.body}`);
    ids.push(id);
  }
  return ids;
}

export function setup() {
  const operator = login('operator');
  const siti = login('siti');
  const budi = login('budi');
  const data = { operator, customer: { token: siti, accounts: openAccounts(siti, operator, 2) }, sides: [
    { token: siti, accounts: openAccounts(siti, operator) },
    { token: budi, accounts: openAccounts(budi, operator) },
  ] };
  // The statement service shows this number up to a minute after its first event.
  while (lag() !== 0) sleep(1);
  data.run = Date.now();
  return data;
}

const pick = list => list[Math.floor(Math.random() * list.length)];

export function pay({ sides, run }) {
  const [from, to] = Math.random() < 0.5 ? sides : [sides[1], sides[0]];
  const key = `${run}-${__VU}-${__ITER}`;
  if (Math.random() < PAYOUT_SHARE) {
    const response = http.post(`${LEDGER}/payouts`, JSON.stringify({ fromAccountId: pick(from.accounts), bankCode: 'BCA',
      accountNumber: '1234567890', amount: 100 }), json(from.token, key));
    check(response, { 'payout accepted': r => r.status === 202 });
    return;
  }
  const response = http.post(`${LEDGER}/transfers`, JSON.stringify({ fromAccountId: pick(from.accounts),
    toAccountId: pick(to.accounts), amount: 1 + Math.floor(Math.random() * 100) }), json(from.token, key));
  check(response, { 'payment created': r => r.status === 201 });
}

const overview = operator => http.get(`${LEDGER}/operations/overview`, json(operator)).json();

/** Events that are in Kafka but not yet in a statement, over all partitions. */
function lag() {
  // Kafka reports each partition twice, once with the dot of the topic name replaced by "_".
  const lines = http.get(`${STATEMENTS}/actuator/prometheus`).body.split('\n')
    .filter(line => line.startsWith('kafka_consumer_fetch_manager_records_lag{') && line.includes('topic="ledger.transfer-completed"'));
  return lines.length < PARTITIONS ? null : lines.reduce((sum, line) => sum + Number(line.split(' ').pop()), 0);
}

export function watch({ operator }) {
  outboxWaiting.add(overview(operator).outbox.pending);
  consumerLag.add(lag());
  sleep(1);
}

/** Pays, then looks at the statement until the payment is there. This is the delay that a customer notices. */
export function customer({ customer: { token, accounts: [from, to] }, run }) {
  const payment = http.post(`${LEDGER}/transfers`, JSON.stringify({ fromAccountId: from, toAccountId: to, amount: 1 }),
    json(token, `${run}-customer-${__ITER}`));
  if (payment.status !== 201) return; // nothing to wait for
  const paid = Date.now();
  const newest = () => {
    const response = http.get(`${STATEMENTS}/accounts/${from}/statement?limit=1`, json(token));
    return response.status === 200 && response.json('lines.0.transferId');
  };
  while (newest() !== payment.json('id')) sleep(0.1);
  statementDelay.add((Date.now() - paid) / 1000);
  sleep(1);
}

/** Waits until every event is in a statement and every payout is final, then adds up the whole ledger. */
export function teardown({ operator, run }) {
  const lastPayment = run + parseInt(DURATION) * 1000;
  const busy = () => {
    const { outbox, openPayouts } = overview(operator);
    return outbox.pending > 0 || openPayouts.total > 0 || lag() !== 0;
  };
  while (busy() && Date.now() - lastPayment < 540000) sleep(0.5);
  catchUpSeconds.add((Date.now() - lastPayment) / 1000);
  const report = http.get(`${LEDGER}/reconciliation`, { ...json(operator), timeout: '120s' }).json();
  balanced.add(report.balanced === true);
}
