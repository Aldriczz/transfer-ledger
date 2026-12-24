// Reads the state of the platform every two seconds and writes it into the page.
// All text goes in through textContent, so a customer cannot place HTML in an account name.

const REFRESH_MS = 2000;
const STATES = { RESERVED: 'Reserved', SUBMITTED: 'Waiting', PAID: 'Paid', FAILED: 'Returned' };
const STATE_MARKS = { RESERVED: 'in-transit', SUBMITTED: 'in-transit', PAID: 'paid-out', FAILED: 'failed' };
const KINDS = { TRANSFER: 'Payment', REFUND: 'Refund', PAYOUT: 'Payout' };
const FAULTS = {
	NONE: ['Works normally', 'Pays and answers at once'],
	SLOW: ['Slow', 'Every answer takes 1.5 seconds'],
	REJECT: ['Refuses payments', 'Customers get their money back'],
	SILENT_AFTER_PAYING: ['Pays, then goes silent', 'The ledger must not pay again'],
	SILENT_WITHOUT_PAYING: ['Goes silent without paying', 'Looks the same from here'],
	OFFLINE: ['Offline', 'Payouts wait and become visible'],
	PAYS_TWICE: ['Pays twice', 'Only its statement shows it'],
};

const OUTCOMES = { PAID: 'paid', FAILED: 'not paid' };
const DIFFERENCES = {
	UNKNOWN_PAYMENT: d => `The bank paid ${rupiah(d.bankAmount)} for something that is not ours: ${d.key}`,
	PAID_TWICE: d => `Paid twice: ${rupiah(d.bankAmount)} in total for payout ${d.key}`,
	WRONG_AMOUNT: d => `The bank paid ${rupiah(d.bankAmount)}, and our books say ${d.booksAmount === null ? 'nothing' : rupiah(d.booksAmount)}: payout ${d.key}`,
	NOT_PAID_HERE: d => `The bank paid ${rupiah(d.bankAmount)}, and our books say that it failed: payout ${d.key}`,
	MISSING_AT_BANK: d => `Our books say ${rupiah(d.booksAmount)} was paid, and the bank does not have it: payout ${d.key}`,
};

const $ = id => document.getElementById(id);
const rupiah = amount => 'Rp ' + amount.toLocaleString('en-US');
const clock = instant => new Date(instant).toLocaleTimeString('en-GB');

// The token stays in this tab and is gone when it closes.
let token = sessionStorage.getItem('token');
let paused = false;
let lastSuccess = null;
let stuckBusy = new Set();
let refreshesWithDifference = 0;

class ApiError extends Error {
	constructor(status, detail) {
		super(detail);
		this.status = status;
	}
}

async function api(path, options = {}) {
	const response = await fetch(path, {
		...options,
		headers: { ...(token && { Authorization: 'Bearer ' + token }), 'Content-Type': 'application/json' },
	});
	const text = await response.text();
	const body = text ? JSON.parse(text) : null;
	if (!response.ok) {
		throw new ApiError(response.status, body?.detail ?? 'The ledger answered with an error.');
	}
	return body;
}

/** element('td', 'wide', 'text' or child nodes) */
function element(tag, className, ...children) {
	const node = document.createElement(tag);
	if (className) node.className = className;
	node.append(...children);
	return node;
}

// ---------- Login ----------

function showLogin(problem = '') {
	token = null;
	sessionStorage.removeItem('token');
	$('page').hidden = $('controls').hidden = true;
	$('login').hidden = false;
	$('login-problem').textContent = problem;
	$('username').focus();
}

function showPage() {
	$('login').hidden = true;
	$('page').hidden = $('controls').hidden = false;
	refresh();
}

$('login').addEventListener('submit', async event => {
	event.preventDefault();
	const button = event.submitter ?? $('login').querySelector('button');
	button.disabled = true;
	try {
		const login = await api('/auth/token', {
			method: 'POST',
			body: JSON.stringify({ username: $('username').value, password: $('password').value }),
		});
		token = login.accessToken;
		await api('/operations/overview');
		sessionStorage.setItem('token', token);
		$('password').value = '';
		showPage();
	}
	catch (e) {
		showLogin(e instanceof ApiError
			? (e.status === 403 ? 'This account is not an operator.' : e.message)
			: 'The ledger does not answer. Is it running?');
	}
	finally {
		button.disabled = false;
	}
});
$('logout').addEventListener('click', async () => {
	let problem = '';
	try {
		await api('/auth/logout', { method: 'POST' });
	}
	catch (e) {
		// A token that is over needs no logout.
		if (e.status !== 401) problem = 'This page has forgotten your login. The ledger could not end it, so it ends by itself within 30 minutes.';
	}
	showLogin(problem);
});

$('pause').addEventListener('click', () => {
	paused = !paused;
	$('pause').textContent = paused ? 'Resume updates' : 'Pause updates';
	showFreshness();
	if (!paused) refresh();
});

// ---------- Drawing ----------

/** What the bank says it has paid, minus what our books say. Null while the bank does not answer. */
function bankDifference(bank, overview) {
	return bank?.answering ? bank.paidTotal - overview.money.paidOut : null;
}

/** The money of open payouts is still set aside, so the bank can be ahead by at most that. */
function openPayoutsExplain(difference, overview) {
	return difference >= 0 && difference <= overview.openPayouts.total;
}

function drawVerdict(overview, bank, statement) {
	const { money, openPayouts, outbox } = overview;
	// Bank and books are read one after the other, so a difference counts only when the next refresh has it too.
	const difference = bankDifference(bank, overview);
	refreshesWithDifference = difference ? refreshesWithDifference + 1 : 0;
	const differs = refreshesWithDifference >= 2;
	const addsUp = money.cameIn + money.missing === money.withCustomers + money.inTransit + money.paidOut
		&& money.inTransit === openPayouts.total;
	let title, detail, alarm = true;
	if (!addsUp) {
		title = 'The books do not add up.';
		detail = 'Run the full check below. It names the accounts and transfers that are wrong.';
	}
	else if (statement.startedAgain) {
		title = 'The statement of the bank starts again.';
		detail = 'Its last line had a smaller number than before, so payments may be missing in the comparison. Talk to the bank.';
	}
	else if (statement.differences.length > 0) {
		title = statement.differences.length === 1 ? 'One payment differs from the bank.' : `${statement.differences.length} payments differ from the bank.`;
		detail = 'The statement of the bank names them below. Nothing is corrected automatically.';
	}
	else if (differs && !openPayoutsExplain(difference, overview)) {
		title = 'The bank and the books disagree.';
		detail = `The bank has paid ${rupiah(Math.abs(difference))} ${difference > 0 ? 'more' : 'less'} than the books say. The open payouts do not explain it.`;
	}
	else if (openPayouts.needPerson > 0) {
		title = openPayouts.needPerson === 1 ? 'One payout needs a person.' : `${openPayouts.needPerson} payouts need a person.`;
		detail = 'Trying again will probably not finish it. The money stays set aside until somebody has talked to the bank and two operators agree.';
	}
	else if (openPayouts.stuck > 0) {
		title = openPayouts.stuck === 1 ? 'One payout needs a look.' : `${openPayouts.stuck} payouts need a look.`;
		detail = 'The bank has given no clear answer for too long. The money is set aside, and nothing is paid twice.';
	}
	else if (bank && !bank.answering) {
		title = 'The bank is not answering.';
		detail = 'New payouts wait with their money set aside. Payments between customers work as usual.';
	}
	else if (outbox.oldestSeconds > 30) {
		title = 'Events are getting late.';
		detail = `The oldest one has been waiting for ${duration(outbox.oldestSeconds)}. Statements are behind, the ledger itself is correct.`;
	}
	else if (differs) {
		alarm = false;
		title = 'The bank is ahead of the books.';
		detail = `It has paid ${rupiah(difference)} that we have not heard about yet. That money is still set aside, and the next question will find it.`;
	}
	else {
		alarm = false;
		title = 'Every rupiah is accounted for.';
		const open = openPayouts.reserved + openPayouts.submitted;
		detail = open === 0 ? 'No payout is open, and the bank is answering.'
			: `${open === 1 ? 'One payout is' : open + ' payouts are'} on the way to the bank. Nothing needs you.`;
	}
	// Only touch the text when it changes. A screen reader announces each change.
	if ($('verdict').textContent !== title) $('verdict').textContent = title;
	if ($('verdict-detail').textContent !== detail) $('verdict-detail').textContent = detail;
	document.querySelector('.verdict').classList.toggle('alarm', alarm);
}

function drawMoney(money) {
	$('money').hidden = false;
	$('came-in').textContent = rupiah(money.cameIn);
	$('with-customers').textContent = rupiah(money.withCustomers);
	$('in-transit').textContent = rupiah(money.inTransit);
	$('paid-out').textContent = rupiah(money.paidOut);
	$('missing').textContent = money.missing === 0 ? ''
		: `${rupiah(money.missing)} of it is missing: the bank paid it after customers had already got it back. Somebody must talk to them.`;
	const strip = { 'strip-customers': money.withCustomers, 'strip-transit': money.inTransit, 'strip-paid': money.paidOut };
	for (const [id, amount] of Object.entries(strip)) {
		$(id).hidden = amount === 0;
		$(id).style.flexGrow = amount;
		$(id).style.minWidth = '6px'; // A small amount must not disappear.
	}
}

function duration(seconds) {
	return seconds < 60 ? seconds + ' s' : seconds < 3600 ? Math.floor(seconds / 60) + ' min' : Math.floor(seconds / 3600) + ' h';
}

function ago(instant, now) {
	return duration(Math.max(0, Math.round((new Date(now) - new Date(instant)) / 1000)));
}

/** Replaces only the rows that changed, so that keyboard focus and text selection survive a refresh. */
function drawRows(container, items, build) {
	const existing = new Map([...container.children].map(row => [row.dataset.id, row]));
	const firstDraw = !container.dataset.drawn;
	container.dataset.drawn = 'yes';
	const rows = items.map(item => {
		const content = JSON.stringify(item);
		const old = existing.get(item.id);
		if (old?.dataset.content === content) {
			// Moving a row restarts its animation, so the mark goes first.
			old.classList.remove('new');
			return old;
		}
		const row = build(item);
		row.dataset.id = item.id;
		row.dataset.content = content;
		if (!old && !firstDraw) row.classList.add('new');
		if (old?.contains(document.activeElement)) queueMicrotask(() => row.querySelector('button')?.focus());
		return row;
	});
	if (rows.length !== container.children.length || rows.some((row, i) => row !== container.children[i])) {
		container.replaceChildren(...rows);
	}
}

function cell(className, ...children) {
	const td = element('td', className, ...children);
	td.setAttribute('role', 'cell');
	return td;
}

function tableRow(...cells) {
	const tr = element('tr', '', ...cells);
	tr.setAttribute('role', 'row');
	return tr;
}

function drawPayouts(payouts) {
	$('payouts-empty').hidden = payouts.length > 0;
	$('payouts-table').hidden = payouts.length === 0;
	drawRows($('payouts'), payouts, p => {
		const attempts = p.attempts === 1 ? '1 attempt' : p.attempts + ' attempts';
		const story = {
			RESERVED: 'Money set aside',
			SUBMITTED: p.lastProblem ? `${p.lastProblem}, ${attempts}` : 'Asked, no answer yet',
			PAID: p.attempts === 1 ? 'Confirmed' : `Confirmed after ${attempts}`,
			FAILED: p.lastProblem ?? 'Refused by the bank',
		}[p.state];
		return tableRow(
			cell('state', element('i', STATE_MARKS[p.state]), STATES[p.state]),
			cell('bank', `${p.bankCode} ...${p.accountEnd}`),
			cell('number', rupiah(p.amount)),
			cell('wide', story[0].toUpperCase() + story.slice(1)),
			cell('number last', clock(p.createdAt)));
	});
}

function drawStuck(stuck, now) {
	$('stuck-empty').hidden = stuck.length > 0;
	$('stuck').hidden = stuck.length === 0;
	const items = stuck.map(p => ({ ...p, waiting: ago(p.createdAt, now), busy: stuckBusy.has(p.id) }));
	drawRows($('stuck'), items, p => {
		const button = element('button', '', p.busy ? 'Asking the bank' : 'Ask the bank now');
		button.type = 'button';
		button.disabled = p.busy;
		button.setAttribute('aria-label', `Ask the bank now about ${rupiah(p.amount)} to ${p.bankCode} ending in ${p.accountEnd}`);
		button.addEventListener('click', () => checkNow(p.id));
		const problem = p.lastProblem ?? 'not tried yet';
		const text = element('div', '',
			element('strong', 'amount', rupiah(p.amount)), ` to ${p.bankCode} ...${p.accountEnd}`,
			element('p', '', `Open for ${p.waiting}, ${p.attempts} attempts. Last problem: ${problem}.`
				+ (p.needsPerson && !p.proposal ? ' Trying again will probably not help. Talk to the bank.' : '')));
		const actions = element('div', 'actions', button);
		if (p.proposal) {
			const { id, outcome, reason, proposedBy, yours } = p.proposal;
			text.append(element('p', 'proposal', `${yours ? 'You propose' : proposedBy + ' proposes'}: ${OUTCOMES[outcome]}. Reason: ${reason}`,
				element('small', '', yours ? 'Another operator has to approve it.' : 'Check the reason yourself before you approve.')));
			if (!yours) {
				actions.append(action(outcome === 'PAID' ? 'Approve: it was paid' : `Approve: give ${rupiah(p.amount)} back`,
					'main-action', () => review(id, true)));
			}
			actions.append(action(yours ? 'Take it back' : 'Refuse', '', () => review(id, false)));
		}
		else {
			actions.append(action('Decide', '', () => openDecision(p)));
		}
		return element('li', '', text, actions);
	});
}

function action(text, className, run) {
	const button = element('button', className, text);
	button.type = 'button';
	button.addEventListener('click', run);
	return button;
}

function drawDecisions(decisions) {
	$('decisions-section').hidden = decisions.length === 0;
	drawRows($('decisions'), decisions, d => {
		const later = d.bankAnswer === null ? 'The bank has not answered since. It is still asked.'
			: !d.corrected ? 'Later the bank confirmed it.'
			: d.bankAnswer === 'PAID' ? 'Later the bank said that it had paid. The books follow the bank, and the customer has the money twice.'
			: 'Later the bank said that it had not paid. The customer got the money back.';
		return element('li', '',
			element('strong', 'amount', rupiah(d.amount)), ` to ${d.bankCode} ...${d.accountEnd}: ${OUTCOMES[d.outcome]}`,
			element('p', '', `${d.proposedBy} proposed, ${d.approvedBy} approved at ${clock(d.decidedAt)}. Reason: ${d.reason}`),
			element('p', d.corrected ? 'problem' : 'hint', later));
	});
}

function drawStatement({ readAt, startedAgain, lines, total, differences }) {
	$('statement').textContent = readAt === null ? 'Not read yet.'
		: `${lines === 1 ? '1 payment' : lines.toLocaleString('en-US') + ' payments'}, ${rupiah(total)}, read at ${clock(readAt)}. `
			+ (startedAgain ? 'The bank went back to a smaller line number.' : differences.length === 0 ? 'All of it matches our books.' : 'These differ:');
	drawRows($('differences'), differences.map(d => ({ ...d, id: d.kind + d.key })), d => element('li', '', DIFFERENCES[d.kind](d)));
	$('differences').hidden = differences.length === 0;
	$('restart').hidden = !startedAgain;
}

function drawMovements(movements) {
	$('movements-empty').hidden = movements.length > 0;
	$('movements-table').hidden = movements.length === 0;
	drawRows($('movements'), movements, m => tableRow(
		cell('state', KINDS[m.kind]),
		cell('wide from', m.fromName),
		cell('wide to', m.toName),
		cell('number', rupiah(m.amount)),
		cell('number last', clock(m.createdAt))));
}

function drawBank(bank, overview, statement) {
	$('books-paid').textContent = rupiah(overview.money.paidOut);
	if (!bank?.answering) {
		$('bank-state').textContent = 'Not answering.';
		$('bank-paid').textContent = $('bank-difference').textContent = 'unknown';
		$('bank-explanation').textContent = 'Payouts are retried until the bank answers again.';
		return;
	}
	$('bank-state').textContent = `Answers in ${bank.millis} ms.`;
	$('bank-paid').textContent = rupiah(bank.paidTotal);
	const difference = bankDifference(bank, overview);
	$('bank-difference').textContent = rupiah(difference);
	$('bank-explanation').textContent = difference === 0 ? 'Both sides agree.'
		: statement.differences.length > 0 ? 'The statement below names the payments that differ.'
		: openPayoutsExplain(difference, overview)
			? 'The bank has paid something that we have not heard about yet. The next question will find it.'
			: 'This is more than the open payouts explain. Compare the payments one by one.';
}

function drawOutbox({ pending, oldestSeconds }) {
	$('outbox').textContent = pending === 0 ? 'All handed to Kafka. The statement service reads them from there.'
		: `${pending.toLocaleString('en-US')} waiting, the oldest for ${duration(oldestSeconds)}.`;
}

function showFreshness() {
	$('freshness').textContent = (paused ? 'Paused, ' : '') + (lastSuccess ? 'as of ' + clock(lastSuccess) : 'reading the ledger');
}

// ---------- Actions ----------

async function checkNow(id) {
	stuckBusy.add(id);
	refresh();
	try {
		await api(`/operations/payouts/${id}/check`, { method: 'POST' });
	}
	catch (e) {
		// 404: it got its result in the meantime. The next refresh shows it.
		if (e.status !== 404) $('connection-problem').textContent = e.message;
	}
	// A worker needs a moment to pick it up and to hear from the bank.
	setTimeout(() => stuckBusy.delete(id), 4000);
}

let deciding = null;

function openDecision(payout) {
	deciding = payout.id;
	$('decide-form').reset();
	$('decide-problem').textContent = '';
	$('decide-payout').textContent = `${rupiah(payout.amount)} to ${payout.bankCode} ...${payout.accountEnd}, payout ${payout.id}`;
	$('decide').showModal();
}

$('decide-cancel').addEventListener('click', () => $('decide').close());
$('decide-form').addEventListener('submit', async event => {
	event.preventDefault();
	event.submitter.disabled = true;
	try {
		await api(`/operations/payouts/${deciding}/proposals`, {
			method: 'POST',
			body: JSON.stringify({ outcome: new FormData($('decide-form')).get('outcome'), reason: $('reason').value }),
		});
		$('decide').close();
		refresh();
	}
	catch (e) {
		$('decide-problem').textContent = e.message;
	}
	event.submitter.disabled = false;
});

async function review(proposal, approve) {
	try {
		await api(`/operations/proposals/${proposal}/review`, { method: 'POST', body: JSON.stringify({ approve }) });
		$('action-problem').textContent = '';
	}
	catch (e) {
		$('action-problem').textContent = e.message;
	}
	refresh();
}

for (const [id, action] of [['read-statement', 'read'], ['clear-restart', 'clear-restart']]) {
	$(id).addEventListener('click', async () => {
		$(id).disabled = true;
		try {
			drawStatement(await api(`/operations/bank-statement/${action}`, { method: 'POST' }));
			$('statement-problem').textContent = '';
		}
		catch (e) {
			$('statement-problem').textContent = e.message;
		}
		$(id).disabled = false;
	});
}

$('check').addEventListener('click', async () => {
	$('check').disabled = true;
	$('check-result').textContent = 'Adding up';
	try {
		const report = await api('/reconciliation');
		$('check-result').textContent = report.balanced
			? `Balanced at ${clock(new Date())}. Postings, balances, payouts and refunds all match.`
			: `Not balanced. Wrong accounts: ${report.wrongBalances.map(w => w.accountId).join(', ') || 'none'}. `
				+ `Wrong transfers: ${report.wrongTransfers.join(', ') || 'none'}. `
				+ `Wrong payouts: ${report.wrongPayouts.join(', ') || 'none'}. `
				+ `Wrong decisions: ${report.wrongDecisions.join(', ') || 'none'}. `
				+ `Payments with wrong refunds: ${report.wronglyRefunded.join(', ') || 'none'}. `
				+ `In transit ${rupiah(report.payoutsInTransit)}, open payouts ${rupiah(report.openPayouts)}. `
				+ `Paid out ${rupiah(report.paidOut)}, paid payouts ${rupiah(report.paidPayouts)}.`;
	}
	catch (e) {
		$('check-result').textContent = 'The check did not finish: ' + e.message;
	}
	$('check').disabled = false;
});

for (const [fault, [name, effect]] of Object.entries(FAULTS)) {
	const button = element('button', '', name, element('small', '', effect));
	button.type = 'button';
	button.dataset.fault = fault;
	button.addEventListener('click', async () => {
		try {
			drawFault(await api('/operations/bank/fault', { method: 'PUT', body: JSON.stringify({ fault }) }));
			$('fault-problem').textContent = '';
		}
		catch (e) {
			$('fault-problem').textContent = e.message;
		}
	});
	$('fault-buttons').append(button);
}

function drawFault({ fault }) {
	for (const button of $('fault-buttons').children) {
		button.setAttribute('aria-pressed', button.dataset.fault === fault);
	}
}

// ---------- The loop ----------

let running = false;

async function refresh() {
	if (running || !token) return;
	running = true;
	try {
		const [overview, bank, statement] = await Promise.all([
			api('/operations/overview'), api('/operations/bank'), api('/operations/bank-statement')]);
		if (!token) return;
		if (overview.demo) {
			$('faults').hidden = false;
			drawFault(await api('/operations/bank/fault').catch(() => ({})));
		}
		drawVerdict(overview, bank, statement);
		drawMoney(overview.money);
		drawStuck(overview.stuckPayouts, overview.at);
		drawDecisions(overview.decisions);
		drawStatement(statement);
		drawPayouts(overview.recentPayouts);
		drawMovements(overview.recentMovements);
		drawBank(bank, overview, statement);
		drawOutbox(overview.outbox);
		lastSuccess = overview.at;
		$('connection-problem').textContent = '';
		showFreshness();
	}
	catch (e) {
		if (e.status === 401) {
			showLogin('Your login has expired. Please log in again.');
		}
		else {
			$('connection-problem').textContent = lastSuccess
				? `The ledger does not answer. These numbers are from ${clock(lastSuccess)}. Trying again.`
				: 'The ledger does not answer. Trying again.';
		}
	}
	finally {
		running = false;
	}
}

// Nobody looks at a hidden tab, so it does not ask.
setInterval(() => { if (!paused && !document.hidden) refresh(); }, REFRESH_MS);
document.addEventListener('visibilitychange', () => { if (!paused && !document.hidden) refresh(); });

if (token) showPage(); else showLogin();
