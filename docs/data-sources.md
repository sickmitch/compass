# Data sources, provenance and attribution

## Offline voice models and runtime

Compass uses NVIDIA FastConformer Hybrid Large PC Italian (CC BY 4.0).
OpenVoiceOS exported the CTC graph to ONNX, krut42 quantized the MatMul weights to INT8
and added Sherpa metadata, and odinjason packaged the model and tokens. Compass uses
the published bytes at revision `885c031246e7aa8099a881ab560c47a9fa14b744`.
See [original model](https://huggingface.co/nvidia/stt_it_fastconformer_hybrid_large_pc),
[ONNX export](https://huggingface.co/OpenVoiceOS/stt_it_fastconformer_hybrid_large_pc_onnx),
[quantized source](https://huggingface.co/krut42/voice-fastconformer-it-ctc-int8),
[distribution](https://huggingface.co/odinjason/it-asr-int8/tree/885c031246e7aa8099a881ab560c47a9fa14b744)
and [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

The official Sherpa-ONNX 2.0.1 CPU AAR (Apache-2.0) includes ONNX Runtime (MIT).
Silero VAD (MIT) comes from the official Sherpa-ONNX model release. Gradle pins the AAR.
`VoiceModelCatalog` pins the exact size and SHA-256 of every downloaded model file.
Credits and license links are available from `Licenze` under Impostazioni → Ricerca vocale.
The voice [device procedure](voice.md) describes the separate download and checks.

## MIMIT / Osservaprezzi Carburanti

MIMIT is authoritative in Compass for active station identity (`idImpianto`) and reported fuel
prices. The official dataset page states that the two downloads are refreshed daily and are licensed
under IODL 2.0:

- Dataset page: <https://www.mimit.gov.it/it/open-data/elenco-dataset/carburanti-prezzi-praticati-e-anagrafica-degli-impianti>
- Active stations: <https://www.mimit.gov.it/images/exportCSV/anagrafica_impianti_attivi.csv>
- Prices at 08:00: <https://www.mimit.gov.it/images/exportCSV/prezzo_alle_8.csv>
- IODL 2.0: <https://www.dati.gov.it/content/italian-open-data-license-v20>

MIMIT changed the current files to pipe (`|`) delimiters on 10 February 2026. The parser supports
that format and retains semicolon support for historical fixtures. The exact payload, extraction time,
download time and URL are retained. CNG/metano prices are modeled as EUR/kg.
LPG, `Benzina` and `Gasolio` are modeled as EUR/l; premium grades and HVO are not imported. LNG/GNL is explicitly
excluded from the CNG filter.

The active-station and price extraction dates must match when both headers supply a date. This avoids
silently combining two daily snapshots during a publication rollover; the operator can safely retry.

Coordinates are voluntarily supplied to MIMIT and may be missing or inaccurate; later validation
must not silently improve them with OSM values without provenance.

## OpenStreetMap via Geofabrik

The [Italy PBF](https://download.geofabrik.de/europe/italy.html) is the source of OSM
enrichment and enforcement inventory. Select `amenity=fuel` with
`fuel:cng`, `fuel:lpg`, `fuel:octane_95` or `fuel:diesel` set to `yes` on nodes, ways and relations. Retain OSM identities, tags, geometry evidence, the source
URL, replication time and PBF hash. Ways and relations use a bounding-box center.
MIMIT remains authoritative for station identity, price and reported availability.

The persistent `osm_cache` volume shares one conditional HTTPS download and one
extraction between hourly CNG, nightly enforcement and both default Valhalla
builders. The last verified snapshot survives acquisition and validation failures.
Reserve room for the previous, active and staging PBF files. See
[scheduled updates](scheduled-updates.md#shared-geofabrik-extract) and
[OpenStreetMap attribution](https://www.openstreetmap.org/copyright).

## Google Places API (New) search corroboration

ADR 0021 supersedes this corroboration design for the active destination selector. The old Text
Search adapter remains packaged but is disabled with `GEOCODING_PROVIDER=none`. The dedicated
Search Along Route Text Search operation can be enabled independently with
`DESTINATION_ALONG_ROUTE_ENABLED=true`; it is reachable only from ordinary-stop insertion and does
not reactivate legacy generic search.

## Google Places API (New) destination selection

Compass uses Autocomplete (New) as transient input assistance and Place Details (New) only for the
Place ID explicitly selected by the user. No Google business catalog is stored, no response is
written to the CNG tables, and Android does not persist predictions, names or addresses. Exact
provider/Place-ID duplicates retain the first Google rank; different IDs remain distinct.

The server key is restricted to environment/secrets. The EEA profile separates mapless Google text
selection from MapLibre: only coordinates, Place ID and a neutral Compass label cross into map and
navigation models. The operator must verify the Cloud billing-account address and set
`GOOGLE_PLACES_CONTRACT_REGIME=eea`; an unverified or non-EEA profile cannot enable this boundary.

An app built with a Places UI Kit key asks the server for Place IDs and coordinates only, and Google's own
component shows names and addresses ([ADR 0047](adr/0047-places-ui-kit.md)). Without the key, names arrive as text.

Google allows storing a Place ID without a time limit and coordinates for at most 30 consecutive days.
Android applies this to everything it saves:

- A favorite chosen from a search stores the user's own name, the Place ID and the date of the
  coordinates. After 29 days the app deletes the coordinates, also when it is not opened, and asks the
  server for new ones when the favorite is used. Parking and points picked on the map do not expire.
- Favorites saved before this rule have an unknown origin. The app asks once whether each came from a search.
- A saved route is deleted 29 days after it was saved.
- An ordinary stop chosen from a search is called "Tappa intermedia" on the map, during navigation and
  in the saved route, unless the user types a name.

- Autocomplete (New): <https://developers.google.com/maps/documentation/places/web-service/place-autocomplete>
- Place Details (New): <https://developers.google.com/maps/documentation/places/web-service/place-details>
- Places policy: <https://developers.google.com/maps/documentation/places/web-service/policies>

### Historical corroboration design

Google Places is an optional, runtime-only corroboration source for place search. It is disabled by
default and configured with `GEOCODING_PROVIDER=nominatim_google`. Compass requests Text Search
(New) structured address components, name and location, then compares them with Nominatim
candidates. It never publishes, persists or logs Google content, coordinates, identifiers or the
API key. Mobile-visible search results remain attributable Nominatim records and hybrid ordering is
explicitly non-cacheable.

This boundary exists because Compass renders MapLibre, while Google requires Places results shown
on a map to be shown on a Google Map and restricts caching of Places content. Operators must enable
and bill the Places API (New), restrict the server key to the API and the required Google service,
and review current Google terms before deployment. Requesting `addressComponents` affects the Text
Search field tier and therefore cost.

- Places API policies: <https://developers.google.com/maps/documentation/places/web-service/policies>
- Text Search (New): <https://developers.google.com/maps/documentation/places/web-service/text-search>
- Place data fields: <https://developers.google.com/maps/documentation/places/web-service/data-fields>

## Reconciliation boundary

There is no universal cross-source identifier. Compass keeps MIMIT and OSM identities and fields
separate, then evaluates candidates using PostGIS geography distance and normalized name similarity.
The versioned `mimit-osm-distance-name-v1` policy defaults to:

- candidate search within 250 metres;
- automatic proximity eligibility within 50 metres;
- eligibility from 50–150 metres only when name similarity is at least 0.75;
- ambiguity when the two best eligible scores differ by less than 0.08.

All values are environment-configurable, validated for consistency, stored with each run and covered
by deterministic fixtures. A candidate outside the eligibility rules stays unmatched even when it is
inside the audit/search radius. Similar top candidates stay ambiguous. Candidate rank, distance,
name similarity, score and eligibility remain inspectable; low-confidence joins are never silently
created.

Manual `link` and `unmatch` overrides include an operator, reason and stable source identities. They
participate in the reconciliation configuration hash, so applying an override creates a new result
run. A manual target absent from the latest OSM snapshot becomes explicitly unmatched rather than
silently falling back to an automatic link.

## Valhalla routing graph input

The default routing and offline graph builders read the verified PBF from the shared
cache. `VALHALLA_TILE_URLS` remains available for an explicitly configured routing
graph, such as a regional Geofabrik extract. Deployment-wide OSM enrichment continues
to use the Italy snapshot.

Routing graph data derives from OSM and remains subject to ODbL attribution obligations.

## Opening-hours interpretation data and software

Phase 6 interprets only the OSM `opening_hours` expression retained on an accepted OSM enrichment
link. It does not invent hours for missing data. Evaluation uses the open-source
[`opening-hours-py`](https://pypi.org/project/opening-hours-py/) parser, pinned to 2.1.4, with the
station ETA converted to the `Europe/Rome` IANA timezone and Italy supplied as the country context.
The parser is licensed under MIT or Apache-2.0. Timezone rules are supplied by the Python runtime or
the pinned `tzdata` 2026.3 fallback package (Apache-2.0).

Parser warnings and the original expression remain visible in API results. Missing syntax,
unparseable syntax and a valid expression whose state is unknown are separate cases. OSM remains the
source and retains its ODbL attribution requirements; parser output does not change source ownership
or authoritative MIMIT station/price fields.

## Public freshness semantics

`GET /api/v1/data-freshness` reports freshness separately for `mimit_cng`, `osm_cng` and the latest
completed reconciliation. MIMIT and OSM age use the source observation timestamp when present;
reconciliation age uses its completion timestamp. The API also exposes the evaluation instant and
configured threshold, so `fresh`, `stale`, `future_observation` and `missing` are reproducible rather
than opaque labels.

The defaults are 48 hours for MIMIT, 168 hours for OSM and 48 hours for reconciliation. They are
operational policy and can be changed with `MIMIT_DATA_FRESHNESS_HOURS`,
`OSM_DATA_FRESHNESS_HOURS` and `RECONCILIATION_DATA_FRESHNESS_HOURS`. A stale source degrades the
reported data state but does not conceal or delete the last successfully normalized records. Missing
required MIMIT or reconciliation data prevents readiness. Missing/stale OSM affects optional
enrichment and does not invalidate authoritative MIMIT station identity or prices.

## Offline routing engine and graphs

Android pins Rallista `valhalla-mobile` 0.6.6 and embedded Valhalla 3.9.0
(MIT licenses). Copyright/license texts are distributed in APK assets under `licenses/`.
The local runtime template derives from the upstream 3.9.0 config generator. Maven resolves
the wrapper's model/Moshi dependencies; no commercial routing service is introduced.
Offline graphs are operator-built from OpenStreetMap/Geofabrik. Packages carry
`© OpenStreetMap contributors — ODbL 1.0` and the client displays that attribution after
installation. Graph redistribution must retain OSM attribution and comply with ODbL;
checksums verify integrity, not source authenticity or licensing compliance.
See [offline routing](offline-routing.md) for the separate graph build and limitations.
