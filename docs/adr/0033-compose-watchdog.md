# ADR 0033 — Compose stack watchdog

Status **Accepted**

Compass runs a separate watchdog on the full Compose routing deployment.
The watcher's policy is distinct from Docker's process restart policy.
The watchdog queries Compose-scoped container state and consumes one durable
attempt before any Docker mutation. It stops services in dependency order
and restores only the known service set. Recovery uses the checked-out
Compose deployment for missing containers, with existing local images and
persistent stores. Journaled attempts survive an interrupted watchdog.

The scheduler and watchdog share a release image with a pinned CLI and Python.
They have separate process, network and state boundaries. Existing scheduler
job health relies on the control loop heartbeat plus Docker connectivity.
Data freshness and job success remain distinct from service health.

The Compose deployment already requires a Docker socket for scheduled jobs.
A second daemon client adds a privileged recovery path with isolated egress
for Telegram and a persistent maintenance lockout. Project labels constrain
the application behavior. A dedicated rootless daemon is the security boundary.
A generic socket proxy cannot enforce per-project mutation constraints.
Operators pause recovery during any intentional downtime.

See [watchdog operations](../watchdog.md) for deployment, recovery, privilege
boundaries and incident procedures.
