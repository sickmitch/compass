# ADR 0042: Replicas and load distribution

Status: Accepted. Extends [ADR 0041](0041-scalable-api-and-shared-state.md). Extended by
[ADR 0043](0043-parallel-route-costs.md).

## Context

With shared state, any API process can answer any request. The deployment still had one API container
and one router, each reached directly. Stopping either one interrupted the service, and a second host
could not take part.

## Decision

- **HAProxy distributes the load**, one instance for the API and one for Valhalla. They are separate
  so that the ingress network never reaches the routers. It skips failing nodes and repeats only
  requests that are safe: those that never reached an API, and routing calls, which only read.
- **Replicas are named services** (`compass-api-2`), because container names are fixed. Compose
  `--scale` would need generated names.
- **The API trusts the balancer by name.** Docker gives it a new address each time it is recreated.
  The balancer sends one `X-Forwarded-For` header that ends with its direct peer, so the existing
  trust rules still find the real client.
- **An API leaves before it stops.** It reports unhealthy, waits until the balancer has noticed, then
  finishes its work. Uvicorn alone lost the requests that arrived while it was stopping.
- **PgBouncer in transaction mode** shares a fixed number of PostgreSQL connections. It sets the
  statement and lock timeouts, and the API does not prepare statements through it. ETL and migrations
  connect directly.
- **Graph activation is rolling.** The scheduler recreates one router at a time and stops at the first
  failure, then restores the previous graph everywhere.
- **Other hosts enter through one gateway**, bound to a private encrypted link such as WireGuard. TLS
  in each service was rejected: Valhalla does not offer it, and it would add certificates to renew.
- **Each host has its own graph copy**, checked by SHA-256 and by a test route before activation. A
  network file system was rejected, because the router maps the graph in memory.
- **Jobs use the main router, not the balancer.** The enforcement association compares graph
  versions, which can differ for a moment between replicas.

## Consequences

- One plan may combine answers from two graph versions during an update. Both are valid maps, and
  every stop chain is still validated.
- The deployment has three more containers, or five with a gateway and the graph copy.
- The balancer, Valkey and the primary database are still single. Making them redundant needs an
  orchestrator or a floating address, which one host does not justify.
- Compose does not add replicas under load. The operator adds them.
