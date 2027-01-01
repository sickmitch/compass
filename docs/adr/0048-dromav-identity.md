# ADR 0048: Dromav name and application ID

Status: Accepted. Changes the asset name of [ADR 0035](0035-transition-release-index.md).

## Context

The operator chose Dromav as the public name and registered the package `com.dromav.app` in Android Developer
Console. Until now the product was Compass, with the package `org.compass.cng`. Android cannot change the package of
an installed app. The operator accepted that existing installations do not upgrade.

## Decision

- **The product is Dromav** in the app, the documentation and the descriptive texts of the server.
- **The application ID is `com.dromav.app`.** The Kotlin namespace, the sign-in redirect `com.dromav.app.oauth:/callback`
  and the app's storage names follow it. Debug builds use `com.dromav.app.debug`.
- **The signing key does not change.** The release verifier still accepts only the same certificate.
- **Release assets are `dromav-X.Y.Z.apk`.** Installed Compass apps ignore them, so they never download an APK that they
  cannot install. Versions and version codes continue from Compass.
- **The `bridge` publication mode is removed.** It could publish only the old Compass APK. The files in `dist/` stay.
- **Technical identifiers in use outside the app keep the name `compass`:** the GitHub repository, container images and
  services, database and roles, the Python package, `COMPASS_*` variables and secrets, the `compass-api` audience, the
  `compass:access` scope and its roles, the `X-Compass-Plan-Age` header, and the header of offline street indexes.
  Renaming them would need coordinated changes on the servers, in Keycloak or in published offline packages, and users do not see them.

The launcher icon is a leaf shaped like the navigation puck, as an adaptive icon with a themed variant. Notifications use
its silhouette.

Earlier ADRs and changelog entries keep the name they were written with.

## Consequences

Users install Dromav by hand and set up their data again. Keycloak needs the new redirect before the first release. The
Places UI Kit key is restricted to the new package. Going back means publishing under `org.compass.cng` again, which
Dromav installations would not receive.
