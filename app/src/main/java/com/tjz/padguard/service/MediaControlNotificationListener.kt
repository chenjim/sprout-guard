package com.tjz.padguard.service

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.KeyEvent

data class ActiveMediaSnapshot(
    val title: String,
    val artist: String,
    val isPlaying: Boolean,
    val packageName: String,
    val hasRichMetadata: Boolean
)

/**
 * 轻量级系统媒体会话监听服务：
 * - 仅用于向 MediaSessionManager 查询当前正在播放的歌曲名、歌手与播放状态，并转发上一曲/暂停/下一曲指令；
 * - 不读取、不存储任何通知正文或聊天内容。
 */
class MediaControlNotificationListener : NotificationListenerService() {

    enum class MediaCommand { PREVIOUS, PLAY_PAUSE, NEXT }

    companion object {

        fun isNotificationAccessEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val target = ComponentName(context, MediaControlNotificationListener::class.java)
            val fullName = target.flattenToString()
            val shortName = target.flattenToShortString()
            return flat.split(':').any { token ->
                val clean = token.trim()
                clean.equals(fullName, ignoreCase = true) ||
                    clean.equals(shortName, ignoreCase = true)
            }
        }

        fun getActiveMediaSnapshot(context: Context): ActiveMediaSnapshot? {
            if (isNotificationAccessEnabled(context)) {
                val controller = resolvePrimaryController(context)
                if (controller != null) {
                    val state = controller.playbackState?.state ?: PlaybackState.STATE_NONE
                    val isPlaying = state == PlaybackState.STATE_PLAYING ||
                        state == PlaybackState.STATE_BUFFERING
                    val meta = controller.metadata
                    val rawTitle = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    val rawArtist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        ?: ""
                    if (isPlaying || rawTitle != null) {
                        return ActiveMediaSnapshot(
                            title = rawTitle ?: "后台音频播放中",
                            artist = rawArtist,
                            isPlaying = isPlaying,
                            packageName = controller.packageName.orEmpty(),
                            hasRichMetadata = rawTitle != null
                        )
                    }
                }
            }

            // 未授权通知使用权或无元数据会话时，若系统正在播音，依然浮现兜底三键播控
            val am = context.getSystemService(AudioManager::class.java)
            if (am?.isMusicActive == true) {
                return ActiveMediaSnapshot(
                    title = "后台音频播放中",
                    artist = if (isNotificationAccessEnabled(context)) "" else "在家长设置开启「通知使用权」可显示歌名",
                    isPlaying = true,
                    packageName = "",
                    hasRichMetadata = false
                )
            }
            return null
        }

        fun dispatchCommand(context: Context, command: MediaCommand) {
            if (isNotificationAccessEnabled(context)) {
                val controller = resolvePrimaryController(context)
                if (controller != null) {
                    val handled = runCatching {
                        val controls = controller.transportControls
                        when (command) {
                            MediaCommand.PREVIOUS -> controls.skipToPrevious()
                            MediaCommand.NEXT -> controls.skipToNext()
                            MediaCommand.PLAY_PAUSE -> {
                                val st = controller.playbackState?.state ?: PlaybackState.STATE_NONE
                                if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                                    controls.pause()
                                } else {
                                    controls.play()
                                }
                            }
                        }
                        true
                    }.getOrDefault(false)
                    if (handled) return
                }
            }

            val am = context.getSystemService(AudioManager::class.java) ?: return
            val keyCode = when (command) {
                MediaCommand.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                MediaCommand.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                MediaCommand.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            }
            runCatching {
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
        }

        private fun resolvePrimaryController(context: Context): MediaController? {
            val msm = context.getSystemService(MediaSessionManager::class.java) ?: return null
            val listenerComp = ComponentName(context, MediaControlNotificationListener::class.java)
            val controllers = runCatching { msm.getActiveSessions(listenerComp) }
                .getOrDefault(emptyList())
            if (controllers.isEmpty()) return null

            controllers.firstOrNull {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            }?.let { return it }

            return controllers.firstOrNull { c ->
                val st = c.playbackState?.state
                val hasTitle = !c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
                st == PlaybackState.STATE_PAUSED || hasTitle
            }
        }
    }
}
