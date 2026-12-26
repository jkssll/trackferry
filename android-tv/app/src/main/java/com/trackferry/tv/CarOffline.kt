package com.trackferry.tv

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 车机现在没网。电视上总是 false。 */
@Composable
internal fun carOffline(): Boolean {
    val on by CarMode.on.collectAsState()
    val offline by CarNet.offline.collectAsState()
    return on && offline
}

/** 没网时顶上的一行字，连上就没了。 */
@Composable
internal fun CarOfflineLine(gutter: Dp, action: String, onAction: () -> Unit) {
    val stuck by CarNet.stuck.collectAsState()
    Row(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        FitText(if (stuck) "没网，这些歌没存，连上就接着放" else "现在没网，能放存在车机里的歌，连上后自动恢复",
            Modifier.weight(1f, fill = false), color = Muted, fontSize = 15.sp)
        if (action.isNotEmpty()) TvButton(action, onClick = onAction)
    }
}

/** 存在车机里的歌，最近听的在前。 */
@Composable
internal fun CarSongs(nas: NasConnection, player: Player, gutter: Dp, now: () -> Unit, play: (List<NasTrack>, Int) -> Unit) {
    val songs by CarStore.songs.collectAsState()
    val heard = rememberPlayback(player, withItems = false)
    val first = remember { FocusRequester() }
    val current = mediaRef(heard.mediaId)?.toLongOrNull()
    val resume = heard.title.isNotBlank() && (heard.playing || songs.any { it.track == current } &&
        PlaybackService.canResume?.invoke() == true)
    LaunchedEffect(songs.isEmpty(), resume) { if (resume || songs.isNotEmpty()) { withFrameNanos {}; first.take() } }
    Column(Modifier.fillMaxSize().padding(horizontal = gutter)) {
        if (resume) TvButton(if (heard.playing) "正在播放：${heard.title}" else "接着听：${heard.title}", Modifier.hang().focusRequester(first), primary = true) {
            if (!heard.playing) {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                player.play()
            }
            now()
        }
        Text(if (songs.isEmpty()) "还没有歌存到车机。有网时听过的歌会存下来。" else "存在车机里的歌 · ${songs.size} 首",
            Modifier.padding(top = 10.dp, bottom = 6.dp), color = Muted, fontSize = 15.sp)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            keyedItemsIndexed(songs, key = { _, it -> it.track }) { i, copy ->
                val song = copy.song
                FerryTile(Modifier.fillMaxWidth().then(if (i == 0 && !resume) Modifier.focusRequester(first) else Modifier), onClick = { play(songs.map { it.song }, i) }) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        FerryCover(song.album.ifBlank { song.title }, rememberSongArt(nas, song.cover, song.title, song.artist, song.album), Modifier.size(44.dp), radius = 8)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            FitText(song.title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                            FitText(listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · "), color = Muted, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

/** 设置里「车机模式」下面的一段：存多少、占了多少、清空。 */
@Composable
internal fun CarKeepSettings(short: Boolean, option: @Composable (label: String, desc: String, chosen: Boolean, onClick: () -> Unit) -> Unit) {
    val context = LocalContext.current
    val keep by CarMode.keep.collectAsState()
    val used by CarStore.used.collectAsState()
    val songs by CarStore.songs.collectAsState()
    val scope = rememberCoroutineScope()
    var clearing by remember { mutableStateOf(false) }
    Text("把歌存到车机", Modifier.padding(start = 16.dp, top = 6.dp, bottom = 4.dp), color = Muted, fontSize = if (short) 13.sp else 15.sp)
    CarKeep.entries.forEach { k -> option(k.label, k.note, k == keep) { CarMode.choose(context, k) } }
    val size = Formatter.formatShortFileSize(context, used)
    Text(listOf(
        if (used > 0) "已存 ${songs.size} 首，占 $size。" else "还没有存歌。",
        "听过的和接下来的几首会存下来，没网也能放。满了先删最久没听的，车机空间不够时会少存。在线歌不存。",
    ).joinToString(""), Modifier.padding(start = 16.dp, top = 8.dp), color = Muted, fontSize = 13.sp)
    if (used > 0) TvButton(if (clearing) "正在清空…" else "清空存下的歌", Modifier.padding(start = 6.dp)) {
        if (clearing) return@TvButton
        clearing = true
        scope.launch {
            CarStore.stopAhead?.invoke()
            val playing = PlaybackService.playingTrack?.invoke()
            withContext(Dispatchers.IO) { CarStore.clear(playing) }
            clearing = false
        }
    }
}
