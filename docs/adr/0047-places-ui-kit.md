# ADR 0047: Places UI Kit for search results

Status: Accepted. Amends [ADR 0021](0021-google-places-new-destination-boundary.md) and
[ADR 0022](0022-google-places-search-along-route.md).

## Context

Compass draws its map with MapLibre. Under the
[EEA service terms](https://cloud.google.com/terms/maps-platform/eea/maps-service-terms), names and addresses from
the Places API may not be used with a third-party map, and the
[permitted uses](https://cloud.google.com/terms/maps-platform/eea-places-api-permitted-uses) name only address lookup
and autocompletion. Place IDs and coordinates are exempt from both limits. Google's own Places UI Kit components may
show names next to any map. Search along the route showed names and addresses read from the API.

## Decision

- **Google data that Compass reads is limited to Place IDs and coordinates.** With `place_names: false` the two search
  endpoints ask Google for nothing else, and resolving a result reads only its location. Valhalla still computes the
  added time and the server still orders the results.
- **The app shows every result with one `AdvancedPlaceDetailsCompactFragment`.** One card per place keeps the server's order.
  Distance and added time stay outside the card, because they are not Google content. A tap on the card selects the
  result.
  `AdvancedPlaceListFragment` was rejected: its actions accept only fixed texts, so it cannot show the added time.
- **The card has no "Open in Google Maps" button** (since 0.45.4). `PlaceDetailsCompactFragment`, used until 0.45.3,
  has no option to remove it, and the service terms forbid altering Google's attribution, links to terms and notices.
  The advanced card supports an empty list of actions. It is billed as
  [Places UI Kit Pro](https://developers.google.com/maps/billing-and-pricing/pricing): 5,000 free cards a month and
  then $5 per 1,000, instead of 10,000 and $1. The operator accepted this on 2027-01-02. The "Google Maps"
  attribution and its information icon stay unchanged.
- **Cards load five at a time**, since Google bills each card that loads.
- **The app never learns the name.** A start or destination is labelled with the words the user typed, a stop with
  "Tappa intermedia" or the user's own name for it.
- **UI Kit needs an API key in the app.** This is the only exception to the rule against provider credentials in the
  app. The key is separate from the server key, limited to the Compass package and signing certificate and to
  Places UI Kit, and has a daily quota. It comes from the build property `COMPASS_PLACES_UI_KIT_KEY`.
- **Without a key the app works as before**: it asks for names and shows them as text. `place_names` defaults to true
  for app versions that do not know it.

## Consequences

- A backend that does not know `place_names` rejects it. Deploy the backend before publishing an app built with the key.
- The phone contacts Google directly to fill the cards, so Google receives its IP address and the Place IDs. Before,
  only the server contacted Google.
- The Places SDK is proprietary and adds Google libraries to the APK. External contributions under the AGPL
  would need an agreement that allows this combination.
- Without a connection, or if the key stops working, a card shows Google's error. Distance, added time and selection
  still work.
- Google's terms do not describe this exact combination of API coordinates and UI Kit names. It is our reading of them.
