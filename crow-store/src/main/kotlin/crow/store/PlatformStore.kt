package crow.store

import java.io.File

/**
 * Opens a durable file-backed [ReactiveStore] at [path] backed by [FileStoreBackend] (WAL + CRC32 +
 * atomic snapshot compaction).
 *
 * @param path File path where the store persists its state (missing parent directories are created
 *   on first write).
 * @param schemaVersion Current application schema version (`>= 1`).
 */
public fun openFileStoreAt(path: String, schemaVersion: Int = 1): ReactiveStore =
    openFileStore(File(path), schemaVersion = schemaVersion)
