# ADR 0044: Routers on other computers

Status: Accepted. Extends [ADR 0042](0042-replicas-and-load-distribution.md) and
[ADR 0043](0043-parallel-route-costs.md).

## Context

Load tests showed that plans are limited by the processors of Valhalla. More routers on the same host
only divide them, and starting one at a load threshold does not help: a single plan already uses every
processor for a few seconds. More capacity needs another computer, often a much smaller one.

The balancer gave every router the same number of calls, which would overload a smaller one. An added
host also keeps the previous map for up to an hour after an update, so one plan could mix two maps.
Compass identifies a map by the time of its file, which the copy between hosts lost.

## Decision

- **`VALHALLA_WORKERS` lists the routers of other hosts, each with its own limit** (`host:port*calls`).
  The limit is required. `VALHALLA_NODES` keeps the containers of this host.
- **A worker serves only with the confirmed map.** `graph-share`, which already offers that map, asks the
  listed workers for the time of their graph. While one answers with another map, the balancer uses only
  the routers of the first host. The same happens if `graph-share` does not answer.
- **A worker that fails leaves at the first error.** A stopped node fails in a millisecond, so it looked
  idle and attracted every waiting call: in a test 27 of 30 were lost before the next check.
- **Routers with a limit take turns** (`roundrobin`). In a test `leastconn` kept up to 20% of the calls
  waiting although a router was free; taking turns kept none.
- **The copy keeps the time of the original file.**
- **During an update a worker with the current map keeps serving** while the routers of the first host
  restart. It leaves when the new map is confirmed and returns after its own copy.

## Consequences

- While the first host restarts its router on the new map and confirms it, both maps can answer for a few
  seconds, as already happens between replicas of one host.
- Workers are unused for up to an hour after each map update, and whenever `graph-share` is down. With
  several workers, one with an old map keeps all of them out. The first host then works as before.
- A slower worker makes its share of a plan slower. The gain is in plans at once, less in a single plan.
- Automatic start of a worker was left out: it takes minutes, while peaks last seconds.
