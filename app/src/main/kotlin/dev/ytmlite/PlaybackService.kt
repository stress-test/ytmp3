package dev.ytmlite

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Phát nhạc nền. Chọn cho ít tốn pin:
 * - chỉ âm thanh: tắt hẳn track video, không giải mã hình;
 * - đệm lớn (60-120 s) để mạng nghỉ lâu giữa các lần tải;
 * - WAKE_MODE_NETWORK: giữ CPU/Wi-Fi chỉ khi đang phát;
 * - tự dừng khi rút tai nghe, tự nhường tiếng khi có cuộc gọi;
 * - link được lấy lúc mở luồng (ytm:<id>), không giải sẵn cả hàng chờ.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null

    /** Các bài mà link AAC trực tiếp bị từ chối: chuyển sang HLS. */
    private val hlsIds = ConcurrentHashMap.newKeySet<String>()

    override fun onCreate() {
        super.onCreate()

        val http = OkHttpDataSource.Factory(Yt.http).setUserAgent(Yt.UA)
        val resolver = ResolvingDataSource.Resolver { spec ->
            if (spec.uri.scheme != "ytm") {
                spec
            } else {
                val id = spec.uri.schemeSpecificPart
                val url = try {
                    runBlocking { Yt.resolve(id, id in hlsIds) }
                } catch (e: Exception) {
                    throw if (e is IOException) e else IOException(e)
                }
                spec.withUri(Uri.parse(url))
            }
        }

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ResolvingDataSource.Factory(http, resolver)))
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(60_000, 120_000, 2_500, 5_000)
                    .build()
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val item = player.currentMediaItem ?: return
                val index = player.currentMediaItemIndex
                if (hlsIds.add(item.mediaId)) {
                    // Link AAC bị cắt hoặc hết hạn: thử lại bằng HLS, giữ vị trí đang nghe.
                    val pos = player.currentPosition
                    player.replaceMediaItem(
                        index,
                        item.buildUpon().setMimeType(MimeTypes.APPLICATION_M3U8).build()
                    )
                    player.seekTo(index, pos)
                    player.prepare()
                    player.play()
                } else if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.prepare()
                    player.play()
                }
            }
        })

        session = MediaSession.Builder(this, player)
            .setCallback(object : MediaSession.Callback {
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> {
                    val items = mediaItems.map {
                        it.buildUpon()
                            .setUri("ytm:${it.mediaId}")
                            .setMimeType(if (it.mediaId in hlsIds) MimeTypes.APPLICATION_M3U8 else null)
                            .build()
                    }.toMutableList()
                    return Futures.immediateFuture(items)
                }
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}
