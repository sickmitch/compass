# ADR 0043: Parallel route costs

Status: Accepted. Extends [ADR 0040](0040-gasoline-and-diesel.md) and
[ADR 0042](0042-replicas-and-load-distribution.md). Extended by
[ADR 0044](0044-routing-workers.md).

## Context

A plan asks Valhalla for road costs in matrices, which are pure computation. They were requested one
batch after the other, so a plan used at most two processors and took 20 to 25 s on an idle server.
Several plans together filled the queue of the router, where a driver's new route also waited.

## Decision

- **Independent matrices are requested together.** This covers the detour batches and, at each step of
  the itinerary search, every missing block between stations. The first error or a cancellation stops
  the others. `VALHALLA_MATRIX_CONCURRENCY` limits the matrices of one plan; 1 asks for them in turn.
- **Batches hold 20 stations instead of 40.** Smaller ones use more processors. Below that the total
  work grows. The call limits of the liquid and mixed searches are four times higher, because one
  40 by 40 block becomes four, so they still bound the same searches.
- **The search asks only for the costs that it needs:** the stations that it reached, first towards
  those from which the trip can end, and only within the range of the current search.
- **Work waits in the balancer, not in the router.** Each node receives as many calls as it has workers.
  Short calls pass before the matrices of plans, and among those the oldest plan goes first. Plans
  therefore end one after the other instead of all at the end, and under overload some still finish.
  The API sends the age of the plan, not a time, so hosts need no common clock.
- **Workers return the memory of a finished matrix**, which allows more of them.

Every cost still comes from the same Valhalla calculation. No route or cost setting has changed.

## Measurements

On a computer with 6 cores, 8 workers and the national graph:

| | Before | After |
| --- | ---: | ---: |
| One plan, Milan to Rome, CNG | 11.3 s | 5.0 s |
| Five plans together, average | 19.5 s | 14.8 s |
| Memory of one worker after many plans | 465 MB | 255 MB |

These were taken without the balancer, whose order has only been tested for correctness. The
production server has not been measured.

Old and new code chose the same plan in 594 scenarios with simulated costs. With real costs, 16 of 16
plans kept their stops. Totals moved by up to 1 s and 2 m, and in two plans one or two stations near
the detour limit were no longer eligible, because Valhalla gives slightly different costs to the same
pair in different groups. This also happened before.

With 32 matrices sent directly to 8 workers a short route took 4.2 s (median), against 0.2 s when
matrices did not exceed the workers. This is why they wait in the balancer.

## Rejected

- One-to-many Valhalla searches: 7 to 9 s against 1 s.
- Fewer iterations: 12 to 14% faster, but some costs changed by up to 95 s.
- Valhalla 3.9: 3% faster.

## Consequences

- The balancer reads the routing CPUs from the same Compose settings. A node on another host with a
  different number of workers needs `VALHALLA_NODE_CALLS`, which applies to all nodes.
- Without the balancer, plans can delay short calls.
- The matrix counters of the API responses are higher than before for the same trip.
- Costs between stations are still computed again for each plan. Reusing them is left for later.
