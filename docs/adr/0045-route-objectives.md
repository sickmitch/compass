# ADR 0045: Route objectives

Status: Accepted.

## Context

Car routes minimized time only. The operator asked for a choice between time, distance and consumption,
online and offline.

Valhalla has a distance weight for cars (`use_distance`) but no consumption criterion, and its car costing
ignores gradients. A route must also agree with the matrices that decide which stations are reachable, and
matrices return only the best path for one set of weights.

## Decision

- **One field, `optimize_for`, and one set of weights per objective**, used alike by routes, matrices and the
  device router:

  | Objective | Valhalla options |
  | --- | --- |
  | `time` | defaults |
  | `distance` | `use_distance` 0.95 |
  | `consumption` | `use_distance` 0.8, `use_highways` 0.45 |

- **Consumption is approximated by weights, not by comparing candidate routes.** At a constant speed the
  fuel used grows with distance and with time, which `use_distance` combines. The small highway penalty
  stands for air drag at high speed. Comparing candidates would multiply the matrices of every plan, which
  already limit the server ([ADR 0043](0043-parallel-route-costs.md)).
- **`top_speed` is not used**: it would also change the reported durations.
- **`shortest` is not used**: it drops every penalty.
- An excluded highway stays excluded with every objective. Walking and cycling ignore the field.
- Detour limits, station ranking and the choice between refuelling plans still use time.
- The app omits the field for `time`. If an older backend refuses it, the app repeats the request without
  it, and the route states that it uses time.

## Measurements

Random trips of 3 to 350 km between places of the north-west and centre packages of 27 December 2026. Fuel
was estimated along each route from rolling resistance, air drag, idling, speed changes and urban stops of a
typical petrol car. Averages compared with `time`, over 233 trips with Valhalla 3.8.3:

| Weights | Distance | Duration | Estimated fuel | Trips with over 1% more fuel |
| --- | ---: | ---: | ---: | ---: |
| `consumption` | -9% | +16% | -12% | 1% |
| `distance` | -10% | +23% | -12% | 6% |
| `shortest` | -11% | +41% | -6% | 20% |

The best route among all those compared used 13.5% less fuel. Heavier highway penalties came closer to it on
long trips, but made them over 50% longer. A tenth of the `consumption` trips took at least 40% longer.

With the cost of climbs added from elevation data, `consumption` still saved 10%. Choosing the best candidate
without gradients cost 0.9% more fuel on average than choosing it with them, and over 1% more in 15% of trips.

## Consequences

- The saving is an estimate from a model, not measured on a vehicle, and the app gives no figure for it.
- Graphs stay without elevation. It would matter only with a comparison of candidate routes.
- With `distance` and `consumption` a route can differ from the matrix cost of the same trip. In 182 pairs it
  was at most 3% longer, less than with `time` (8%), and often shorter. Its duration was up to about 25%
  higher, so the times of a plan are less precise until its route is computed.
- The device and the server hold the same weights in two places, `OfflineRouteCodec` and the Valhalla
  adapter. Tests on each side fix the values.
