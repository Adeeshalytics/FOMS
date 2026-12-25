# Failure tests

These tests trade over HTTP with 8 clients, kill one part of the system ten times with SIGKILL, and then check that every execution was settled exactly once. Delivery through Kafka is at-least-once; the settlement database is what must be exact.

```bash
failure-tests/run.sh publisher 5
```

The scenarios are `consumer`, `publisher`, `kafka` and `app`. The number is a random seed: it repeats the same choices, but not the exact timing. You need Docker, Python 3, and ports 8080, 8081, 5432, 5433 and 9092 free. Each run takes 2 to 6 minutes, uses its own containers, and deletes them afterwards.

## Results

All parts and the load ran on one Linux machine with 4 CPUs. The full output is in [results](results).

| Killed 10 times | Orders | Executions | Settled exactly once | Repeated deliveries ignored | Seconds until settling again |
|---|---|---|---|---|---|
| `consumer`: settlement service | 85,961 | 59,789 | all | 5,384 | 6–9 |
| `publisher`: a FOMS container that only publishes | 151,679 | 105,434 | all | 485 | 11–16 |
| `kafka`: the broker | 216,564 | 150,902 | all | 7,197 | 4–17 |
| `app`: FOMS, API and publisher together | 14,680 | 10,263 | all | 236 | 6–8 |

The seconds are counted from the restart of the killed part and include its startup time. Trading stopped only in the `app` scenario: there, 3,616 requests had to be sent again.

A run passes only if:

- every order that the API confirmed is stored exactly once, and no other order exists
- `scripts/reconcile.sh` finds no difference between the executions, settlements and ledger entries
- the outbox is empty and there are no dead letters
- at least one message was delivered twice (except for `kafka`). Otherwise the kills missed the moment that matters, and the result is `INCONCLUSIVE`.

## Random and aimed kills

Ten random kills of the publisher, and ten of the app, repeated no message, so [those runs](results/random-kills) were inconclusive. The publisher can only repeat messages if it dies after sending events to Kafka and before committing that they are published, which takes milliseconds.

In these two scenarios the kills are therefore aimed. The script freezes the container at arbitrary moments, asks PostgreSQL whether a batch has been read but not committed, and kills the container only then. The application itself is not changed. `RANDOM_KILLS=1` turns this off.

## Can these tests fail?

```bash
failure-tests/prove-it-can-fail.sh 5
```

This runs the same tests on two deliberately [broken versions](broken). Both were caught:

| Broken version | Result |
|---|---|
| Settlement without the duplicate check | Ledger entries were written twice |
| Publisher that does not wait for Kafka's confirmation | 29,040 events never reached Kafka in a run with 4 kills |

## What the tests changed

After a consumer crash, settlement stood still for 44 seconds, because Kafka waits for the dead consumer's session to expire (45 seconds by default). With a session of 10 seconds it resumes after about 9. The cost: a consumer that is silent for 10 seconds, for example in a long pause, loses its work to another one. That is safe here, because repeated messages change nothing.

## What this does not prove

- A kill does not lose data that the operating system has not yet written to disk. Power loss does, and with one broker a lost disk loses messages.
- Network splits, several brokers, several publishers at once, and database crashes were not tested.
- Passing runs are evidence, not a guarantee. The guarantee comes from the primary key on the execution ID and from saving the event in the same transaction as the trade.
