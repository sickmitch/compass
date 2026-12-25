# ADR 0039: Durable offline area transfers on Android

Status: accepted. Extends [ADR 0027](0027-subscribed-offline-packages.md).

## Context

Area downloads and updates requested in the app ran in a coroutine of the application process.
Android froze or killed that process after the app went to the background or was removed from
recents, so a transfer of several hundred megabytes rarely completed unattended.

## Decision

`OfflineTransferService` owns requested transfers, including verification, import and route probe.

- Android 14 and newer: a persisted user-initiated data transfer job. The system keeps it running
  without the activity, enforces its network and restarts it after process death or a reboot.
- Android 8 to 13, which lack that API: the same class runs as a `dataSync` foreground service with
  a partial wake lock, redelivered intent and five bounded retries for transient failures.

Both show progress with an **Interrompi** action and a final notification. Job parameters hold only the
hashed owner and the approved byte count. A large transfer without mobile approval requires Wi-Fi (or an unmetered
network when it did not start on Wi-Fi); the existing check during the transfer remains.
Network failures are retried; validation, space and import failures are not.

On app start, a needed automatic update is handed to the existing `OfflineUpdateJobService`
instead of running in the application process. Its unmetered-network and battery rules are unchanged.

If the system refuses to start the service, the transfer runs in the process as before.

## Consequences

Three permissions are added: `RUN_USER_INITIATED_JOBS`, `FOREGROUND_SERVICE_DATA_SYNC` and
`WAKE_LOCK`. None prompts the user. A restarted download resumes from its partial file; an
interrupted import starts again from the retained ZIP. A force stop, or stopping the app from the
system task manager, cancels jobs until the app is reopened. Manual ZIP import is unchanged and
still needs the settings page to stay open.
