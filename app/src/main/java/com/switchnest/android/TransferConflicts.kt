package com.switchnest.android

import java.io.IOException

enum class TransferChoice { CANCEL, SKIP, OVERWRITE }

class TransferConflicts(private val ask: ((String) -> Pair<TransferChoice, Boolean>)? = null) {
    private var remaining: TransferChoice? = null

    fun forItem(path: String): Lazy<TransferChoice> = lazy {
        remaining ?: run {
            val (choice, remember) = ask?.invoke(path) ?: error("Destination already exists; overwrite disabled: $path")
            if (choice == TransferChoice.CANCEL) throw TransferCancelled()
            if (remember) remaining = choice
            choice
        }
    }
}

internal class TransferCancelled : IOException("Transfer cancelled")

internal class ExistingItemSkipped(name: String) : IOException("Skipped existing item: $name")

internal fun <T> destinationMatch(
    name: String,
    directory: Boolean,
    entries: List<T>,
    choice: Lazy<TransferChoice>,
    entryName: (T) -> String,
    sameType: (T) -> Boolean,
): T? {
    val matches = entries.filter { name.equals(entryName(it), ignoreCase = true) }
    if (matches.isEmpty()) return null
    if (choice.value == TransferChoice.SKIP) throw ExistingItemSkipped(name)
    val match = matches.singleOrNull()
    check(match != null && sameType(match)) {
        "Destination conflicts with ${if (directory) "folder" else "file"}: $name"
    }
    return match
}

// Keep the original under a unique name until the staged file is published.
internal fun replaceStagedFile(backupName: String, park: () -> Unit, publish: () -> Unit, restore: () -> Boolean, discard: () -> Boolean) {
    try {
        park()
    } catch (e: Exception) {
        throw IOException("${e.message ?: "Could not move original file"}. Check for backup at $backupName", e)
    }
    try {
        publish()
    } catch (e: Exception) {
        if (runCatching(restore).getOrDefault(false)) throw e
        throw IOException("${e.message ?: "Replacement failed"}. Original may be at $backupName", e)
    }
    if (!runCatching(discard).getOrDefault(false)) {
        throw IOException("Replacement completed. Original backup may remain at $backupName")
    }
}
