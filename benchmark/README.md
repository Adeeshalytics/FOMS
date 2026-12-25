# Submit latency benchmark

`run.sh` seeds a throwaway PostgreSQL 16 with 2 million orders, starts the application, and measures it over HTTP with one client sending one request at a time. The seed is the same on every run. It needs Docker and JDK 21, and takes several minutes.

```bash
benchmark/run.sh my-label
```

It writes `benchmark/results/my-label.txt`, which includes the `EXPLAIN (ANALYZE, BUFFERS)` output that PostgreSQL logged for the application's own matching query. `ORDERS=50000` gives a quicker, smaller run.

## Results

The busiest instrument has 430,695 orders, of which 4,361 are active. All three runs used the same 4-CPU machine. Times are milliseconds, p50 / p95.

| Scenario | Before | Batched fetch only | Batched fetch and new index |
|---|---|---|---|
| Submit that rests, no match | 27.95 / 31.02 | 8.86 / 11.75 | **3.70 / 8.11** |
| Submit that fills against one order | 29.64 / 31.58 | 11.60 / 13.48 | **4.62 / 8.57** |
| Submit that sweeps 250 orders | 155.07 / 159.64 | 154.16 / 162.14 | 154.28 / 160.68 |
| Read the order book | 23.79 / 25.59 | 22.80 / 25.97 | 19.63 / 21.39 |
| Read instrument statistics | 114.98 / 118.57 | 113.91 / 116.94 | 92.88 / 94.72 |

| | Before | After |
|---|---|---|
| Pages read by the matching query (8 KB each) | 4,278 | 104 |
| Total size of the indexes on `orders` | 531 MB | 222 MB |

- **Sweeps did not improve.** Each small sweep book has only 600 active orders, so finding them was never the slow part. A sweep of 250 saves 250 executions and 500 audit events and updates 251 orders.
- **Statistics are still slow** because they count every order of the instrument, not only active ones.

## Cost of the outbox

Every fill now also saves an event for the settlement service. Publishing was switched off for this run, so it shows only what the trade itself pays.

| Scenario | Without outbox | With outbox |
|---|---|---|
| Submit that rests, no match | 3.70 / 8.11 | 3.64 / 7.21 |
| Submit that fills against one order | 4.62 / 8.57 | 4.67 / 7.78 |
| Submit that sweeps 250 orders | 154.28 / 160.68 | 184.32 / 193.04 |

One event is too small to measure; 250 add about 30 ms.

## Limits

- Compare these numbers only with each other. They do not predict production latency.
- One client never waits for the instrument lock, so this says nothing about throughput or latency under contention.
- The sweep scenario has 50 samples, so its p95 is rough. The others have 500 submits or 100 reads.
- PostgreSQL chooses between a plan made for the actual values and a reusable one. The runs with the new index used the first kind. With a reusable plan it still used the new index but read and sorted all matchable orders, which took about 3 ms instead of 0.1 ms in a separate check.
