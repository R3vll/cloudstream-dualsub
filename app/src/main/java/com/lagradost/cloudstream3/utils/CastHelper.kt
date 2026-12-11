package com.lagradost.cloudstream3.utils

import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import com.google.android.gms.cast.*
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.cast.MediaStatus
import java.util.concurrent.atomic.AtomicBoolean
import com.google.android.gms.common.api.PendingResult
import com.google.android.gms.common.images.WebImage
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.MetadataHolder
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.Coroutines.main
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object CastHelper {
    fun getMediaInfo(
        epData: ResultEpisode,
        holder: MetadataHolder,
        index: Int,
        data: JSONObject?,
        subtitles: List<SubtitleData>,
        extraTracks: List<MediaTrack> = emptyList()
    ): MediaInfo {
        val link = holder.currentLinks[index]
        val movieMetadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE)
        movieMetadata.putString(
            MediaMetadata.KEY_SUBTITLE,
            if (holder.isMovie)
                "${link.name} ${Qualities.getStringByInt(link.quality)}"
            else
                (epData.name ?: "Episode ${epData.episode}") + " - ${link.name} ${Qualities.getStringByInt(link.quality)}"
        )

        holder.title?.let {
            movieMetadata.putString(MediaMetadata.KEY_TITLE, it)
        }

        val srcPoster = epData.poster ?: holder.poster
        if (srcPoster != null) {
            movieMetadata.addImage(WebImage(srcPoster.toUri()))
        }

        val tracks = castVttTracks(subtitles).map { (id, sub) ->
            MediaTrack.Builder(id, MediaTrack.TYPE_TEXT)
                .setName(sub.name)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId(sub.url)
                .setContentType("text/vtt")
                .build()
        }

        val builder = MediaInfo.Builder(CastProxy.castUrl(link))
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(when(link.type) {
                ExtractorLinkType.M3U8 -> MimeTypes.APPLICATION_M3U8
                ExtractorLinkType.DASH -> MimeTypes.APPLICATION_MPD
                else -> {
                    val path = link.url.substringBefore('?').lowercase()
                    when {
                        path.endsWith(".webm") -> "video/webm"
                        path.endsWith(".mkv") -> "video/x-matroska"
                        else -> MimeTypes.VIDEO_MP4
                    }
                }
            })
            .setMetadata(movieMetadata)
            .setMediaTracks(tracks + extraTracks)
        data?.let {
            builder.setCustomData(data)
        }

        return builder.build()
    }

    fun awaitLinks(
        pending: PendingResult<RemoteMediaClient.MediaChannelResult>?,
        callback: (Boolean) -> Unit
    ) {
        if (pending == null) return
        main {
            val res = withContext(Dispatchers.IO) { pending.await() }
            val code = res.status.statusCode
            when {
                res.status.isSuccess -> Unit
                // The user stopped or replaced the cast, do not skip to the next link.
                code == CastStatusCodes.CANCELED || code == CastStatusCodes.INTERRUPTED -> Unit
                else -> {
                    callback.invoke(true)
                    println("CAST FAILED ($code) AND LOAD NEXT")
                }
            }
        }
    }

    // Bumped on every cast start so a slow background subtitle extraction
    // does not reload a cast the user has since replaced.
    @Volatile
    private var castGeneration = 0

    // The dual-sub pair currently sent to the TV as one merged track, if any.
    var activeDualSubtitles: Pair<SubtitleData, SubtitleData>? = null
        private set

    fun CastSession?.startCast(
        apiName: String,
        isMovie: Boolean,
        title: String?,
        poster: String?,
        currentEpisodeIndex: Int,
        episodes: List<ResultEpisode>,
        currentLinks: List<ExtractorLink>,
        subtitles: List<SubtitleData>,
        startIndex: Int? = null,
        startTime: Long? = null,
        preferDirect: Boolean = true,
        activeSubtitle: SubtitleData? = null,
        secondarySubtitle: SubtitleData? = null,
        /** Called when every link has failed to load on the TV. */
        onAllLinksFailed: (() -> Unit)? = null,
    ): Boolean {
        if (this == null) return false
        if (episodes.isEmpty()) return false
        if (currentEpisodeIndex >= episodes.size) return false

        val generation = ++castGeneration
        val hasEmbedded = listOfNotNull(activeSubtitle, secondarySubtitle)
            .any { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }
        if (hasEmbedded && activeSubtitle != null) {
            // Embedded subtitles have no URL the TV can fetch. Start playing at
            // once without them, extract the text tracks from the video file on
            // the phone, then reload at the current position with the track.
            val dualPair = secondarySubtitle?.let { activeSubtitle to it }
            activeDualSubtitles = dualPair
            val session = this
            val ok = session.startCastInternal(
                apiName, isMovie, title, poster, currentEpisodeIndex, episodes,
                currentLinks, subtitles, startIndex, startTime, preferDirect,
                null, null,
                onAllLinksFailed = onAllLinksFailed,
            )
            val link = startIndex?.let { currentLinks.getOrNull(it) } ?: currentLinks.firstOrNull()
            main {
                showToast("Extracting embedded subtitles for the TV. This can take a minute.", Toast.LENGTH_LONG)
                val track = withContext(Dispatchers.IO) {
                    if (dualPair != null) {
                        CastDualSub.buildMergedTrack(
                            castVttTracks(subtitles).size, dualPair.first, dualPair.second, link,
                        )
                    } else {
                        CastDualSub.buildSingleTrack(castVttTracks(subtitles).size, activeSubtitle, link)
                    }
                }
                if (generation != castGeneration || !session.isConnected) return@main
                if (track == null) {
                    showToast(
                        "Could not extract that embedded subtitle. Only text subtitles inside mkv files work.",
                        Toast.LENGTH_LONG
                    )
                    return@main
                }
                val position = session.remoteMediaClient?.approximateStreamPosition ?: startTime
                session.startCastInternal(
                    apiName, isMovie, title, poster, currentEpisodeIndex, episodes,
                    currentLinks, subtitles, startIndex, position, preferDirect,
                    activeSubtitle, track,
                    onAllLinksFailed = onAllLinksFailed,
                )
            }
            return ok
        }

        if (activeSubtitle != null && secondarySubtitle != null) {
            // Dual subtitles on the TV: the default receiver renders a single
            // text track, so both languages are merged into one WebVTT served
            // from the phone. The download is async; the load happens after.
            activeDualSubtitles = activeSubtitle to secondarySubtitle
            val session = this
            main {
                val merged = withContext(Dispatchers.IO) {
                    CastDualSub.buildMergedTrack(
                        castVttTracks(subtitles).size,
                        activeSubtitle,
                        secondarySubtitle,
                    )
                }
                // Any other non-VTT subtitle becomes a switchable cast track
                // too, instead of only the merged pair being usable.
                val rest = subtitles.filter {
                    it.url != activeSubtitle.url && it.url != secondarySubtitle.url &&
                        !it.url.substringBefore('?').lowercase().endsWith(".vtt")
                }
                val converted = convertSubtitlesToVtt(
                    rest, castVttTracks(subtitles).size + 1
                )
                session.startCastInternal(
                    apiName, isMovie, title, poster, currentEpisodeIndex, episodes,
                    currentLinks, subtitles, startIndex, startTime, preferDirect,
                    activeSubtitle, merged,
                    convertedTracks = converted,
                    onAllLinksFailed = onAllLinksFailed,
                )
            }
            return true
        }

        activeDualSubtitles = null

        val nonVtt = subtitles.filter {
            !it.url.substringBefore('?').lowercase().endsWith(".vtt")
        }
        if (nonVtt.isNotEmpty()) {
            // The receiver only renders WebVTT, so convert every other
            // subtitle up front and serve them from the phone. Previously
            // only the subtitle active at load time was converted, so no
            // other non-VTT subtitle could be switched to mid-cast.
            val session = this
            main {
                val converted = convertSubtitlesToVtt(
                    nonVtt, castVttTracks(subtitles).size
                )
                session.startCastInternal(
                    apiName, isMovie, title, poster, currentEpisodeIndex, episodes,
                    currentLinks, subtitles, startIndex, startTime, preferDirect,
                    activeSubtitle, null,
                    convertedTracks = converted,
                    onAllLinksFailed = onAllLinksFailed,
                )
            }
            return true
        }

        return startCastInternal(
            apiName, isMovie, title, poster, currentEpisodeIndex, episodes,
            currentLinks, subtitles, startIndex, startTime, preferDirect,
            activeSubtitle, null,
            onAllLinksFailed = onAllLinksFailed,
        )
    }

    /**
     * Converts subtitles the receiver cannot render (srt, ass, …) into
     * WebVTT tracks served from the phone, each with the id it will have in
     * the cast MediaInfo. Subtitles that cannot be converted (e.g. embedded
     * ones without a link) are skipped, not failed.
     */
    private suspend fun convertSubtitlesToVtt(
        subs: List<SubtitleData>,
        baseId: Int,
    ): List<MergedCastTrack> = withContext(Dispatchers.IO) {
        subs.mapIndexedNotNull { index, sub ->
            CastDualSub.buildSingleTrack(baseId + index, sub)
        }
    }

    private fun CastSession.startCastInternal(
        apiName: String,
        isMovie: Boolean,
        title: String?,
        poster: String?,
        currentEpisodeIndex: Int,
        episodes: List<ResultEpisode>,
        currentLinks: List<ExtractorLink>,
        subtitles: List<SubtitleData>,
        startIndex: Int? = null,
        startTime: Long? = null,
        preferDirect: Boolean = true,
        activeSubtitle: SubtitleData? = null,
        mergedTrack: MergedCastTrack? = null,
        convertedTracks: List<MergedCastTrack> = emptyList(),
        onAllLinksFailed: (() -> Unit)? = null,
    ): Boolean {
        try {
            if (episodes.isEmpty()) return false
            if (currentEpisodeIndex >= episodes.size) return false

            val epData = episodes[currentEpisodeIndex]

            // The TV receiver fetches the video URL itself and cannot send the
            // Referer/headers the phone player sends, so a link that needs them
            // plays on the phone but fails on the TV. Prefer links the receiver
            // can fetch directly; the rest stay as fallback.
            val orderedLinks = currentLinks.sortedWith(
                compareBy<ExtractorLink> { it.headers.isNotEmpty() || it.referer.isNotBlank() }
            )
            if (orderedLinks.isEmpty()) return false

            // startIndex refers to currentLinks; remap it onto the reordered list.
            val requestedLink = startIndex?.takeIf { it in currentLinks.indices }
                ?.let { currentLinks[it] }
            var index = requestedLink?.let { orderedLinks.indexOf(it) }
                ?.takeIf { it >= 0 } ?: 0
            // If the chosen link needs headers the receiver cannot send, start
            // with the best direct link instead of one that is bound to fail.
            // Only on the initial cast: retries walk the list in order and must
            // not jump back to a link that already failed.
            // The on-phone proxy serves header links to the TV, so a link
            // that needs headers is playable when the proxy is up: only
            // jump away from the chosen link when the proxy is unavailable.
            // Before this, the TV was always handed a different (direct)
            // source than the one that plays on the phone, even when the
            // chosen source would have worked through the proxy.
            if (preferDirect && (orderedLinks[index].headers.isNotEmpty() || orderedLinks[index].referer.isNotBlank()) && !CastProxy.available()) {
                val firstDirect = orderedLinks.indexOfFirst {
                    it.headers.isEmpty() && it.referer.isBlank()
                }
                if (firstDirect >= 0) index = firstDirect
            }

            // Remember which tracks are active so mid-cast switches keep the
            // other track active too. The audio default is left to the receiver.
            // A converted (ex-srt/ass) subtitle is active via its converted
            // track; a native VTT subtitle via its own track id.
            convertedTrackSources = convertedTracks.mapNotNull { track ->
                track.sourceUrl?.let { track.id to it }
            }.toMap()
            activeTextTrackId = mergedTrack?.id ?: activeSubtitle?.let { sel ->
                convertedTracks.firstOrNull { it.sourceUrl == sel.url }?.id
                    ?: castVttTracks(subtitles).firstOrNull { it.second.url == sel.url }?.first
            }
            activeAudioTrackId = null

            val holder =
                MetadataHolder(
                    apiName,
                    isMovie,
                    title,
                    poster,
                    currentEpisodeIndex,
                    episodes,
                    orderedLinks,
                    subtitles
                )

            val mediaItem =
                getMediaInfo(
                    epData,
                    holder,
                    index,
                    JSONObject(holder.toJson()),
                    subtitles,
                    extraTracks = convertedTracks.map { track ->
                        MediaTrack.Builder(track.id, MediaTrack.TYPE_TEXT)
                            .setName(track.name)
                            .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                            .setContentId(track.url)
                            .setContentType("text/vtt")
                            .build()
                    } + listOfNotNull(mergedTrack?.let { track ->
                        MediaTrack.Builder(track.id, MediaTrack.TYPE_TEXT)
                            .setName(track.name)
                            .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                            .setContentId(track.url)
                            .setContentType("text/vtt")
                            .build()
                    })
                )

            val loadRequest = MediaLoadRequestData.Builder().setMediaInfo(mediaItem)
                .setCurrentTime(startTime ?: 0L)
            activeTextTrackId?.let { loadRequest.setActiveTrackIds(longArrayOf(it)) }

            // Every link has failed on the TV: say so and hand control back
            // to the caller so local playback can resume, instead of leaving
            // the player paused with nothing playing anywhere.
            fun onCastExhausted() {
                showToast("Casting failed on all sources", Toast.LENGTH_LONG)
                onAllLinksFailed?.invoke()
            }

            val client = this.remoteMediaClient
            val pending = client?.load(loadRequest.build())
            if (pending == null) {
                // No media client to load with (session gone mid-start):
                // previously this silently did nothing and left the local
                // player paused. Treat it as an exhausted cast.
                onCastExhausted()
                return false
            }
            // load() returning success only means the receiver accepted the
            // item, not that it can fetch or play it. A receiver that cannot
            // play the media reports IDLE with a failure reason, which
            // nobody watched before: the TV sat black / loading forever,
            // the phone thought casting worked, and no other source was
            // ever tried. Watch for that and run the same next-link retry
            // as a load failure. Guarded so a load failure and a status
            // failure for the same item retry only once.
            var statusCallback: RemoteMediaClient.Callback? = null
            val retryDone = AtomicBoolean(false)
            fun tryNextLink() {
                if (!retryDone.compareAndSet(false, true)) return
                statusCallback?.let { client?.unregisterCallback(it) }
                if (orderedLinks.size > index + 1)
                    startCastInternal(
                        apiName,
                        isMovie,
                        title,
                        poster,
                        currentEpisodeIndex,
                        episodes,
                        orderedLinks,
                        subtitles,
                        index + 1,
                        startTime,
                        preferDirect = false,
                        activeSubtitle = activeSubtitle,
                        mergedTrack = mergedTrack,
                        convertedTracks = convertedTracks,
                        onAllLinksFailed = onAllLinksFailed,
                    )
                else
                    onCastExhausted()
            }
            statusCallback = object : RemoteMediaClient.Callback() {
                override fun onStatusUpdated() {
                    val status = client?.mediaStatus ?: return
                    // Only react to the item we just loaded, not a stale
                    // status left over from a previous load.
                    if (status.mediaInfo?.contentId != mediaItem.contentId) return
                    when (status.playerState) {
                        MediaStatus.PLAYER_STATE_PLAYING,
                        MediaStatus.PLAYER_STATE_BUFFERING,
                        MediaStatus.PLAYER_STATE_PAUSED -> {
                            // The TV is playing (or buffering / paused after
                            // playing): this load worked, stop watching it.
                            client?.unregisterCallback(this)
                        }
                        MediaStatus.PLAYER_STATE_IDLE -> {
                            val reason = status.idleReason
                            if (reason != MediaStatus.IDLE_REASON_NONE &&
                                reason != MediaStatus.IDLE_REASON_FINISHED &&
                                reason != MediaStatus.IDLE_REASON_CANCELED &&
                                reason != MediaStatus.IDLE_REASON_INTERRUPTED
                            ) {
                                println("CAST LOAD FAILED ON TV (idleReason=$reason), TRY NEXT")
                                tryNextLink()
                            }
                        }
                    }
                }
            }
            client?.registerCallback(statusCallback)
            awaitLinks(pending) { tryNextLink() }
            return true
        } catch (e: Exception) {
            logError(e)
            return false
        }
    }

    // region Mid-cast track control

    // The default receiver only renders WebVTT text tracks, so other
    // formats (srt, ass) are left out instead of risking a failed load.
    // Returns the castable subtitles with their cast track ids.
    fun castVttTracks(subtitles: List<SubtitleData>): List<Pair<Long, SubtitleData>> {
        var id = 0L
        return subtitles.filter {
            it.url.substringBefore('?').lowercase().endsWith(".vtt")
        }.map { id++ to it }
    }

    // Active cast tracks, remembered so switching one keeps the other active.
    private var activeTextTrackId: Long? = null
    private var activeAudioTrackId: Long? = null

    /** Converted (ex-srt/ass) cast tracks from the last load: track id to
     * the source subtitle URL they were converted from. */
    private var convertedTrackSources: Map<Long, String> = emptyMap()

    /**
     * Track id the TV can switch to for this subtitle: its native VTT track,
     * or its converted track when the subtitle was converted at cast start.
     * Null when the subtitle has no cast track yet.
     */
    fun castTrackIdFor(subtitles: List<SubtitleData>, subtitle: SubtitleData?): Long? {
        if (subtitle == null) return null
        castVttTracks(subtitles).firstOrNull { it.second.url == subtitle.url }
            ?.let { return it.first }
        return convertedTrackSources.entries
            .firstOrNull { it.value == subtitle.url }?.key
    }

    private fun CastSession?.applyActiveCastTracks() {
        val client = this?.remoteMediaClient ?: return
        val ids = listOfNotNull(activeTextTrackId, activeAudioTrackId)
        client.setActiveMediaTracks(ids.toLongArray())
    }

    /** Switch the subtitle shown on the TV mid-cast. Pass null to hide subtitles. */
    fun CastSession?.setCastSubtitle(subtitles: List<SubtitleData>, subtitle: SubtitleData?) {
        if (this == null) return
        activeDualSubtitles = null
        activeTextTrackId = castTrackIdFor(subtitles, subtitle)
        applyActiveCastTracks()
    }

    /** Audio tracks the receiver reports for the currently loaded media. */
    fun CastSession?.getCastAudioTracks(): List<MediaTrack> {
        return this?.remoteMediaClient?.mediaInfo?.mediaTracks
            ?.filter { it.type == MediaTrack.TYPE_AUDIO } ?: emptyList()
    }

    /** Switch the audio track on the TV mid-cast. */
    fun CastSession?.setCastAudioTrack(trackId: Long) {
        if (this == null) return
        activeAudioTrackId = trackId
        applyActiveCastTracks()
    }

    /** Switch the active text track by receiver track id (used by the cast controller). */
    fun CastSession?.setCastTextTrackId(trackId: Long?) {
        if (this == null) return
        activeDualSubtitles = null
        activeTextTrackId = trackId
        applyActiveCastTracks()
    }
    // endregion
}
