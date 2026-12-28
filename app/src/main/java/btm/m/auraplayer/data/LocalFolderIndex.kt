// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import java.text.Collator

internal const val LOCAL_FOLDER_UNFILED_SEGMENT = "__unfiled__"

internal enum class LocalFolderKind {
    ROOT,
    VOLUME,
    DIRECTORY,
    UNFILED,
}

internal data class LocalFolderNode(
    val key: String,
    val kind: LocalFolderKind,
    val name: String,
    val volume: String,
    val path: String,
    val folders: List<LocalFolderNode>,
    val songs: List<Song>,
    val descendantSongs: List<Song>,
) {
    fun child(key: String): LocalFolderNode? = folders.firstOrNull { it.key == key }

    fun existingPath(pathKeys: List<String>): List<String> {
        val kept = ArrayList<String>(pathKeys.size)
        var node = this
        for (key in pathKeys) {
            val child = node.child(key) ?: break
            kept += key
            node = child
        }
        return kept
    }

    fun resolve(pathKeys: List<String>): LocalFolderNode {
        var node = this
        for (key in pathKeys) {
            node = node.child(key) ?: return node
        }
        return node
    }

    fun breadcrumb(pathKeys: List<String>): List<LocalFolderNode> {
        val nodes = ArrayList<LocalFolderNode>(pathKeys.size)
        var node = this
        for (key in pathKeys) {
            node = node.child(key) ?: break
            nodes += node
        }
        return nodes
    }

    fun pathTo(targetKey: String): List<String>? {
        fun walk(node: LocalFolderNode, acc: List<String>): List<String>? {
            if (node.key == targetKey) return acc
            for (child in node.folders) {
                val found = walk(child, acc + child.key)
                if (found != null) return found
            }
            return null
        }
        return walk(this, emptyList())
    }
}

internal fun buildLocalFolderTree(songs: List<Song>): LocalFolderNode {
    val localSongs = songs.filter { !it.cloud }
    val collator = Collator.getInstance()
    val volumes = localSongs.map { it.volume.ifBlank { DEFAULT_VOLUME } }.distinct()
    val groupByVolume = volumes.size > 1

    data class MutableNode(
        val key: String,
        val kind: LocalFolderKind,
        val name: String,
        val volume: String,
        val path: String,
        val folders: LinkedHashMap<String, MutableNode> = linkedMapOf(),
        val songs: MutableList<Song> = mutableListOf(),
    )

    fun songOrder(a: Song, b: Song): Int {
        val fileCmp = collator.compare(a.fileName.ifBlank { a.title }, b.fileName.ifBlank { b.title })
        if (fileCmp != 0) return fileCmp
        val titleCmp = collator.compare(a.title, b.title)
        if (titleCmp != 0) return titleCmp
        return a.key.compareTo(b.key)
    }

    fun freeze(node: MutableNode): LocalFolderNode {
        val childFolders = node.folders.values
            .map(::freeze)
            .sortedWith { a, b ->
                val nameCmp = collator.compare(a.name, b.name)
                if (nameCmp != 0) nameCmp else a.key.compareTo(b.key)
            }
        val directSongs = node.songs.sortedWith(::songOrder)
        return LocalFolderNode(
            key = node.key,
            kind = node.kind,
            name = node.name,
            volume = node.volume,
            path = node.path,
            folders = childFolders,
            songs = directSongs,
            descendantSongs = directSongs + childFolders.flatMap { it.descendantSongs },
        )
    }

    val root = MutableNode(
        key = "root",
        kind = LocalFolderKind.ROOT,
        name = "",
        volume = "",
        path = "",
    )

    fun volumeNode(volume: String): MutableNode {
        if (!groupByVolume) return root
        return root.folders.getOrPut(volume) {
            MutableNode(
                key = "volume:$volume",
                kind = LocalFolderKind.VOLUME,
                name = volume,
                volume = volume,
                path = "",
            )
        }
    }

    for (song in localSongs) {
        val volume = song.volume.ifBlank { DEFAULT_VOLUME }
        var cursor = volumeNode(volume)
        val normalized = LibraryFilter.normalize(song.relativePath)
        val segments = if (normalized.isEmpty()) {
            listOf(LOCAL_FOLDER_UNFILED_SEGMENT)
        } else {
            normalized.trim('/').split('/').filter { it.isNotEmpty() }
        }
        var pathAcc = ""
        for (segment in segments) {
            val unfiled = segment == LOCAL_FOLDER_UNFILED_SEGMENT
            pathAcc = if (unfiled) "" else if (pathAcc.isEmpty()) "$segment/" else "$pathAcc$segment/"
            val childKey = if (unfiled) "unfiled:$volume" else "dir:$volume:$pathAcc"
            cursor = cursor.folders.getOrPut(segment) {
                MutableNode(
                    key = childKey,
                    kind = if (unfiled) LocalFolderKind.UNFILED else LocalFolderKind.DIRECTORY,
                    name = segment,
                    volume = volume,
                    path = pathAcc,
                )
            }
        }
        cursor.songs += song
    }

    return freeze(root)
}

private const val DEFAULT_VOLUME = "external_primary"
