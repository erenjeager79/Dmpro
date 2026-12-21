package com.dmpro.app

import ir.amirab.downloader.db.IDownloadPartListDb
import ir.amirab.downloader.part.Parts
import java.util.concurrent.ConcurrentHashMap

/**
 * Wraps the file-backed part DB with an in-memory cache so progress reads
 * (UI polls) are cheap and reflect the job's latest saved state.
 */
class CachedPartDb(private val delegate: IDownloadPartListDb) : IDownloadPartListDb {
    private val cache = ConcurrentHashMap<Long, Parts>()

    override suspend fun getParts(id: Long): Parts? =
        cache[id] ?: delegate.getParts(id)?.also { cache[id] = it }

    override suspend fun setParts(id: Long, parts: Parts) {
        cache[id] = parts
        delegate.setParts(id, parts)
    }

    override suspend fun clear() {
        cache.clear()
        delegate.clear()
    }

    override suspend fun removeParts(id: Long) {
        cache.remove(id)
        delegate.removeParts(id)
    }
}




