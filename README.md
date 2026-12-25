# Transfer Ledger

A payment backend in Java. It moves money between accounts, refunds payments and pays out to a bank that sometimes does not answer. No money is lost, created or paid twice, even when a client retries, two requests race, a service stops halfway or the message broker is down.

It is a practice project with invented customers, a simulated bank and no real money.

**Stack:** Java 25, Spring Boot 4.2, PostgreSQL 18 with Flyway, Apache Kafka 4.4, Redis, OpenTelemetry with Jaeger, Prometheus, Alertmanager and Grafana, Helm, Terraform for AWS, GitHub Actions, k6, JUnit, Gradle.

![The operations page while payouts wait for the bank and for a second operator](docs/operations.png)

## The problem

Moving money looks like two updates: subtract here, add there. It goes wrong in ordinary situations:

- The answer gets lost, the app sends the request again, and the customer pays twice.
- Two payments read the same balance at the same moment, and both decide there is enough.
- The transfer is saved, the broker is down, and no other system ever hears about it.
- **The bank pays, but its answer never arrives.** Paying again may pay twice. Giving the money back may give it away. Nobody can know which without asking.
- **The bank never answers at all.** Then people have to decide, and one person alone must not be able to give money away.
- The bank and the books say different things, and nobody notices for weeks.

This project handles each of these and has a test for each.

## Run it

You need Java 11 or newer on your PATH and an internet connection for the first run. Docker is not needed. Gradle downloads its own Java 25 into your user folder (`~/.gradle/jdks`) and installs nothing system-wide.

```
./gradlew demo
```

In PowerShell or CMD, use `.\gradlew demo`. This starts PostgreSQL, Kafka, both services and the simulated bank. Everything listens on 127.0.0.1, so other computers cannot reach it. Press Enter to stop. All demo data is then gone.

In a second terminal (Git Bash on Windows):

```
bash scripts/try-it.sh        # a transfer, a retry, a refund, payouts to a bank that misbehaves, a decision by two people
bash scripts/traffic.sh       # steady small payments, so that the pages have something to show
```

| | |
|---|---|
| Operations page | http://localhost:3200/dashboard/index.html, log in as `operator` or `operator2` |
| Ledger API documentation | http://localhost:3200/swagger-ui.html |
| Statement service documentation | http://localhost:3201/swagger-ui.html |
| Demo customers | `siti`, `budi`, `operator` and `operator2`, password `demo-password` |
| Traces | http://localhost:16686, after running `bash scripts/get-tools.sh` once |
| Dashboard and alerts | http://localhost:3300/d/transfer-ledger and http://localhost:9093, see [Alerts](#alerts) |

`scripts/get-tools.sh` downloads programs from their official releases into the ignored folder `tools/` and compares their checksums.

**Try this:** press *Goes silent without paying* on the operations page and make a payout, for example with `try-it.sh`. After 20 seconds the payout needs a look. Press *Decide*, propose that it was not paid, and try to approve it yourself: there is no button for that. Log in as `operator2` in a private window and approve.

**Redis is optional.** The demo looks for one at `127.0.0.1:6391` and works without it. Then a logout cannot end a token early and says so, and each instance counts the sign-in limits alone. To see it with Redis: `docker run --rm --memory 96m -p 127.0.0.1:6391:6379 redis:8.12.2`.

Run the tests with `./gradlew test`. They start their own PostgreSQL and Kafka. The tests that need Redis are skipped with a message when it is not running, and in the workflow they fail instead.

With Docker, `docker-compose.yml` starts the same system. The comment at its top has the three steps.

## How it works

```mermaid
flowchart LR
    client([Client]) -->|transfers, refunds, payouts| api[ledger-api]
    operators([Two operators]) -->|operations page| api
    subgraph one transaction
        t[(transfers and postings)]
        b[(balances)]
        y[(payouts and decisions)]
        o[(outbox)]
    end
    api --> t & b & y & o
    y -->|worker, any instance| w[payout worker]
    w <-->|pay, or ask what happened| bank[bank-simulator]
    bank -->|statement, line by line| api
    o -->|publisher| k{{Kafka: ledger.transfer-completed}}
    k --> stm[statement-service]
    stm --> s[(statements database)]
    stm -->|event that can never work| d{{Kafka: dead-letter topic}}
    d -->|kept until somebody resends it| s
    api -->|public keys| stm
    r[(Redis: limits, ended tokens)] --- api & stm
```

**Every movement of money is the same thing:** one row in `transfers` and two rows in `postings` that sum to zero. Refunds, payouts and corrections have no path of their own, so idempotency keys, the append-only rule, events and the reconciliation work for them too.

One movement, in one database transaction:

1. Lock both accounts, always in the same order.
2. Check that the caller owns the source account.
3. Look for an earlier transfer with this idempotency key. If there is one, return it or refuse.
4. For a refund: check that the refunds so far leave enough of the payment.
5. Check the balance.
6. Write the transfer, two postings, both balances and one outbox row.

A payout is three steps, and a crash between any two of them is safe:

1. **Set the money aside.** It moves from the customer to an account called "Payouts in transit". The customer gets `202 Accepted`.
2. **Ask the bank,** with no transaction open. Before the first call the payout is saved as `SUBMITTED`, so after a crash the next worker knows that the bank may have heard of it. It asks what happened before it sends anything again. The key is always the payout id.
3. **Book the answer.** Paid: the money moves on to "Paid out through the bank". Rejected: it goes back to the customer. No clear answer: ask again later, after 2, 4, 8 seconds and so on up to a minute, for as long as it takes.

When the bank can never answer, there are two more ways to an end. The statement of the bank has a line for the payment, and the ledger takes that as the answer. Or two operators decide: one proposes, another one approves, and the bank is still asked afterwards in case it knows better.

[DESIGN.md](DESIGN.md) has the states, the postings of each step, what can go wrong in each part, and what was decided against.

| Endpoint | Purpose |
|---|---|
| `POST /auth/token`, `POST /auth/logout` | Get a token for 30 minutes, and end it early |
| `GET /.well-known/jwks.json` | The public keys for checking tokens |
| `POST /accounts`, `GET /accounts`, `GET /accounts/{id}` | Open and read your own accounts |
| `POST /transfers` | Move money. Needs the header `Idempotency-Key` |
| `POST /transfers/{id}/refunds` | Return all or part of a payment that you received |
| `POST /payouts`, `GET /payouts/{id}` | Pay out to a bank account, and see how it went |
| `GET :3201/accounts/{id}/statement` | Read a statement, newest line first |
| **Only for operators** | |
| `GET /reconciliation` | Check the whole ledger |
| `POST /operations/payouts/{id}/proposals`, `POST /operations/proposals/{id}/review` | The decision by two people |
| `POST /operations/bank-statement/read`, `POST .../clear-restart` | Read the statement of the bank now and compare every payment. Say that a restart of its line numbers was looked at |
| `GET :3201/operations/dead-letters`, `POST .../{id}/resend`, `POST .../{id}/drop` | Events that could not be read |
| `POST :3201/operations/statements/rebuild` | Make all statements again from the history of the ledger |

Errors always have the same JSON shape (RFC 9457) with a stable `code`, for example `insufficient_funds`.

## Decisions

**Lock rows in the database, not in Java.** `SELECT ... FOR UPDATE` makes movements on the same account wait for each other, and it works with any number of instances. The cost: a very busy account handles its movements one at a time. All payouts share the account "Payouts in transit", so that account would be the first to get too busy. Splitting it into several would be the answer. A request waits at most 2 seconds for a lock and then gets a 503, so that the requests for one account do not take every database connection for long.

**Write events to an outbox table, not directly to Kafka.** The database and Kafka cannot share a transaction. With the outbox, a transfer and its event are saved together or not at all. The cost: events arrive a little later, some may arrive twice, and the table needs cleaning. Sent rows are deleted after a day.

**The payout table is also the queue.** Workers take rows with `FOR UPDATE SKIP LOCKED` and own them for 15 seconds. State and money commit together, and any instance can continue after a crash. The cost: the table is polled twice a second, and after a crash a payout waits up to 15 seconds. A workflow engine such as Temporal would earn its place with more steps or more banks.

**A timeout is never an answer.** Only the words "paid" and "rejected" from the bank are final. A status request that finds nothing is not a rejection either, because the first request may still be on its way. The cost: a customer can wait a long time for money that a guess would have returned at once. All of this rests on one promise from the bank: the same key is paid at most once. Real payment providers offer such keys, often for a limited time. So 23 hours after the first attempt the ledger stops sending and only asks. This limit must be shorter than the one of the bank.

**Two people decide, and the database makes sure of it.** A check and a foreign key refuse an approval by the person who proposed, even for code that skips the Java rules. The bank is still asked for seven days. If it says the opposite, the books follow the bank with a new booking, and the page shows it. When a customer then has the money twice, nothing is taken from his account automatically. The cost: a payout can wait for the second person, and the ledger cannot know when one person has two logins.

**The bank's own statement is a second source.** The totals of both sides can agree by accident, so every line is compared with a payout. A difference is shown and never repaired by the program. The cost: one more import that can be late, so its age is watched too.

**The service cannot change its own tables.** Each service has two database users. The owner creates the tables in a separate step before the start. The service may only add to the history and change balances and states. The cost: a migration is a step of its own in every way to deploy, and it must not break the version that is still running.

**Tokens are signed with a private key that only the ledger holds.** The statement service reads the public keys and can check tokens, but not make them. A new key is a new file whose name says from when it signs, so a change needs no restart and no gap. The cost: the statement service cannot check anybody after a restart until it has reached the ledger once.

**Redis is a helper and not a part of paying.** It holds the counts for the limits and the list of ended tokens, so both hold across instances. When it is away, each instance counts alone, tokens that were ended work until their time is over, and a logout answers 503 instead of pretending. The other choice was to refuse every request, and that would turn a small failure into a large one.

**The trace id is saved with the row.** Payouts and events continue later on another thread, maybe on another instance, so the trace would end at the database. Storing 55 characters with the row lets one trace show the request, the bank, Kafka and the statement. The cost: every request is traced in the demo. In a real system only a part would be, which the setting `management.tracing.sampling.probability` decides (default 10%).

**The operations page is plain HTML, CSS and JavaScript** that reads its data every two seconds. The facts are in PostgreSQL and change on any instance, so a push channel would also have to poll the database, with more code. The cost: numbers are up to two seconds old, and with much more interaction a framework would pay for itself.

**One event per transfer, with the balance and a sequence number inside.** Each event carries the balance after the transfer and the posting id. The statement service sorts by posting id, so events may arrive in any order. The cost: a statement can miss a line for a moment while its event is on the way.

**Plain SQL, not JPA/Hibernate.** Here the locks and their order are the main point, so the SQL should be visible. The cost: more code by hand, and many Java teams use JPA.

## What can go wrong, and the test for it

| Failure | What happens | Test |
|---|---|---|
| **Payouts** | | |
| The bank pays, then goes silent | The next attempt asks, hears "paid" and books it. Nothing is paid twice or given back | `PayoutTest.aTimeoutAfterTheBankHasPaidIsNeitherPaidAgainNorGivenBack` |
| The request never reached the bank | It is sent again with the same key | `PayoutTest.aRequestThatNeverReachedTheBankIsSentAgainWithTheSameKey` |
| The bank answers with an error, nonsense, or about another payment | It counts as no answer | `PayoutTest.anErrorOrNonsenseIsNotAnAnswer` |
| The worker crashes before or after the bank paid | Another worker continues when the claim runs out | `PayoutTest.aCrashAfterTheClaimIsPickedUpWhenTheClaimRunsOut`, `aCrashBetweenThePaymentAndTheBookingIsPickedUp` |
| Several workers run at once | Each payout is sent once | `PayoutTest.severalWorkersAtOnceSendEachPayoutOnce` |
| A worker freezes, and another one takes over | The late worker changes nothing | `PayoutTest.aWorkerThatFreezesLongerThanItsClaimCannotFinishThePayoutAgain`, `aWorkerThatLostItsClaimDoesNotEndTheClaimOfTheNextOne` |
| The bank hangs | No lock and no transaction stays open, and other payouts continue | `PayoutTest.whileTheBankHangsNoLockAndNoTransactionIsHeld`, `oneSlowAnswerDoesNotHoldUpOtherPayouts` |
| The bank may have forgotten the key of an old payout | It is not sent again. The ledger only asks | `PayoutTest.aPayoutIsNotSentAgainWhenTheBankMayHaveForgottenItsKey` |
| The bank calls the request wrong, for ever | The money stays set aside, and operators see it at once | `PayoutTest.aRequestThatTheBankCallsWrongNeedsAPersonAndKeepsTheMoneySetAside` |
| **Decisions by people** | | |
| One person tries to do both steps | 403. Without the Java code, the database refuses it | `DecisionTest.nothingMovesUntilASecondPersonApproves`, `theDatabaseItselfRefusesOnePersonForBothSteps` |
| An operator wants to decide about his own payout | 403 for both steps | `DecisionTest.anOperatorDoesNotDecideAboutHisOwnPayout` |
| Somebody proposes "not paid" while a worker may still send the payout | The proposal is refused until the worker is done, or the worker sees it and does not send | `DecisionTest.nobodyProposesWhileAWorkerMaySendThePayout`, `aProposalSavedWhileTheClaimBeginsIsStillSeen` |
| The bank answers after the decision | The answer is kept. If it says the opposite, the books are corrected | `DecisionTest.aLateAnswerIsNeverLost` (four cases) |
| The bank answers at the moment of the approval | Both count, and the bank has the last word | `DecisionTest.anAnswerAndAnApprovalAtTheSameMomentBothCount` |
| Six approvals arrive at once | One review is saved, and the money moves once | `DecisionTest.oneProposalGetsOneReview` |
| **The statement of the bank** | | |
| The bank paid twice, another amount, something unknown, or a payout that failed here | Each payment is named, and nothing is repaired | `BankStatementTest.differencesAreNamedOneByOne` |
| A payment is missing at the bank | Reported after an hour | `BankStatementTest.aPaymentMayBeMissingOnTheStatementForAWhileButNotForEver` |
| Nobody ever answered, but the statement has the payment | The payout is finished | `BankStatementTest.aLineFinishesAPayoutThatNobodyCouldFinish` |
| The line numbers of the bank go back, so lines may be missing | An alert, until an operator has compared by hand and cleared it | `BankStatementTest.aBankThatDoesNotAnswerOrStartsAgainIsNotAgreement` |
| **Transfers and refunds** | | |
| 20 identical requests arrive at once | One transfer, 20 equal answers | `IdempotencyTest.twentyIdenticalRequestsAtOnceCreateOneTransfer` |
| A key is used again for another transfer | 409, nothing moves | `IdempotencyTest.sameKeyWithADifferentBodyIsRejected` |
| 50 parallel transfers, money for 20 | 20 succeed, 30 are declined, balance 0 | `ConcurrencyTest.parallelTransfersCannotOverdrawAnAccount` |
| A to B and B to A at once | All succeed, no deadlock | `ConcurrencyTest.transfersInBothDirectionsDoNotDeadlock`, `aTransferHoldsNothingWhileItWaitsForTheAccountWithTheLowerId` |
| One account stays locked | Its requests get a 503 after 2 seconds, and other customers still get answers | `ConcurrencyTest.oneLockedAccountDoesNotStopOtherCustomers` |
| Refunds of one payment race | Together they never exceed the payment | `RefundTest.racingRefundsNeverExceedThePayment` |
| Someone tries to move money from another person's account | 403 | `TransferTest.callerCannotMoveMoneyFromSomeoneElsesAccount` |
| **History** | | |
| The service itself tries to change history, for example through SQL injection | Its database user has no right to it | `DatabaseUserTest` |
| The owner of the tables tries it | A trigger refuses it | `DatabaseRulesTest.postingsAndTransfersCannotBeChangedOrDeleted` |
| Balances, postings, payouts, decisions or refunds do not match | Reconciliation names the account, transfer or payout, and an alert follows | `ReconciliationTest`, `BooksMonitorTest` |
| **Events and statements** | | |
| Kafka stops and comes back | Transfers still succeed, events follow later | `OutboxTest.transfersSucceedWhileKafkaIsDownAndEventsArriveLater` |
| The same event arrives three times, or events arrive in the wrong order | One line for each, in the right order | `StatementTest.aRepeatedEventIsIgnored`, `eventsThatArriveOutOfOrderStillGiveAnOrderedStatement` |
| An event can never be processed | It is kept with the reason, the next one is handled, and an operator can send it again | `StatementTest.anEventThatCanNeverWorkGoesToTheDeadLetterTopicAndDoesNotBlockOthers`, `aDeadLetterCanBeSentAgainOnce` |
| Kafka is away while an operator sends it again, or somebody else closes it meanwhile | It stays open, or it is skipped and the others are sent | `StatementTest.aDeadLetterStaysOpenWhenKafkaDoesNotTakeIt`, `sendingAllAgainSkipsALetterThatSomebodyClosedMeanwhile` |
| The statement database fails | The event is retried until it works | `StatementTest.aDatabaseFailureIsRetriedAndLosesNothing` |
| Statement lines are missing or wrong | A rebuild makes them equal to the ledger, also over several pages | `StatementTest.aRebuildAddsCorrectsAndRemovesLinesAndLeavesYoungOnesAlone`, `HistoryTest` |
| **Signing in** | | |
| A new signing key starts | No restart, and no token stops working | `TokenTest.aRotationNeedsNoRestartAndEndsNoToken`, `LedgerKeysTest.aTokenWithANewKeyWorksAtOnce` |
| Somebody makes a token with another key under the name of ours, or with another method. Or our key signed it for another issuer | 401 | `TokenTest.onlyOurOwnSignatureCounts` |
| A token is ended on one instance | It stops working on the other instance and in the other service | `RedisTest.aLogoutEndsThisTokenEverywhereAndNoOther`, `StatementTest.aTokenThatWasEndedInTheLedgerIsRefusedHereToo` |
| Somebody invents a network address in a header | The limit still counts the real one | `ForwardedAddressTest` |
| Passwords are guessed on two instances at once | The attempts are counted together | `RedisTest.theInstancesCountSignInsTogether` |
| Redis hangs | One request loses a moment, not every request | `RedisTest.aRedisThatHangsCostsOneRequestAMomentAndNotEveryRequest` |
| **The service itself** | | |
| The ledger database is away | Not ready, but alive, so it is not restarted | `DatabaseOutageTest.withoutADatabaseTheServiceIsAliveButNotReady` |
| The service gets a stop signal during a transfer | The transfer finishes first | `OperationsTest.aStopSignalLetsARunningTransferFinish` |
| An older version with open and paid payouts gets the newest tables | The books still balance | `UpgradeTest` |

The tests use a real PostgreSQL and a real Kafka broker inside the test process, and a real Redis when one is running. There are 214 test cases.

**Can these tests fail?** Each protection was removed once in a copy of the project to see whether a test notices. The first 17 were the locks and their order, the idempotency lookup, the refund checks, the claim, the stable key, the meaning of a timeout and others. 13 of them were noticed the first time and four were not:

- Without the lock order, the deadlock test still passed by luck. A second test now checks the order directly.
- An unknown word from the bank and a late timeout for a finished payout had no test.
- An event could be marked as sent although Kafka refused it. The code was right, but nothing would have noticed a mistake that loses events.

Tests were added for these four. 15 more protections came out of a review, such as the age of a key and the limit for waiting on a lock, and all of them were noticed. The last 34 are about decisions, the bank statement, signing in and dead letters. 32 of them were noticed. Two had no test: a proposal made too early, and a dead letter that Kafka delivers twice. Both have one now, and removing the protection again makes it fail.

In the tests, a crash is imitated by stopping between two steps, not by killing the process.

## Load tests

**The question.** A payment is answered at once, but the statement of the customer is written later: the ledger sends an event to Kafka, and the statement service reads it. Does that keep up when many payments arrive? A test that looks only at response times would not notice if it did not. So this one makes a payment, looks at the statement until the payment is there, and waits at the end until everything has been read.

All numbers here are from the version before the decisions by two people, the bank statement, Redis and the separate database users. What these cost has not been measured yet.

### Two bottlenecks

**1. The ledger sent events too slowly.** At 300 payments a second, every payment was answered in about 2 ms, and the queue of unsent events grew by 200 a second. The publisher sent one event, waited for Kafka's confirmation and then sent the next. The Kafka client also holds each message for 5 ms to collect others (`linger.ms`), and there never was another. The fix: hand 100 events to the client, then wait for all confirmations.

| 300 payments a second for 30 s, three runs | Before | After |
|---|---|---|
| Longest wait of an event before it was sent, sampled each second | 21, 20, 21 s | 1, 1, under 1 s |
| Most events waiting to be sent | 6,224, 6,134, 6,195 | 152, 200, 148 |
| Time to send the rest after the last payment | 66, 67, 66 s | under 1 s |

**2. The statement service read them too slowly.** The topic has three partitions, but one thread read all of them. The fix: one thread for each partition.

| Longest time until a payment was in the statement | One thread | Three threads |
|---|---|---|
| 300 payments a second | 0.6, 0.6, 0.6 s | 0.5, 0.5, 0.5 s |
| 2,000 payments a second | 7.1, 28.2, 2.9, 6.5, 2.7, 2.4 s | 0.7, 0.5, 0.6, 1.9, 14.1 s |
| 32 clients, as fast as they can | 22.4, 21.3, 28.2 s | 12.2, 4.1, 6.1 s |

**What is not explained.** Several runs at 2,000 a second and above had stalls in which answers took seconds, among them the ones with 28.2 and 14.1 seconds. In the latter, 32 payments got a 503, and k6 could not start 34,116 payments in time. Kafka, in its own process, once stopped at the same moment as the ledger, so I suspect the disk. I did not look further.

### How it was measured

AMD Ryzen 7 6800H (8 cores), 16 GB of memory, a laptop SSD, Windows 11. k6, PostgreSQL, Kafka, Redis and all services ran on this one computer, so they competed for the same processor. Each series had a fresh start of the demo, 10 seconds of warm-up, 200 accounts and payments between random pairs. The numbers compare versions on one computer. They do not say what a server or a cluster would do.

```
bash scripts/get-tools.sh                                       # once
./gradlew demo -Pload-test                                      # in a second terminal, a fresh start for each series

tools/k6 run -e DURATION=10s load/payments.js                   # warm-up, not counted
tools/k6 run -e DURATION=30s load/payments.js                   # 300 payments a second
tools/k6 run -e DURATION=30s -e RATE=2000 load/payments.js      # 2,000 payments a second
tools/k6 run -e DURATION=30s -e VUS=32 load/payments.js         # 32 clients
```

`-Pload-test` leaves out Jaeger and raises the limit of 600 changes a minute for one customer, because all the load comes from one. The counting itself still happens. The test counts as failed when requests fail, k6 cannot start a payment in time, 95% take longer than 100 ms, a payment needs longer than 5 seconds to reach the statement, or the ledger does not balance. So with 32 clients it is expected to fail on this computer.

**A mistake on the way.** The very first series reached 4,400 payments a second, which looked too good. The embedded PostgreSQL library turns off `fsync` to make tests fast, so a commit never waited for the disk. The demo now turns it on, and everything was measured again. Only those runs are shown here.

## Alerts

```
bash scripts/get-tools.sh monitoring      # once: Prometheus, Alertmanager and Grafana, about 1 GB on the disk
bash scripts/monitoring.sh                # next to the demo
```

Sixteen rules in [alerts.yml](helm/transfer-ledger/files/alerts.yml) say that customers or the books are affected, and what to do first. The most important ones:

| Alert | When |
|---|---|
| `BooksDoNotBalance` | The full check, which runs every ten minutes, found a difference |
| `BankStatementDiffers`, `BankStatementStartedAgain`, `CustomerHasMoneyTwice` | The bank and the books disagree about a payment, or may do so unseen |
| `PayoutsStuck`, `PayoutNeedsPerson`, `BankGivesNoAnswers` | Money is set aside, and no result comes |
| `EventsAreLate`, `StatementsAreBehind`, `DeadLetters` | Statements do not show everything |
| `ManyErrors`, `SlowAnswers`, `ServiceDown`, `ServiceGone` | More than 1% errors, more than 5% of the answers slower than half a second, or nobody answers |
| `RedisIsAway`, `ChecksAreOld` | A protection is weaker than it looks |

`promtool test rules` plays invented numbers against them. A misspelled name would never fire and never fail there. So `BooksMonitorTest` reads the names of the ledger's own metrics from the rules and looks for them in the running service. `PayoutTest` and `StatementTest` look for the names about answers of the bank, dead letters and unread events. The names that Prometheus and Spring give are not checked this way, except for the answer times.

**Tried on one computer, three times.** With the demo and steady small payouts running, the simulated bank was set to *Offline*. `BankGivesNoAnswers` fired after 76 or 77 seconds, and `PayoutsStuck` after 90 or 91 seconds. After the repair, both alerts had ended within 82 to 90 seconds. In the last run `RedisIsAway` fired too, because no Redis was running. The rules wait a minute before they fire, so that a short hiccup wakes nobody. Alertmanager shows them on its page and sends them nowhere, because there is nobody to call.

![The dashboard while the bank is offline](docs/dashboard.png)

## Deployment

**Helm** ([helm/transfer-ledger](helm/transfer-ledger)) is the only way to deploy to Kubernetes. It installs the two services with a rolling update that never has fewer pods than before, an autoscaler, a disruption budget, network rules that allow only the connections in `values.yaml`, and pods without root, without a writable disk and without rights in the cluster. A job migrates the databases before each upgrade and is the only one that gets the owners' passwords. Secrets have to exist already. The chart only knows their names. It also asks for the version to install, `--set image.tag=<commit>`, and stops without one.

[db/setup.sql](db/setup.sql) is for a new database server. An installation from before the separate database users needs more: create the four users, and give the databases and all tables in them to the two owners (`REASSIGN OWNED`), before the first migration.

**Terraform** ([terraform](terraform)) describes a place for it on AWS: a network over three zones, an EKS cluster, PostgreSQL on RDS and Redis on ElastiCache. The database and Redis have no way to the internet, and they are encrypted on the disk and on the way. Only named addresses reach the cluster. The disks of the machines, which hold no data of ours, follow the settings of the AWS account. Kafka is not part of it. Its tests replace AWS with invented answers, so they need no account:

```
cd terraform
terraform init -backend=false
terraform test
```

**The workflow** ([ci.yml](.github/workflows/ci.yml)) runs for each push and pull request:

1. All tests, with a Redis next to them.
2. Helm, Terraform, the alert rules and the shell scripts are checked.
3. The images are built and scanned. A serious weakness that has a fix stops the run.
4. A temporary Kubernetes cluster gets the chart, and `try-it.sh` runs against it.
5. Only when it is started by hand on `main`: exactly the images that passed are published. This is a job of its own, because no other one may write.

It needs no secret and no cloud account. Every action is fixed to a commit.

## Operations

- **Traces.** With Jaeger running, one trace covers a payout from the request through every attempt at the bank, the outbox and Kafka to the statement line. Failed attempts are marked as errors.
- Liveness (`/actuator/health/liveness`) checks only the process. Readiness (`/actuator/health/readiness`) also checks the database. Kafka, Redis and the bank are in neither, because the ledger can answer requests without them.
- Metrics are at `/actuator/prometheus`, without a login. They name no customer and no account, but they are not for the public either. The chart does not pass `/actuator` on.
- Logs are JSON. Lines about a transfer or payout have a `transferId`, so one search follows it through both services.
- **A new signing key:** `bash scripts/new-signing-key.sh FOLDER 2030-01-01T1200Z` makes a file that signs from that moment. Add it at least ten minutes earlier, and remove the old one an hour later. Without a moment, it signs from now, which is for the first key.

## Not run yet

- The Terraform code has passed `terraform validate` and tests with invented answers from AWS. It was never applied, so nothing says yet that AWS accepts every value.
- `docker-compose.yml` was never started. The images were built and scanned by [the workflow](https://github.com/Aldriczz/transfer-ledger/actions/workflows/ci.yml), which also installed the chart in a temporary Kubernetes cluster and ran `try-it.sh` there.
- The chart has seen only that cluster: one machine, for a few minutes, with no load. Nobody has watched yet whether its autoscaler works, whether its network rules block what they should, or how an upgrade goes.
- The job that publishes images has never run.

The project has never been deployed for anybody to use.

**Two instances side by side** ran once, with a script that is not in this repository. Two `ledger-api` processes shared one database under load, and one of them was killed hard, twice. Afterwards the bank and the ledger both said that Rp 88,800 had been paid out, and 8,380 postings matched 8,380 statement lines. That was before the decisions by two people and the bank statement existed. The tests in the repository cover the case with parallel workers in one process, and the limits and ended tokens with two instances.

## What is missing

- Signing up, changing a password, a second factor, and ending all tokens of a customer at once. A real system would use an identity provider for this
- Somebody can block another person's login for a minute with five wrong passwords
- A way to create customers without the `demo` profile
- The ledger cannot know that one person has two operator logins
- Two alerts stay on for ever once they are right. `CustomerHasMoneyTwice` needs a booking for the money that a customer pays back, and `BankStatementDiffers` a way to mark a difference as explained. Both are decisions about money, so they need two people again, and that is not built
- The connection to RDS is encrypted, but the service does not check the certificate of the server. For that the images need the certificate bundle of AWS
- The reconciliation and the comparison with the bank read the whole history, which gets slow on a large ledger. Closed months would have to be left out
- Encryption and login for Kafka, and Kafka in the Terraform code
- The simulated bank keeps its payments in memory and forgets them when it stops. The ledger then says that the statement started again, until an operator clears it
- Fees, other currencies and real payment providers
