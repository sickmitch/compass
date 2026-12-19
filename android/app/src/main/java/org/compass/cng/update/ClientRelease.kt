package org.compass.cng.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * MAJOR.MINOR.PATCH with an optional transition index (ADR 0035). [transition] 0 means
 * the plain three-part form, so X.Y.Z sorts before X.Y.Z.1, X.Y.Z.2 and X.Y.(Z+1).
 */
data class ClientVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val transition: Int = 0,
) : Comparable<ClientVersion> {
    override fun compareTo(other: ClientVersion): Int = compareValuesBy(
        this, other,
        ClientVersion::major, ClientVersion::minor, ClientVersion::patch, ClientVersion::transition,
    )

    override fun toString() =
        if (transition == 0) "$major.$minor.$patch" else "$major.$minor.$patch.$transition"

    companion object {
        private val COMPONENT = Regex("0|[1-9][0-9]{0,9}")
        private val TRANSITION = Regex("[1-9][0-9]{0,9}")

        fun parse(value: String): ClientVersion? {
            val parts = value.split('.')
            if (parts.size !in 3..4 || parts.take(3).any { !it.matches(COMPONENT) }) return null
            if (parts.size == 4 && !parts[3].matches(TRANSITION)) return null
            val numbers = parts.map { it.toIntOrNull() ?: return null }
            return ClientVersion(numbers[0], numbers[1], numbers[2], numbers.getOrElse(3) { 0 })
        }
    }
}

internal const val MAX_APK_BYTES = 256L * 1024 * 1024
private val json = Json { ignoreUnknownKeys = true }

@Serializable
private data class Metadata(val tag_name: String, val draft: Boolean, val prerelease: Boolean, val assets: List<Asset>)

@Serializable
private data class Asset(val name: String, val size: Long, val state: String,
    val browser_download_url: String, val digest: String? = null)

data class ClientRelease(val version: ClientVersion, val size: Long, val sha256: String) {
    val fileName get() = "compass-$version.apk"
    val downloadUrl get() = "https://github.com/sickmitch/compass/releases/download/v$version/$fileName"

    companion object {
        const val CHECK_URL = "https://api.github.com/repos/sickmitch/compass/releases/latest"

        fun parse(text: String): ClientRelease? {
            val release = json.decodeFromString<Metadata>(text)
            if (release.draft || release.prerelease || !release.tag_name.startsWith('v')) return null
            val version = ClientVersion.parse(release.tag_name.drop(1)) ?: return null
            val asset = release.assets.singleOrNull { it.name == "compass-$version.apk" } ?: return null
            val digest = asset.digest ?: return null
            if (asset.state != "uploaded" || asset.size !in 1..MAX_APK_BYTES ||
                !digest.matches(Regex("sha256:[0-9a-f]{64}"))) return null
            return ClientRelease(version, asset.size, digest.substringAfter(':'))
                .takeIf { it.downloadUrl == asset.browser_download_url }
        }
    }
}
