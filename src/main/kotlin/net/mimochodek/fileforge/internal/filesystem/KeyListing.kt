package net.mimochodek.fileforge.internal.filesystem

import net.mimochodek.fileforge.model.FilePage
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * One page of an S3-style listing over a directory tree, produced lazily.
 *
 * S3 semantics, which the filesystem layout does not give for free:
 *
 * - **Order** is ascending by the UTF-8 bytes of the full key. A sorted
 *   directory walk is not that: `a-b` sorts before `a/b` as a key, yet a walk
 *   that visits directory `a` as `a` reaches `a/b` first. Sorting each
 *   directory's entries by `name` for files and `name + "/"` for directories
 *   restores exact key order, because that is the string every key below the
 *   entry starts with.
 * - **The prefix is a string prefix**, not a directory: `documents/2026_1` is a
 *   valid prefix. Directories that can neither contain nor lead to a match are
 *   pruned without being opened.
 * - **With a delimiter**, keys roll up into common prefixes, each reported once,
 *   and keys and prefixes together count towards `limit`.
 * - **The page token** is the last item returned, key or prefix. The next page
 *   continues strictly after it; a rolled-up prefix is never repeated.
 *
 * Nothing is materialized beyond the entries of the directory being visited:
 * the walk stops as soon as the page is full and one more item proves there is
 * a next page (invariant I7).
 */
internal class KeyListing(
    private val root: Path,
    private val reservedName: String,
    private val prefix: String,
    private val delimiter: String?,
    private val startAfter: String?,
) {

    private sealed interface Item {
        val value: String

        class Key(override val value: String) : Item

        class CommonPrefix(override val value: String) : Item
    }

    fun page(limit: Int): FilePage {
        val keys = ArrayList<String>()
        val prefixes = ArrayList<String>()
        var last: String? = null
        var nextToken: String? = null

        for (item in walk(root, "")) {
            val value = item.value
            if (startAfter != null && compareKeys(value, startAfter) <= 0) continue
            // Consecutive keys rolling into the same prefix arrive one after
            // another, because items come in key order.
            if (value == last) continue
            if (keys.size + prefixes.size == limit) {
                nextToken = last
                break
            }
            when (item) {
                is Item.Key -> keys += value
                is Item.CommonPrefix -> prefixes += value
            }
            last = value
        }
        return FilePage(keys = keys, nextPageToken = nextToken, commonPrefixes = prefixes)
    }

    private fun walk(dir: Path, dirKey: String): Sequence<Item> = sequence {
        for (entry in sortedEntries(dir, dirKey)) {
            if (entry.isDirectory) {
                val childKey = dirKey + entry.name + "/"
                if (!couldMatch(childKey) || entirelyBeforeStart(childKey)) continue
                val rolled = rollUp(childKey)
                if (rolled != null) {
                    // Every key below this directory rolls into the same prefix,
                    // so it is reported without walking the subtree - provided
                    // there is a key below it at all, since S3 has no empty folders.
                    if (containsAnyFile(entry.path)) yield(Item.CommonPrefix(rolled))
                } else {
                    yieldAll(walk(entry.path, childKey))
                }
            } else {
                val key = dirKey + entry.name
                if (!key.startsWith(prefix)) continue
                val rolled = rollUp(key)
                yield(if (rolled != null) Item.CommonPrefix(rolled) else Item.Key(key))
            }
        }
    }

    /**
     * The common prefix [keyOrDirKey] rolls into, or `null` when it is listed
     * as itself. The delimiter must occur entirely after the queried prefix.
     */
    private fun rollUp(keyOrDirKey: String): String? {
        if (delimiter == null || !keyOrDirKey.startsWith(prefix)) return null
        val at = keyOrDirKey.indexOf(delimiter, startIndex = prefix.length)
        return if (at < 0) null else keyOrDirKey.substring(0, at + delimiter.length)
    }

    /** A key below [dirKey] can match only if one of the two is a prefix of the other. */
    private fun couldMatch(dirKey: String): Boolean = dirKey.startsWith(prefix) || prefix.startsWith(dirKey)

    /**
     * `true` when every key below [dirKey] sorts at or before the page token:
     * they differ from it within [dirKey], where [dirKey] is the smaller.
     */
    private fun entirelyBeforeStart(dirKey: String): Boolean =
        startAfter != null && !startAfter.startsWith(dirKey) && compareKeys(dirKey, startAfter) < 0

    private class Entry(val name: String, val path: Path, val isDirectory: Boolean) {
        /** What every key at or below this entry starts with. */
        val sortName: String = if (isDirectory) "$name/" else name
    }

    /**
     * Regular files and real directories of [dir], in key order. Symbolic links
     * and anything else are skipped, never followed; so is the reserved
     * directory at the root.
     */
    private fun sortedEntries(dir: Path, dirKey: String): List<Entry> {
        val entries = ArrayList<Entry>()
        try {
            Files.newDirectoryStream(dir).use { stream ->
                for (path in stream) {
                    val name = path.fileName.toString()
                    if (dirKey.isEmpty() && name == reservedName) continue
                    val attributes = attributesOrNull(path) ?: continue
                    when {
                        attributes.isDirectory -> entries += Entry(name, path, isDirectory = true)
                        attributes.isRegularFile -> entries += Entry(name, path, isDirectory = false)
                    }
                }
            }
        } catch (e: NoSuchFileException) {
            // Removed while the walk was under way, e.g. by a concurrent delete.
            return emptyList()
        }
        entries.sortWith { a, b -> compareKeys(a.sortName, b.sortName) }
        return entries
    }

    private fun containsAnyFile(dir: Path): Boolean {
        try {
            Files.newDirectoryStream(dir).use { stream ->
                for (path in stream) {
                    val attributes = attributesOrNull(path) ?: continue
                    if (attributes.isRegularFile) return true
                    if (attributes.isDirectory && containsAnyFile(path)) return true
                }
            }
        } catch (e: NoSuchFileException) {
            return false
        }
        return false
    }

    private fun attributesOrNull(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: NoSuchFileException) {
            null
        }

    companion object {
        /**
         * Compares two keys by their UTF-8 bytes, which is S3's order.
         *
         * Comparing code points is equivalent and needs no encoding. Plain
         * [String.compareTo] is not: it compares UTF-16 units, which puts
         * characters beyond the Basic Multilingual Plane before U+E000-U+FFFF.
         */
        fun compareKeys(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val ca = a.codePointAt(i)
                val cb = b.codePointAt(j)
                if (ca != cb) return ca.compareTo(cb)
                i += Character.charCount(ca)
                j += Character.charCount(cb)
            }
            return (a.length - i).compareTo(b.length - j)
        }
    }
}
