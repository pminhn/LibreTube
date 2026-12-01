package com.github.libretube.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaItem.SubtitleConfiguration
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import com.github.libretube.R
import com.github.libretube.api.MediaServiceRepository
import com.github.libretube.api.SubscriptionHelper
import com.github.libretube.api.obj.Segment
import com.github.libretube.api.obj.Streams
import com.github.libretube.constants.IntentData
import com.github.libretube.db.DatabaseHelper
import com.github.libretube.db.DatabaseHolder.Database
import com.github.libretube.enums.FileType
import com.github.libretube.enums.SyncServerType
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.parcelable
import com.github.libretube.extensions.setMetadata
import com.github.libretube.extensions.toID
import com.github.libretube.extensions.toastFromMainDispatcher
import com.github.libretube.extensions.toastFromMainThread
import com.github.libretube.extensions.updateParameters
import com.github.libretube.helpers.PlayerHelper
import com.github.libretube.helpers.AudiobookDownloadHelper
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.PlayerHelper.getSubtitleRoleFlags
import com.github.libretube.helpers.ProxyHelper
import com.github.libretube.parcelable.PlayerData
import com.github.libretube.player.SabrMediaSource
import com.github.libretube.player.manifest.SabrManifest
import com.github.libretube.repo.UserDataRepositoryHelper
import com.github.libretube.util.DeArrowUtil
import com.github.libretube.util.PlayingQueue
import com.github.libretube.util.YoutubeHlsPlaylistParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.io.path.exists

/**
 * Loads the selected videos audio in background mode with a notification area.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
open class OnlinePlayerService : AbstractPlayerService() {
    override val isOfflinePlayer: Boolean = false

    // PlaylistId/ChannelId for autoplay
    private var playlistId: String? = null
    private var channelId: String? = null
    private var startTimestampSeconds: Long? = null

    /**
     * The response that gets when called the Api.
     */
    private var streams: Streams? = null

    private val scope = CoroutineScope(Dispatchers.Main)

    /*
    Current job that's loading a new video (the value is null if no video is loading at the moment).
     */
    private var fetchVideoInfoJob: Job? = null

    private var audioDownloadReceiverRegistered = false
    private val audioDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val completedVideoId = intent?.getStringExtra(AudiobookDownloadHelper.EXTRA_VIDEO_ID)
                ?: return
            if (completedVideoId != videoId || !isAudioOnlyPlayer || !isAudiobookModeEnabled()) {
                Log.d(TAG(), "Ignoring completed audio download: downloadedVideoId=$completedVideoId, activeVideoId=$videoId, audioOnly=$isAudioOnlyPlayer, audiobookMode=${isAudiobookModeEnabled()}")
                return
            }
            Log.i(TAG(), "Audio download completed for active audiobook $completedVideoId; checking file for seamless handoff")

            scope.launch {
                val item = withContext(Dispatchers.IO) {
                    Database.downloadDao().findById(completedVideoId)?.downloadItems
                        ?.firstOrNull { it.type == FileType.AUDIO && it.isFinished && it.path.exists() }
                } ?: run {
                    Log.w(TAG(), "Audio handoff skipped for $completedVideoId: completed audio file was not found in the download database")
                    return@launch
                }

                val player = exoPlayer ?: run {
                    Log.w(TAG(), "Audio handoff skipped for $completedVideoId: ExoPlayer is unavailable")
                    return@launch
                }
                val position = player.currentPosition
                val wasPlaying = player.playWhenReady
                Log.i(TAG(), "Switching audiobook $completedVideoId to downloaded audio at ${position}ms; playWhenReady=$wasPlaying")
                val mediaItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(item.path.toFile()))
                    .apply { streams?.let { setMetadata(it, completedVideoId) } }
                    .build()
                player.setMediaItem(mediaItem, position)
                player.prepare()
                player.playWhenReady = wasPlaying
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_ENDED -> {
                    Log.i(TAG(), "Online item ended: videoId=$videoId, transitioning=$isTransitioning, current=${PlayingQueue.getCurrent()?.url?.toID()}, index=${PlayingQueue.currentIndex()}, size=${PlayingQueue.size()}, next=${PlayingQueue.getNext()}")
                    if (isTransitioning) return
                    scope.launch(Dispatchers.IO) {
                        AudiobookDownloadHelper.scheduleCleanup(videoId)
                    }
                    if (!isTransitioning) playNextVideo(relatedStreams = streams?.relatedStreams)
                }

                Player.STATE_IDLE -> {
                    Log.i(TAG(), "Online player became idle: videoId=$videoId, transitioning=$isTransitioning")
                    if (!isTransitioning) onDestroy()
                }

                Player.STATE_BUFFERING -> {}
                Player.STATE_READY -> {
                    // save video to watch history when the video starts playing or is being resumed
                    // waiting for the player to be ready since the video can't be claimed to be watched
                    // while it did not yet start actually, but did buffer only so far
                    if (PlayerHelper.watchHistoryEnabled) {
                        val watchHistoryEntry = streams?.toStreamItem(videoId)
                            ?.toWatchHistoryEntry(exoPlayer?.currentPosition) ?: return

                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                UserDataRepositoryHelper.userDataRepository.addToWatchHistory(watchHistoryEntry)
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun onServiceCreated(args: Bundle) {
        val playerData = args.parcelable<PlayerData>(IntentData.playerData)
        if (playerData == null) {
            stopSelf()
            return
        }
        isAudioOnlyPlayer = args.getBoolean(IntentData.audioOnly)
        if (!audioDownloadReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                audioDownloadReceiver,
                IntentFilter(AudiobookDownloadHelper.ACTION_AUDIO_DOWNLOAD_COMPLETED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            audioDownloadReceiverRegistered = true
        }

        // get the intent arguments
        videoId = playerData.videoId!!
        playlistId = playerData.playlistId
        channelId = playerData.channelId
        startTimestampSeconds = playerData.timestamp

        if (!playerData.keepQueue) PlayingQueue.clear()
        PlayingQueue.setShouldResumeOnStartup(true)

        exoPlayer?.addListener(playerListener)
        trackSelector?.updateParameters {
            setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, isAudioOnlyPlayer)
        }
    }

    override suspend fun startPlayback() {
        super.startPlayback()

        val timestampMs = startTimestampSeconds?.times(1000) ?: 0L
        startTimestampSeconds = null

        // stop any previous task for loading video info
        fetchVideoInfoJob?.cancelAndJoin()

        // start loading the video info while keeping a reference to the job
        // so that it can be canceled once a different video is loaded
        fetchVideoInfoJob = scope.launch {
            try {
            streams = withContext(Dispatchers.IO) {
                try {
                    MediaServiceRepository.instance.getStreams(videoId).let {
                        DeArrowUtil.deArrowStreams(it, videoId)
                    }
                } catch (e: Exception) {
                    Log.e(TAG(), "Could not load streams for $videoId", e)
                    toastFromMainDispatcher(e.localizedMessage.orEmpty())
                    return@withContext null
                }
            } ?: run {
                Log.e(TAG(), "Playback stopped before media preparation: stream lookup returned no streams for $videoId")
                isTransitioning = false
                releasePlaybackTransitionWakeLock("no streams for $videoId")
                return@launch
            }

            streams?.toStreamItem(videoId)?.let {
                // save the current stream to the queue
                PlayingQueue.updateCurrent(it)

                val currentPlaylistId = playlistId
                if (!PlayingQueue.hasNext() || (currentPlaylistId != null && !PlayingQueue.isPlaylistFullyLoaded(currentPlaylistId))) {
                    PlayingQueue.updateQueue(it, currentPlaylistId, channelId)
                }

                // update feed item with newer information, e.g. more up-to-date views
                SubscriptionHelper.submitFeedItemChange(it.toFeedItem())
            }

            if (isAudioOnlyPlayer && isAudiobookModeEnabled()) {
                queueAudiobookDownloads(videoId, streams!!)
            }

            launch {
                val segments = getSponsorBlockSegments()
                withContext(Dispatchers.Main) { setSponsorBlockSegments(segments) }
            }

            withContext(Dispatchers.Main) {
                setStreamSource()
                configurePlayer(timestampMs)
            }
            } catch (e: Exception) {
                Log.e(TAG(), "Playback preparation failed for $videoId", e)
                isTransitioning = false
                releasePlaybackTransitionWakeLock("preparation failed for $videoId")
            }
        }

        fetchVideoInfoJob?.join()
        fetchVideoInfoJob = null
    }

    private fun isAudiobookModeEnabled() =
        PreferenceHelper.getBoolean(PreferenceKeys.AUDIOBOOK_MODE, false)

    private fun queueAudiobookDownloads(currentVideoId: String, currentStreams: Streams) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                AudiobookDownloadHelper.cancelCleanup(currentVideoId)
                AudiobookDownloadHelper.startDownload(this@OnlinePlayerService, currentVideoId, currentStreams)

                // Queue loading from a YouTube playlist is asynchronous. Retry briefly so the
                // first playlist item can prefetch its actual successor as well.
                repeat(6) { attempt ->
                    val nextVideoId = PlayingQueue.getNext()
                    if (nextVideoId != null) {
                        val existing = Database.downloadDao().findById(nextVideoId)
                        if (existing?.downloadItems.orEmpty().none { it.type == FileType.AUDIO }) {
                            val nextStreams = MediaServiceRepository.instance.getStreams(nextVideoId)
                            AudiobookDownloadHelper.startDownload(
                                this@OnlinePlayerService,
                                nextVideoId,
                                nextStreams
                            )
                        }
                        return@launch
                    }
                    if (attempt < 5) kotlinx.coroutines.delay(1_000)
                }
            }.onFailure { Log.w(TAG(), "Could not queue audiobook audio downloads", it) }
        }
    }

    override fun onDestroy() {
        if (audioDownloadReceiverRegistered) {
            runCatching { unregisterReceiver(audioDownloadReceiver) }
            audioDownloadReceiverRegistered = false
        }
        super.onDestroy()
    }

    private suspend fun configurePlayer(seekToPositionMs: Long) {
        val targetVideoId = videoId
        val targetDuration = streams?.duration
        val resumePosition = if (seekToPositionMs != 0L) {
            android.util.Log.d(TAG(), "Resume position supplied by player navigation for $targetVideoId: ${seekToPositionMs}ms")
            seekToPositionMs
        } else if (watchPositionsEnabled) {
            withContext(Dispatchers.IO) {
                val localPosition = runCatching {
                    Database.watchPositionDao().findById(targetVideoId)?.position
                }.onFailure {
                    android.util.Log.e(TAG(), "Could not read local resume checkpoint for $targetVideoId", it)
                }.getOrNull()

                val remotePosition = if (
                    localPosition == null &&
                    UserDataRepositoryHelper.syncServerType == SyncServerType.LIBRETUBE
                ) {
                    runCatching {
                        UserDataRepositoryHelper.userDataRepository.getFromWatchHistory(targetVideoId)
                            ?.metadata?.positionMillis
                    }.onFailure {
                        android.util.Log.w(TAG(), "Could not read watch-history resume position for $targetVideoId", it)
                    }.getOrNull()
                } else null

                val selectedPosition = localPosition ?: remotePosition
                android.util.Log.d(
                    TAG(),
                    "Resume lookup for $targetVideoId: localPositionMs=$localPosition, remoteFallbackEnabled=${UserDataRepositoryHelper.syncServerType == SyncServerType.LIBRETUBE}, remotePositionMs=$remotePosition, durationSeconds=$targetDuration"
                )
                selectedPosition?.takeUnless { DatabaseHelper.isVideoWatched(it, targetDuration) }
            }
        } else null

        // Read before preparing, and verify the item again after the asynchronous lookup. This
        // prevents a late resume query from seeking a newer playlist item to the previous item's
        // saved position.
        if (targetVideoId != videoId) {
            android.util.Log.w(TAG(), "Aborting stale media preparation for $targetVideoId; active video changed to $videoId")
            return
        }
        android.util.Log.d(
            TAG(),
            "Preparing $targetVideoId at resumePositionMs=$resumePosition (requested=${seekToPositionMs}ms, durationSeconds=$targetDuration, audioOnly=$isAudioOnlyPlayer)"
        )
        exoPlayer?.apply {
            resumePosition?.let { seekTo(it) }
            // automatically start playback when using the audio player
            playWhenReady = PlayerHelper.playAutomatically || isAudioOnlyPlayer
            prepare()
        } ?: android.util.Log.e(TAG(), "Could not prepare $targetVideoId: ExoPlayer is unavailable")
    }

    private suspend fun getSponsorBlockSegments(): List<Segment> {
        return runCatching {
            MediaServiceRepository.instance.getSegments(
                videoId,
                sponsorBlockConfig.keys.toList(),
                listOf("skip", "mute", "full", "poi", "chapter")
            ).segments
        }.getOrElse { emptyList() }
    }

    override fun navigateVideo(videoId: String) {
        this.streams = null

        super.navigateVideo(videoId)
    }

    override fun onQueueReplaced(playlistId: String?) {
        this.playlistId = playlistId
        channelId = null
        Log.i(TAG(), "Playback queue replaced; playlist source is now $playlistId")
    }

    /**
     * Sets the [MediaItem] with the [streams] into the [exoPlayer]
     */
    private fun setStreamSource() {
        val streams = streams ?: return
        android.util.Log.i(TAG(), "Selecting online media source for $videoId: audioOnly=$isAudioOnlyPlayer, audioStreamCount=${streams.audioStreams.size}, videoStreamCount=${streams.videoStreams.size}, hasSabr=${streams.serverAbrStreamingUrl != null}, hasHls=${streams.hls != null}")

        when {
            // SABR
            // skip SABR for livestreams, as the player impl has no support for it
            !streams.isLive && streams.serverAbrStreamingUrl != null && streams.videoPlaybackUstreamerConfig != null -> {
                val sabrMediaSourceFactory = SabrMediaSource.Factory(
                    SabrManifest(videoId, streams)
                )
                val mediaItem = createMediaItem(
                    streams.serverAbrStreamingUrl.toUri(),
                    "application/vnd.yt-ump",
                    streams
                )
                val mediaSource = sabrMediaSourceFactory.createMediaSource(mediaItem)
                val mediaSources = listOf<MediaSource>(mediaSource) + streams.subtitles.map {
                    val format = Format.Builder()
                        .setSampleMimeType(it.mimeType)
                        .setLanguage(it.code)
                        .setRoleFlags(getSubtitleRoleFlags(it))
                        .build()
                    val subtitleParserFactory = DefaultSubtitleParserFactory()
                    val extractorsFactory = ExtractorsFactory {
                        arrayOf(
                            SubtitleExtractor(
                                subtitleParserFactory.create(format), format
                            )
                        )
                    }
                    val progressiveMediaSourceFactory = ProgressiveMediaSource.Factory(
                        DefaultDataSource.Factory(this), extractorsFactory
                    ).setLoadOnlySelectedTracks(true)
                    try {
                        // `enableLazyLoadingWithSingleTrack` is private
                        val method =
                            ProgressiveMediaSource.Factory::class.java.getDeclaredMethod(
                                "enableLazyLoadingWithSingleTrack",
                                Int::class.java,
                                Format::class.java
                            )
                        method.isAccessible = true
                        method.invoke(
                            progressiveMediaSourceFactory, SubtitleExtractor.TRACK_ID,
                            format
                                .buildUpon()
                                .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                                .setCodecs(format.sampleMimeType)
                                .setCueReplacementBehavior(
                                    subtitleParserFactory.getCueReplacementBehavior(
                                        format
                                    )
                                )
                                .build()
                        )
                    } catch (e: Exception) {
                        Log.w(
                            this::class.simpleName,
                            "failed to set subtitle lazy-loading: ${e.stackTrace}"
                        )
                    }
                    progressiveMediaSourceFactory.createMediaSource(MediaItem.fromUri(it.url!!))
                }.toList()

                exoPlayer?.setMediaSource(MergingMediaSource(*mediaSources.toTypedArray()))
                return
            }
            // DASH
            !streams.isLive && streams.videoStreams.any { it.url?.startsWith("sabr://") != true } -> {
                // only use the dash manifest generated by YT if either it's a livestream or no other source is available
                val dashUri =
                    if (streams.isLive && !streams.dash.isNullOrBlank()) {
                            streams.dash.toUri()
                    } else {
                        PlayerHelper.createDashSource(streams.copy(videoStreams = streams.videoStreams.filter {
                            it.url?.startsWith("sabr://") != true
                        }), this)
                    }

                val mediaItem = createMediaItem(dashUri, MimeTypes.APPLICATION_MPD, streams)
                exoPlayer?.setMediaItem(mediaItem)
            }
            // HLS as last fallback
            streams.hls != null -> {
                val hlsMediaSourceFactory = HlsMediaSource.Factory(DefaultDataSource.Factory(this))
                    .setPlaylistParserFactory(YoutubeHlsPlaylistParser.Factory())

                val mediaItem = createMediaItem(
                    streams.hls.toUri(),
                    MimeTypes.APPLICATION_M3U8,
                    streams
                )
                val mediaSource = hlsMediaSourceFactory.createMediaSource(mediaItem)

                exoPlayer?.setMediaSource(mediaSource)
                return
            }
            // NO STREAM FOUND
            else -> {
                toastFromMainThread(R.string.unknown_error)
                return
            }
        }
    }

    private fun getSubtitleConfigs(): List<SubtitleConfiguration> = streams?.subtitles?.map {
        val roleFlags = getSubtitleRoleFlags(it)
        SubtitleConfiguration.Builder(it.url!!.toUri())
            .setRoleFlags(roleFlags)
            .setLanguage(it.code)
            .setMimeType(it.mimeType).build()
    }.orEmpty()

    private fun createMediaItem(uri: Uri, mimeType: String, streams: Streams) =
        MediaItem.Builder()
            .setUri(uri)
            .setMimeType(mimeType)
            .setSubtitleConfigurations(getSubtitleConfigs())
            .setMetadata(streams, videoId)
            .build()
}
