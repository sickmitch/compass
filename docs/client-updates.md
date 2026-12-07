# Android distribution and automatic updates

The client checks the published version in
`https://raw.githubusercontent.com/sickmitch/compass/refs/heads/main/dist/last.txt`.
The file contains one APK filename, for example `compass-0.28.46.apk`.
A newer version prompts for consent; the accepted download comes from
`https://github.com/sickmitch/compass/raw/refs/heads/main/dist/<filename>`.

Foreground checks are throttled; prompts are deferred during navigation/Picture in
Picture. Downloading uses a separate HTTP client without backend credentials, bounded
size/timeouts and private temporary storage. Package identity, increasing version and
signing certificate are checked before handing the APK to Android's installer.
Installation requires Android's per-app unknown-source permission and user confirmation;
it is not silent. Interrupted downloads can be retried after reopening the app.

## Publishing

1. Increase Android versionName/versionCode for a new release.
2. Assemble the release with the final API and OIDC properties. Sign using the established release identity and verify with Android Build Tools `apksigner verify --print-certs`. An unsigned APK requires signing before distribution.
3. For an externally signed build, copy the verified release APK to the versioned filename in `dist` and update `last.txt` only after verification. For a Gradle-signed release, invoke `:app:publishReleaseCompassApk` explicitly. Debug assembly never publishes an update.
4. Publish the APK and pointer together to the main branch; if publication is separate,
   make the APK available before updating the pointer.

The first production OIDC release is 0.28.65. The old 0.28.64 artifact used the debug application ID and its update pointer was retired. Publish the release pointer when the production-signed APK is available. Android installs this release alongside the debug app with separate private data.

## Device acceptance

With an older compatible signed version installed, verify that a newer published APK
prompts once, refusal preserves the current app, acceptance downloads and opens the
Android installer, and saved profiles remain after installation. Verify navigation does
not get interrupted by the prompt. Return version, observed steps and any error message;
never return passwords or signing material. Build success alone does not validate this
end-to-end flow. Historical release evidence remains in Git and the historical gates.

## Aggiornamento dalla 0.28.65 alla 0.28.66

1. Nel realm Compass apri **Clients**, seleziona il client Android il cui ID corrisponde a `OIDC_CLIENT_ID` e apri **Client scopes**. Se manca, aggiungi `offline_access` come **Optional**. Conserva lo scope `compass:access`, il mapper audience per `compass-api` e il redirect della release `org.compass.cng.oauth:/callback`.
2. In **Users → utente → Role mapping**, verifica che l’utente abbia effettivamente il ruolo di realm `offline_access`, anche per ereditarietà, e il ruolo client `compass-api / compass-user`. Se il client limita i ruoli utilizzabili, includi `offline_access` nel suo scope. Per provare la ricerca basta un utente ordinario.
3. In **Realm settings → Tokens**, verifica **Access Token Lifespan** di cinque minuti e **Revoke Refresh Token** attivo. In **Sessions** scegli **Offline Session Idle** in base all’inattività consentita e un limite massimo secondo la tua policy. Per esempio, 30 giorni di inattività e 90 giorni totali richiedono **Offline Session Max Limited** attivo. Le impostazioni del realm interessano tutti i client. Verifica gli override del client Android in **Advanced** prima di cambiare i valori globali. Puoi mantenere le durate SSO online esistenti.
4. Sul server esegui `cd ~/docker/compass && git pull --ff-only origin main`. L’aggiornamento riguarda il client Android e non richiede una migrazione PostGIS o un riavvio di Compose. Se il provider è già operativo, conserva la configurazione Google Places esistente.
5. Sul telefono installa l’aggiornamento proposto da Compass oppure usa l’APK indicato da `dist/last.txt`. Da una workstation con ADB e il repository aggiornato puoi eseguire `adb install -r dist/compass-0.28.66.apk`. Per acquisire subito il nuovo grant offline da una sessione nata sulla 0.28.65, esci dall’account e accedi una volta dopo aver configurato Keycloak.
6. Cerca e seleziona un indirizzo. Attendi oltre la durata dell’access token, chiudi e riapri l’app e ripeti. La ricerca deve completarsi senza un altro login. Per provare la revoca, usa un account di test: revoca il consenso offline Compass in Keycloak, attendi la scadenza dell’access token e ripeti la ricerca. Stavolta è atteso un nuovo accesso.
