package ir.amirab.downloader.utils

import java.net.URI

object DownloadIdentityValidator {

    data class Identity(
        val size: Long?,
        val etag: String?,
        val lastModified: String?,
        val encoding: String? = null
    )

    enum class Decision {
        SAFE_RESUME,
        SIZE_CHANGED,
        ETAG_CHANGED,
        ENCODING_CHANGED,
        IDENTITY_UNVERIFIED,
        INVALID_METADATA
    }

    private val strongTagPattern =
        Regex("^\"[!#-~\\u0080-\\u00FF]*\"$")

    fun strongETag(value: String?): String? {
        val tag = value?.trim() ?: return null

        if (tag.startsWith("W/", true)) {
            return null
        }

        return tag.takeIf {
            strongTagPattern.matches(it)
        }
    }

    private fun encoding(value: String?): String {
        return value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "identity"
    }

    fun compare(
        saved: Identity,
        remote: Identity
    ): Decision {

        if ((saved.size != null && saved.size < 0L) ||
            (remote.size != null && remote.size < 0L)
        ) {
            return Decision.INVALID_METADATA
        }

        if (saved.size != null &&
            remote.size != null &&
            saved.size != remote.size
        ) {
            return Decision.SIZE_CHANGED
        }

        val oldEncoding = encoding(saved.encoding)
        val newEncoding = encoding(remote.encoding)

        if (!oldEncoding.equals(newEncoding, true)) {
            return Decision.ENCODING_CHANGED
        }

        if (!newEncoding.equals("identity", true)) {
            return Decision.IDENTITY_UNVERIFIED
        }

        val oldTag = strongETag(saved.etag)
        val newTag = strongETag(remote.etag)

        if (oldTag != null && newTag != null) {
            return if (oldTag == newTag) {
                Decision.SAFE_RESUME
            } else {
                Decision.ETAG_CHANGED
            }
        }

        return Decision.IDENTITY_UNVERIFIED
    }

    fun ifRangeHeader(
        saved: Identity
    ): String? {
        return strongETag(saved.etag)
    }

    fun canResume(
        saved: Identity,
        remote: Identity
    ): Boolean {
        return compare(saved, remote) ==
            Decision.SAFE_RESUME
    }

    fun resourceLocation(url: String): String? {
        return runCatching {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            val path = uri.path.orEmpty().ifBlank { "/" }
            val port = if (uri.port >= 0) ":${uri.port}" else ""
            val stableQuery = uri.rawQuery.orEmpty()
                .split('&')
                .filter { part ->
                    val key = part.substringBefore('=').lowercase()
                    key.isNotBlank() && key !in setOf(
                        "token", "sig", "signature", "expires", "expire", "policy",
                        "key", "hm", "hmac", "auth", "authorization", "ip", "ua"
                    )
                }
                .sorted()
                .joinToString("&")
            buildString {
                append(scheme).append("://").append(host).append(port).append(path)
                if (stableQuery.isNotEmpty()) append('?').append(stableQuery)
            }
        }.getOrNull()
    }

    fun sameResourceLocation(savedUrl: String?, remoteUrl: String): Boolean {
        if (savedUrl.isNullOrBlank()) return false
        val saved = resourceLocation(savedUrl) ?: return false
        val remote = resourceLocation(remoteUrl) ?: return false
        return saved == remote
    }
}
