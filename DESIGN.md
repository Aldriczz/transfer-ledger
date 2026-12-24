# Design: from wallet transfers to a payment platform

This was written before the code of the second version and updated where the code taught something new. The README explains how to run the result.

## One idea carries everything

Every movement of money is one row in `transfers` with two rows in `postings` that sum to zero. Payouts and refunds do not get their own way to move money. They use the same one, with a `kind` of `TRANSFER`, `REFUND` or `PAYOUT`. So idempotency keys, the append-only rule, events, statements and reconciliation work for them without new code.

Three system accounts exist. Nobody can log in as their owner, and nobody can send a transfer to them.

| Account | Meaning |
|---|---|
| Payouts in transit | Money that left a customer and has not reached a final result |
| Paid out through the bank | Money that the bank has confirmed as paid |
| Missing after late payments | Below zero by the money that the bank paid although people had given it back to the customer |

## Payouts

### States

```mermaid
stateDiagram-v2
    [*] --> RESERVED: customer asks, money moves to "in transit"
    RESERVED --> SUBMITTED: a worker claims it, before the first call to the bank
    SUBMITTED --> SUBMITTED: no clear answer, ask again later
    SUBMITTED --> PAID: the bank says "paid"
    SUBMITTED --> FAILED: the bank says "rejected"
    PAID --> [*]
    FAILED --> [*]
```

`SUBMITTED` means "the bank may know about this". It is saved **before** the call, so after a crash the next worker knows that it must ask first.

"Stuck" is not a state. It is a question about time: not final after `payouts.stuck-after`. A stuck payout is still retried.

"Needs a person" is not a state either. It is a mark on an open payout: the last answer was clear, but trying again will probably not help. Operators see it at once and with other words than a silent bank. It is still retried once a minute, because somebody at the bank or here may repair the cause. The mark goes away with the next answer that says something else.

### Postings

| Step | Customer | In transit | Paid out |
|---|---:|---:|---:|
| Requested | -100 | +100 | |
| Bank says paid | | -100 | +100 |
| Bank says rejected | +100 | -100 | |

At every moment the balance of "in transit" equals the sum of all payouts that are not final, and the balance of "paid out" equals the sum of all paid ones. Reconciliation checks both. It also checks each record by itself, because two mistakes can cancel each other out in a sum:

- A transfer has exactly the two postings that its accounts and its amount describe.
- A paid payout ended in "paid out", and a failed one ended in the account it came from, with the same amount.
- Refunds go the opposite way of their payment, and together they are not larger.

The transfer that finishes a payout uses the idempotency key `finish-<payout id>`, for paid and for rejected. The unique rule on that key means a payout can be paid or given back once, and never both. The database enforces it even if the Java code is wrong.

### The steps of a worker

1. **Claim**, in a short transaction: take payouts that are due with `FOR UPDATE SKIP LOCKED`, set `SUBMITTED`, and set `claimed_until` to now plus a lease. Commit. The lease has its own column, because `next_attempt_at` answers another question: an operator may ask for an attempt now, and that must not take a payout away from the worker that holds it.
2. **Call the bank** with no transaction and no lock. If the payout was `SUBMITTED` before, ask for its status first. Only when the bank does not know the key, send the payment. The key is always the payout id. At most 20 calls run at once in one instance, and a payout is claimed only when one of these slots is free. So one slow answer takes one slot and does not hold up the others. When every answer is slow, 20 slots are the limit: with answers of 1.5 seconds, one instance finishes about 13 payouts a second.
3. **Finish**, in a second short transaction: lock the payout, check that it is not final, move the money, save the state. Without a clear answer, only plan the next attempt.

### What the answers mean

| Answer | Meaning | Action |
|---|---|---|
| `PAID` | Final | Settle |
| `REJECTED` | Final | Give the money back |
| Status request: 404 | The bank does not know the key *yet* | Send again with the same key. Never give the money back: the first request may still be on its way |
| Status request: 404, and the first attempt is older than `payouts.key-lifetime` | The bank may have *forgotten* the key | Do not send. Mark it for a person, and keep asking |
| Any other 4xx, and 404 for the payment itself | The bank calls the request wrong. The address, our key for the bank or the data may be wrong | Mark it for a person, wait, then ask. Never give the money back: an earlier attempt may have worked |
| An answer that names another key or another amount | Unknown. It is not about this payout | Wait, then ask |
| Timeout, connection error, 5xx, 408, 425, 429, anything else | Unknown | Wait, then ask |

### Failure cases

| What happens | Why it stays correct |
|---|---|
| Crash after the request was saved | The payout is `RESERVED`. A worker finds it |
| Crash after the claim, before the call | The lease ends, the next worker asks, the bank answers 404, the payment is sent |
| Timeout after the bank paid | The next attempt asks and hears `PAID` |
| Crash after the answer, before the finish | The same as above |
| Two instances at once | `SKIP LOCKED` and the lease give each payout to one of them |
| A worker freezes for longer than its lease | Two workers call the bank with one key, so the bank pays once. The second finish sees a final state. Each claim has a number, so a late "no answer" does not end the claim of the next worker |
| The bank is away for hours | Retries slow down to one a minute. The payout becomes stuck, and operators see it |

The design depends on one promise of the bank: one key is paid at most once. Banks and payment providers often limit this promise in time. So `payouts.key-lifetime` (23 hours here) must be shorter than the time the bank promises. It counts from the first attempt, because the bank cannot know the key before that. Without such a promise no design on our side can be both automatic and safe, and unclear payouts would need a person.

## A decision by two people

Some payouts never get an answer: the bank has forgotten the key, or calls the request wrong. Then somebody calls the bank. What the bank says on the phone must get into the books, and one person alone must not be able to do that, because "it failed, give the money back" is also how a thief would do it.

1. An operator proposes "paid" or "not paid" with a reason, for example the reference number of the bank. This is possible only for a payout that is stuck or needs a person, and that no worker is asking the bank about at this moment. It must not be his own payout.
2. From then on the payout is still asked about, but no longer sent. Otherwise two people could decide "not paid" while the ledger pays.
3. Another operator approves or refuses. The one who proposed can take the proposal back, but not approve it.
4. The approval and the movement of money are one transaction. It uses the same `finish-<payout id>` key as an answer of the bank, so a payout still ends once.

Proposals and reviews are two tables that only grow. A review repeats who made the proposal. A foreign key makes sure that this copy is true, and a check refuses an approval by the same person. So the rule holds in the database without a trigger, also when the Java code is wrong.

### A late answer

The bank is still asked about a payout that people decided, once every ten minutes for seven days. Each answer is saved with the payout and shown.

| People decided | The bank says later | What happens |
|---|---|---|
| Paid | Paid | Confirmed |
| Not paid | Rejected | Confirmed |
| Paid | Rejected | The money goes from "paid out" back to the customer |
| Not paid | Paid | The customer has the money twice. The payout becomes paid, and the amount is booked from the account "Missing after late payments" to "paid out". That account goes below zero by what somebody has to get back from the customers |

The last case does not take the money from the customer's account. It may be spent already, and taking it is a decision for people.

| What can go wrong | Why it stays correct |
|---|---|
| The bank answers while the second person clicks | Both lock the payout first. The second one finds it final: the person gets `409` with the result, or the answer is saved as a late one |
| A worker has taken the payout while somebody proposes or approves | It may still send, so both are refused with `409` until it has ended, at most 15 seconds |
| A worker takes the payout at the moment of the proposal | Both lock the payout. The worker looks for a proposal only after it has the lock, in a statement of its own: the statement that took the lock still sees the tables as they were before |
| A worker freezes before it sends, and wakes up after the decision | The bank pays, and this is the last case of the table above |
| Two people approve at the same time | A unique rule allows one review for each proposal |
| One person has two accounts | The ledger cannot know that. It must be prevented where accounts are given out |

## The statement of the bank

Totals can agree by accident, and an answer to one question can be wrong. So the ledger also reads the statement of the bank, with one line for each payment that left the account, and compares line by line. The lines have numbers without gaps. The ledger asks for the lines after the last one it has, and stores them in a table that only grows.

| Difference | Meaning |
|---|---|
| Unknown payment | A line whose key is not one of our payouts |
| Paid twice | Two lines for one payout |
| Wrong amount | One line, but not the amount of the payout |
| Paid, but not in our books | Our books say that the payout failed |
| Missing at the bank | Our books say paid, for longer than an hour, and no line has come |

A line for a payout that is still open is no difference. It is an answer: the payout is finished with it. This also ends payouts whose key the bank has forgotten, without any person. For a payout that people decided, it is a late answer.

| What can go wrong | Why it stays correct |
|---|---|
| The import stops halfway, or two instances import together | The number is the primary key. The next import starts after the last line that was stored |
| The import is behind | "Missing at the bank" waits an hour. The report says up to which moment the statement was read |
| The bank starts again with line 1 | The bank names its last line. If that is smaller than ours, the report says so and an alert follows. This stays, because lines are skipped unseen as soon as the new numbers pass ours. An operator clears it after comparing by hand. When this happens between two readings and the numbers pass ours at once, only the missing payments show it, as "missing at the bank" |
| The bank does not answer | The report keeps its age, and an alert follows when it gets old |

A difference is shown and never repaired by the program.

## Refunds

A refund is a new transfer in the opposite direction with `refund_of` set to the payment. The owner of the account that *received* the payment makes it. Partial refunds are allowed until their sum reaches the payment.

The rule needs a lock. Two refunds of one payment always lock the same two accounts, so the second one waits and then sees the first in its sum.

Only a `TRANSFER` can be refunded. A refund of a refund, or of a returned payout, is refused.

## Waiting for a locked account

A request waits at most 2 seconds for a locked account (`lock_timeout`), and then gets `503` with the code `busy`. Without this limit, a few requests that wait for one account hold all ten database connections, and customers who have nothing to do with that account get errors too. The limit must be shorter than the time that a request waits for a free connection (3 seconds). Nothing was changed, so the client can send the same request with the same key again.

The limit softens the problem and does not remove it. An account that is locked again and again still takes connections away from the others.

## Tracing

One trace should cover the request, the outbox, Kafka and the statement. The outbox breaks it, because the publisher runs later on another thread. So the outbox row stores the W3C `traceparent` of the request, and the publisher continues from it. A payout row stores it too, so the calls to the bank appear in the trace of the customer's request.

## Sending events

The publisher takes 100 waiting rows, hands all of them to the Kafka client, then waits for the confirmations and marks the confirmed rows in one update. It repeats this until the queue is empty. The first version waited for each event before it sent the next. The load test showed that this could not keep up, see the README.

The order in which events arrive does not matter, because each one carries its own sequence number. One event that cannot be sent does not hold up the others.

The statement service reads the topic with three threads, one for each partition. More threads would have nothing to read.

## Dead letters and rebuilding

An event that cannot be read goes to the dead-letter topic. Kafka deletes it there after a week. So the statement service stores each one in a table, with the reason. An operator can send it again after the cause is repaired, or close it with a reason. A resent event is an ordinary event: a repeat changes nothing, and if it fails again it becomes a new dead letter.

Statements are a copy, so they can be made again. `POST /operations/statements/rebuild` of the statement service reads the whole history from the ledger, page by page, and makes its own table equal: missing lines are added, wrong ones corrected, unknown ones removed. Not from Kafka, because Kafka keeps the events for a week and the ledger keeps them for ever.

| What can go wrong | Why it stays correct |
|---|---|
| New events arrive during the rebuild | Both write the same line with the same number. The rebuild touches only lines older than a minute |
| A transfer gets its number, but is not committed yet when the page is read | Without care the rebuild would remove its line as unknown. The page therefore ends a minute ago, and a transaction here lasts seconds |
| It stops halfway | Each page is a transaction of its own, and all of them can be done again |
| Customers read in the meantime | They see each page change at once. No line disappears and comes back |

## Database users

Each service has two database users. The owner creates and changes the tables, and it is used only by the migration step (`java -jar ledger-api.jar migrate`), which runs and ends before the service starts. The service gets a user of its own and never sees the password of the owner. At the start it only compares the migrations it knows with those in the database, and it stops with a message when one is missing.

| Table | What the ledger's user may do |
|---|---|
| `transfers`, `postings`, `payout_proposals`, `payout_reviews`, `bank_statement_lines` | Read and add. These tables are history |
| `accounts` | Read, add an empty account, change the balance. It cannot add an account that starts with money or may go below zero |
| `payouts` | Read, add, change the progress. It cannot change the amount or the destination |
| `customers` | Read. It cannot make anybody an operator |
| `outbox` | Read, add, mark as sent, delete |

| What can go wrong | Why it stays correct |
|---|---|
| SQL injection or a mistake in the code tries to rewrite history | The user has no right to it. The triggers alone were not enough: a user who owns a table can switch its triggers off |
| The new service starts before its migration ran | It does not start, and the old instances keep serving |
| Old instances still run after the migration | Every migration must leave the tables usable for the version before it. A column or a table is dropped one release later than the code that used it |
| The statement service is taken over | Its user cannot even connect to the ledger's database |

The limit of this: the ledger's user must be able to add postings and to change balances, because that is its work. A thief with full control of the service can still write wrong history, but not without a trace: every row stays, and the reconciliation compares them.

## Signing in

### Keys

Tokens are signed with RS256. The ledger holds the private keys, and publishes the public ones at `/.well-known/jwks.json`. The statement service reads them there, so it can check tokens and cannot make them. RS256 and not ES256, because every request checks a signature and only a login makes one, and RSA is faster at checking.

A key is a file in a folder, and its name is the moment from which it signs, for example `2026-12-24T1200Z.pem`. Each instance reads the folder again every minute, publishes all keys in it, and signs with the newest one whose moment has come. Rotation is therefore one step: add a key that starts in an hour. The old file is deleted when the last token signed with it has ended.

| What can go wrong | Why it stays correct |
|---|---|
| One instance signs with a new key before another service knows it | The key is published long before it signs. A key ID that the statement service does not know also makes it read the keys again, at most every 30 seconds |
| Two instances of the ledger see the new file at different times | The same reason. The moment in the name is the same for both |
| The ledger is away | The statement service keeps the last keys for four hours. After a restart it has none, and answers `503` and not `401`, because the token may be good |
| A key was stolen, and its file is deleted | The ledger refuses it after a minute. The statement service still accepts it for up to five minutes, or for up to four hours while it cannot reach the ledger. Restarting it helps at once |
| Somebody signs a token with the public key as an HMAC secret, or with no signature | Only RS256 is accepted, whatever the token says about itself |
| The folder is empty or a file is damaged | The service does not start. While it runs, it keeps the keys it has and logs an error |

### Ending a token early

A signed token is valid until its time runs out, 30 minutes here, and no service has to ask anybody. To end it early, all services need a shared list. `POST /auth/logout` writes the ID of the token into Redis, with the remaining lifetime of the token as the lifetime of the entry. Both services look there for each request.

### Limits

| Limit | Counted for | Why |
|---|---|---|
| 5 sign-ins a minute | username | Guessing the password of one customer |
| 30 sign-ins a minute | network address | Trying one password with many names, and using up the processor with BCrypt |
| 600 changes a minute | customer | One customer with a broken program must not take the database from the others |

Each count is one key in Redis with a lifetime of a minute. A script adds one and sets the lifetime in one step, so a crash cannot leave a count that never ends. The count comes before the password check, so parallel guesses do not slip through. An unknown name is counted like a known one. The answer is `429` with `Retry-After`.

The window is fixed, so somebody who waits for its end can do twice the limit in a short time. That is fine for these purposes.

The network address comes from the connection. Behind a load balancer that is the load balancer, which writes the address of the customer into the header `X-Forwarded-For`. The chart then switches on `server.request.header.forwarded.strategy`, and the service believes the header when it comes from a private address. Everywhere else it is off, or everybody could write his own address. This is written down in `application.yml`, because Spring Boot switches it on by itself when it runs on Kubernetes.

### When Redis is away

Redis is a helper here. It must not decide whether customers can pay.

| | While Redis is away | Why |
|---|---|---|
| Limits | Each instance counts alone in its memory | With three instances a guesser gets three times as many attempts. That is still few. Refusing every login would make a small failure a large one |
| Is this token ended? | The token is accepted, for at most the 30 minutes it had left | The other choice is to refuse every request of every customer |
| Logout | `503`. The page forgets the token anyway, and says that it stays valid until its time | It must not say "done" when it was not |

After a failure an instance does not ask Redis for five seconds, so a slow Redis costs one request 200 ms and not every request. A log line and the metric `redis_up` show it, and an alert follows after a minute. The demo runs without Redis in exactly this way.

The list of ended tokens is only in Redis. If Redis loses its memory, ended tokens work again until their time is over. In production it needs a second copy that takes over.

## Operations page

The first line of the page is a verdict. It says that every rupiah is accounted for only when the books add up and the bank reports the same total as the books. The two totals are read one after the other, so a payout in between makes them differ for a moment. Only a difference in two refreshes in a row changes the verdict.

Plain HTML, CSS and JavaScript, served by `ledger-api`, reading one JSON endpoint every two seconds. The data is in PostgreSQL and changes on any instance, so a push channel would also have to poll the database, with more code.

## Decided against

- **A message queue or a workflow engine (Temporal) for payouts.** The table is already the queue, and state and money commit in one transaction. With more steps or more banks, an engine would earn its place.
- **A distributed lock (Redis, ZooKeeper).** It can expire while the owner still works, so a second protection is needed anyway. A lease in the table plus a stable key has fewer parts.
- **Giving up after N attempts and returning the money.** That is a guess, and a wrong guess loses money.
- **An identity provider such as Keycloak.** It would bring refresh tokens, a second factor and a page to manage users. Here it would hide the part that is worth understanding, and the demo would need one more server. In a company it would be the first choice.
- **Refresh tokens.** They keep a customer logged in for days. Nobody uses this for that long.
- **Ending all tokens of a customer at once.** It is needed when an account is stolen. It would be one more entry in Redis with a moment, and every older token of that customer counts as ended.
- **Correcting a difference to the bank automatically.** A program that repairs its own books hides the cause.
- **A separate payout service.** Reserving money and creating the payout must commit together.
- **A webhook from the bank.** Useful, but it can get lost, so asking for the status is needed anyway.
- **Webhooks to customers, fees, spending limits, other currencies.** Not needed for the problems this project is about.
