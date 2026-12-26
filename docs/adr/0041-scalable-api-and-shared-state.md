# ADR 0041: Scalable API and shared state

Status: Accepted. The shared state and the automatic sizing are implemented. Replicas, connection
pooling and several hosts follow.

## Context

The API ran as one process. Search sessions lived in its memory, so a second process would have
refused valid selections. Every admitted request also took a global PostgreSQL lock twice. A fixed
limit of 8 simultaneous requests applied whatever the hardware. The software therefore set the
capacity of the server, not its CPUs.

## Decision

- **Shared state in Valkey.** Search sessions, per-minute budgets, concurrency slots and provider
  backoff live in one internal Valkey, in memory only. PostgreSQL was rejected for them, because
  each request writes several of these values and provider results must not reach a disk.
- **Atomic admission.** One script checks every budget and slot of a request, then takes all or
  none. No global lock remains. Times come from the Valkey clock.
- **The daily Google budget stays in PostgreSQL.** It limits spending, so it must survive a restart.
- **Fail closed.** Without Valkey the API refuses requests. It never skips a limit.
- **Automatic sizing.** The API starts one process per CPU of its container, within its memory.
  Valhalla uses one thread per CPU for each stage. Explicit settings win.
- **Capacity follows the processes.** Each process announces itself every 10 seconds and adds 8
  simultaneous requests. A request over the limit waits up to 5 seconds, then gets a 429. The limits
  of each account and address do not grow: they protect against abuse.
- **Every container has a fixed name**, `compass-<service>`. Compose cannot scale a named service, so a
  replica is a separate service with its own name.

## Consequences

- Deployments need one more container and one more secret.
- Valkey is a single point of failure, like PostgreSQL. It restarts within seconds and loses only
  running searches and the budgets of the current minute.
- Identical requests share one provider call only within a process. If a client repeats a request that is still running
  and reaches another process, the provider is called twice.
- Search metrics now add up all processes and reset when Valkey restarts.
- Compose does not add containers by itself under load. That needs an orchestrator.
