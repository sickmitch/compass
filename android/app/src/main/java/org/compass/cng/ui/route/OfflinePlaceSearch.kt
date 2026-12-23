package org.compass.cng.ui.route

import org.compass.cng.domain.model.DestinationSuggestion
import org.compass.cng.offline.OfflinePlaceMatch

internal const val OFFLINE_PLACE_PROVIDER = "openstreetmap-offline"
internal const val OFFLINE_PLACE_ATTRIBUTION = "© OpenStreetMap contributors — ODbL 1.0"

internal const val OFFLINE_PLACE_SEARCH_NOTICE =
    "Ricerca offline: solo vie e località delle aree scaricate, nessun punto di interesse. " +
        "Le vie portano all'inizio della strada."

internal const val OFFLINE_PLACE_SEARCH_EMPTY_MESSAGE =
    "Nessuna via o località trovata nelle aree offline installate."

internal const val OFFLINE_ALONG_ROUTE_SEARCH_MESSAGE =
    "La ricerca lungo il percorso richiede il server. Offline cerca una via o una località."

internal fun OfflinePlaceMatch.toDestinationSuggestion(rank: Int) = DestinationSuggestion(
    id = "offline:$id",
    provider = OFFLINE_PLACE_PROVIDER,
    providerRef = id,
    kind = kind,
    title = title,
    subtitle = subtitle,
    addressPreview = subtitle,
    distanceMeters = distanceMeters,
    providerRank = rank,
    attribution = OFFLINE_PLACE_ATTRIBUTION,
    location = location,
)
