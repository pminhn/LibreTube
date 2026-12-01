package com.github.libretube.util

import androidx.media3.common.Player
import com.github.libretube.api.JsonHelper
import com.github.libretube.api.MediaServiceRepository
import com.github.libretube.api.PlaylistsHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.enums.PlaylistType
import com.github.libretube.extensions.move
import com.github.libretube.extensions.runCatchingIO
import com.github.libretube.extensions.toID
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.PlayerHelper
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.util.PlayingQueue.queueMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.util.Collections

@Serializable
private data class PersistedQueue(
    val streams: List<StreamItem>,
    val currentVideoId: String?,
    val mode: PlayingQueueMode,
    val shouldResumeOnStartup: Boolean = true
)

object PlayingQueue {
    // queue is a synchronized list to be safely accessible from different coroutine threads
    private val queue = Collections.synchronizedList(mutableListOf<StreamItem>())
    private var currentStream: StreamItem? = null

    private val queueJobs = mutableListOf<Job>()
    private var restored = false
    private var storedQueueMode = PlayingQueueMode.ONLINE
    private var storedShouldResumeOnStartup = true
    private var fullyLoadedPlaylistId: String? = null

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    val shouldResumeOnStartup: Boolean
        get() {
            restoreIfNeeded()
            return storedShouldResumeOnStartup
        }

    /**
     * Current use case of the queue. Do NOT add any offline videos while the [queueMode] is online
     * or vice versa.
     */
    var queueMode: PlayingQueueMode
        get() {
            restoreIfNeeded()
            return storedQueueMode
        }
        set(value) {
            restoreIfNeeded()
            storedQueueMode = value
            persist()
        }

    // wrapper around PlayerHelper#repeatMode for compatibility
    var repeatMode: Int
        get() = PlayerHelper.repeatMode
        set(value) {
            PlayerHelper.repeatMode = value
        }

    private fun clearJobs() {
        queueJobs.forEach {
            it.cancel()
        }
        queueJobs.clear()
    }

    fun clear(preservePersisted: Boolean = false) {
        restoreIfNeeded()
        clearJobs()
        if (!preservePersisted) {
            queue.clear()
            currentStream = null
            storedShouldResumeOnStartup = false
            fullyLoadedPlaylistId = null
            persist()
        }
    }

    fun setShouldResumeOnStartup(shouldResume: Boolean) {
        restoreIfNeeded()
        storedShouldResumeOnStartup = shouldResume
        persist()
    }

    /**
     * Remove all items after the current [StreamItem] from the queue
     *
     * I.e., the current and all previous streams are kept
     */
    fun clearAfterCurrent() {
        clearJobs()
        synchronized(queue) {
            val newQueue = queue.filterIndexed { index, item -> index <= currentIndex() }
            setStreams(newQueue)
        }
    }

    /**
     * @param skipExisting Whether to skip the [streamItem] if it's already part of the queue
     */
    fun add(vararg streamItem: StreamItem, skipExisting: Boolean = false) = synchronized(queue) {
        restoreIfNeeded()
        for (stream in streamItem) {
            if ((skipExisting && contains(stream)) || stream.title.isNullOrBlank()) continue

            queue.remove(stream)
            queue.add(stream)
        }
        persist()
    }

    fun addAsNext(streamItem: StreamItem) = synchronized(queue) {
        restoreIfNeeded()
        if (currentStream == streamItem) return
        if (queue.contains(streamItem)) queue.remove(streamItem)
        queue.add(currentIndex() + 1, streamItem)
        persist()
    }

    // return the next item, or if repeating enabled and no video left, the first one of the queue
    fun getNext(): String? = synchronized(queue) {
        restoreIfNeeded()
        val nextItem = queue.getOrNull(currentIndex() + 1)
        if (nextItem != null) return nextItem.url?.toID()

        if (repeatMode == Player.REPEAT_MODE_ALL) return queue.firstOrNull()?.url?.toID()

        return null
    }

    // return the previous item, or if repeating enabled and no video left, the last one of the queue
    fun getPrev(): String? = synchronized(queue) {
        restoreIfNeeded()
        val prevItem = queue.getOrNull(currentIndex() - 1)
        if (prevItem != null) return prevItem.url?.toID()

        if (repeatMode == Player.REPEAT_MODE_ALL) return queue.lastOrNull()?.url?.toID()

        return null
    }

    fun hasPrev() = getPrev() != null

    fun hasNext() = getNext() != null

    fun updateCurrent(streamItem: StreamItem) = synchronized(queue) {
        restoreIfNeeded()
        val previousId = currentStream?.url?.toID()
        val nextId = streamItem.url?.toID()

        // Stream metadata can change between loading the playlist and fetching stream details.
        // Match by video ID and replace the existing queue entry instead of appending a duplicate.
        val currentQueueIndex = queue.indexOfFirst {
            it.url?.toID() == previousId
        }
        val targetIndex = when {
            nextId == previousId && currentQueueIndex >= 0 -> currentQueueIndex
            else -> {
                val startIndex = currentQueueIndex + 1
                (startIndex until queue.size).firstOrNull { queue[it].url?.toID() == nextId }
                    ?: queue.indices.firstOrNull { queue[it].url?.toID() == nextId }
            }
        }

        if (targetIndex != null) queue[targetIndex] = streamItem
        currentStream = streamItem

        if (targetIndex == null) queue.add(streamItem)
        android.util.Log.i(
            "PlayingQueue",
            "Current queue item updated: from=$previousId to=$nextId, matchedIndex=$targetIndex, index=${currentIndex()}, size=${queue.size}"
        )
        persist()
    }

    fun isNotEmpty(): Boolean { restoreIfNeeded(); return queue.isNotEmpty() }

    fun isEmpty(): Boolean { restoreIfNeeded(); return queue.isEmpty() }

    fun size(): Int { restoreIfNeeded(); return queue.size }

    fun currentIndex(): Int = synchronized(queue) {
        restoreIfNeeded()
        return queue.indexOfFirst {
            it.url?.toID() == currentStream?.url?.toID()
        }.takeIf { it >= 0 } ?: 0
    }

    fun getCurrent(): StreamItem? { restoreIfNeeded(); return currentStream }

    fun contains(streamItem: StreamItem) = synchronized(queue) {
        restoreIfNeeded()
        queue.any { it.url?.toID() == streamItem.url?.toID() }
    }

    // only returns a copy of the queue, no write access
    fun getStreams(): List<StreamItem> { restoreIfNeeded(); return queue.toList() }

    fun setStreams(streams: List<StreamItem>) = synchronized(queue) {
        restoreIfNeeded()
        val previousSize = queue.size
        val previousCurrentId = currentStream?.url?.toID()
        queue.clear()
        fullyLoadedPlaylistId = null

        queue.addAll(streams)
        if (currentStream?.url?.toID() !in streams.map { it.url?.toID() }) currentStream = null
        android.util.Log.i(
            "PlayingQueue",
            "Queue streams replaced: previousSize=$previousSize, newSize=${queue.size}, previousCurrentId=$previousCurrentId, retainedCurrentId=${currentStream?.url?.toID()}"
        )
        persist()
    }

    fun remove(index: Int) = synchronized(queue) {
        restoreIfNeeded()
        queue.removeAt(index)
        persist()
        return@synchronized
    }

    fun move(from: Int, to: Int) = synchronized(queue) {
        restoreIfNeeded()
        queue.move(from, to)
        persist()
    }

    fun indexOf(videoId: String): Int {
        restoreIfNeeded()
        return queue.indexOfFirst { it.url?.toID() == videoId.toID() }
    }

    fun isForwardJump(fromVideoId: String, toVideoId: String): Boolean {
        restoreIfNeeded()
        val fromIndex = indexOf(fromVideoId)
        val toIndex = indexOf(toVideoId)
        if (fromIndex < 0 || toIndex < 0) return false
        return toIndex > fromIndex ||
            (repeatMode == Player.REPEAT_MODE_ALL && toIndex == 0 && fromIndex == queue.lastIndex)
    }

    private fun restoreIfNeeded() {
        if (restored) return
        restored = true
        val savedState = runCatching {
            PreferenceHelper.getString(PreferenceKeys.PLAY_QUEUE_STATE, "")
        }.onFailure {
            android.util.Log.e("PlayingQueue", "Could not read saved queue preference", it)
        }.getOrDefault("")
        if (savedState.isBlank()) {
            android.util.Log.i("PlayingQueue", "No saved play queue found")
            return
        }
        val state = runCatching { JsonHelper.json.decodeFromString<PersistedQueue>(savedState) }
            .onFailure { android.util.Log.e("PlayingQueue", "Could not decode saved play queue", it) }
            .getOrNull() ?: return
        queue.addAll(state.streams)
        currentStream = queue.firstOrNull { it.url?.toID() == state.currentVideoId?.toID() }
        storedQueueMode = state.mode
        storedShouldResumeOnStartup = state.shouldResumeOnStartup
        android.util.Log.i(
            "PlayingQueue",
            "Restored queue: size=${queue.size}, savedCurrentVideoId=${state.currentVideoId}, matchedCurrent=${currentStream?.url?.toID()}, mode=$storedQueueMode, shouldResume=$storedShouldResumeOnStartup"
        )
    }

    private fun persist() {
        val state = PersistedQueue(
            streams = queue.toList(),
            currentVideoId = currentStream?.url?.toID(),
            mode = storedQueueMode,
            shouldResumeOnStartup = storedShouldResumeOnStartup
        )
        runCatching {
            PreferenceHelper.putString(PreferenceKeys.PLAY_QUEUE_STATE, JsonHelper.json.encodeToString(state))
        }.onFailure { android.util.Log.e("PlayingQueue", "Could not persist play queue", it) }
        _revision.update { it + 1 }
    }

    /**
     * Adds a list of videos to the current queue while updating the position of the current stream
     * @param isMainList whether the videos are part of the list that initially has been used to
     * start the queue, either from a channel or playlist. If it's false, the current stream won't
     * be touched, since it's an independent list.
     */
    private fun addToQueueAsync(
        streams: List<StreamItem>, currentStreamItem: StreamItem? = null, isMainList: Boolean = true
    ) = synchronized(queue) {
        if (!isMainList) {
            add(*streams.toTypedArray())
            return
        }
        val activeStream = currentStreamItem ?: this.currentStream
        var replacedCount = 0
        var appendedCount = 0

        // Playlist pages overlap items that are already in the queue. Refresh their metadata
        // in place and append only unseen IDs, so loading another page cannot move the active
        // item behind earlier playlist entries or create replay duplicates.
        streams.forEach { stream ->
            val streamId = stream.url?.toID() ?: return@forEach
            val existingIndex = queue.indexOfFirst { it.url?.toID() == streamId }
            if (existingIndex >= 0) {
                queue[existingIndex] = stream
                replacedCount++
            } else {
                queue.add(stream)
                appendedCount++
            }
        }

        activeStream?.let { current ->
            val currentId = current.url?.toID()
            val currentIndex = queue.indexOfFirst { it.url?.toID() == currentId }
            if (currentIndex >= 0) {
                queue[currentIndex] = current
            } else {
                queue.add(current)
                appendedCount++
            }
            this.currentStream = current
        }

        android.util.Log.i(
            "PlayingQueue",
            "Merged main playlist page: pageSize=${streams.size}, refreshed=$replacedCount, appended=$appendedCount, currentId=${this.currentStream?.url?.toID()}, currentIndex=${currentIndex()}, queueSize=${queue.size}"
        )
        persist()
    }

    private suspend fun fetchMoreFromPlaylist(
        playlistId: String,
        nextPage: String?,
        isMainList: Boolean
    ) {
        var playlistNextPage = nextPage
        while (playlistNextPage != null) {
            MediaServiceRepository.instance.getPlaylistNextPage(playlistId, playlistNextPage).run {
                addToQueueAsync(relatedStreams, isMainList = isMainList)
                playlistNextPage = this.nextpage
            }
        }
    }

    fun isPlaylistFullyLoaded(playlistId: String) = fullyLoadedPlaylistId == playlistId

    fun insertPlaylist(playlistId: String, playlistType: PlaylistType, newCurrentStream: StreamItem?) = runCatchingIO {
        if (fullyLoadedPlaylistId == playlistId) {
            android.util.Log.i("PlayingQueue", "Playlist $playlistId already fully loaded, skipping fetch")
            return@runCatchingIO
        }
        val playlist = PlaylistsHelper.getPlaylist(playlistId, playlistType)
        val isMainList = newCurrentStream != null
        addToQueueAsync(playlist.relatedStreams, newCurrentStream, isMainList)
        if (playlist.nextpage == null) {
            fullyLoadedPlaylistId = playlistId
            return@runCatchingIO
        }
        fetchMoreFromPlaylist(playlistId, playlist.nextpage, isMainList)
        fullyLoadedPlaylistId = playlistId
    }.let { queueJobs.add(it) }

    private suspend fun fetchMoreFromChannel(channelId: String, nextPage: String?) {
        var channelNextPage = nextPage
        var pageIndex = 1
        while (channelNextPage != null && pageIndex < 10) {
            MediaServiceRepository.instance.getChannelNextPage(channelId, channelNextPage).run {
                addToQueueAsync(relatedStreams)
                channelNextPage = this.nextpage
                pageIndex++
            }
        }
    }

    private fun insertChannel(channelId: String, newCurrentStream: StreamItem) = runCatchingIO {
        val channel = MediaServiceRepository.instance.getChannel(channelId)
        addToQueueAsync(channel.relatedStreams, newCurrentStream)
        if (channel.nextpage == null) return@runCatchingIO
        fetchMoreFromChannel(channelId, channel.nextpage)
    }.let { queueJobs.add(it) }

    fun insertByVideoId(videoId: String) = runCatchingIO {
        val streams = MediaServiceRepository.instance.getStreams(videoId.toID())
        add(streams.toStreamItem(videoId))
    }

    fun updateQueue(
        streamItem: StreamItem,
        playlistId: String?,
        channelId: String?,
    ) {
        updateCurrent(streamItem)

        if (playlistId != null) {
            val playlistType = PlaylistsHelper.getPlaylistType(playlistId)
            insertPlaylist(playlistId, playlistType, streamItem)
        } else if (channelId != null) {
            insertChannel(channelId, streamItem)
        }
    }
}

@Serializable
enum class PlayingQueueMode {
    ONLINE,
    OFFLINE
}
