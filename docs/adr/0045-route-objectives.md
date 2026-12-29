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

## Fuel model

The model was used only to choose the weights. It does not run on the server or on the device. For each road
segment of a route it adds the energy of the fuel for:

- **Idling and accessories**: 7.1 kW for the time spent on the segment.
- **Rolling resistance and air drag**: `(0.010 m g + 0.6 CdA v²) / 0.36` per metre, with `m` = 1400 kg,
  `CdA` = 0.65 m² and `v` the speed in the graph, at least 5 km/h. 0.36 is the engine efficiency.
- **Speed changes**: the added kinetic energy, divided by 0.36, when a segment is faster than the previous one.
- **Stops**: 0.5 for each traffic signal and, at up to 70 km/h, `0.25 (density - 6) / 3` for each km where the
  Valhalla road density is over 6. A stop costs the kinetic energy at `v`, divided by 0.36, and 15 s of idling.

The total divided by 32.2 MJ/l gives litres of petrol. The check with climbs adds `m g` times the gradient,
limited to ±12% and sampled every 200 m; a descent can cancel the rolling and drag energy but not recover more.
These are typical values, not those of the user's vehicle, and real traffic is not included.

## Measurements

Random trips of 3 to 350 km between places of the north-west and centre packages of 27 December 2026. Fuel
was estimated along each route with the model above. Averages compared with `time`, over 233 trips with Valhalla 3.8.3:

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
