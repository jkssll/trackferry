package com.trackferry.tv

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/*
 * 「存歌上车」页面用的话术和勾选动作，画面在 CarKeepScreen.kt 和 CarOffline.kt。
 * 存歌本身在 CarKeeper，这里只读它的快照、替用户按按钮。
 */

// ——— 话术 ———

/** 总状态下面能按的事。 */
internal enum class KeepAct(val label: String) {
    Pause("暂停"), Resume("继续"), Once("这次允许"), Always("以后都允许"), NotNow("先不存"),
    Retry("全部重试"), Which("看是哪几首"), Clean("去设置里清理"), Again("再试一次"), Songs("听车里的歌"),
}

/** [alert]：要用户拿主意，或有歌没存下。 */
internal data class KeepNotice(val title: String, val detail: String, val acts: List<KeepAct>, val alert: Boolean = false)

/** 没存下的歌各是什么原因。 */
internal data class KeepFaults(val gone: Int = 0, val unfit: Int = 0, val later: Int = 0) {
    val words get() = listOfNotNull(
        "曲库里没有了 $gone 首".takeIf { gone > 0 }, "这台车机放不了 $unfit 首".takeIf { unfit > 0 }, "暂时没存下 $later 首".takeIf { later > 0 },
    ).joinToString("，")
}

private const val GONE = "曲库里没有了"
private const val UNFIT = "这台车机放不了"
private const val LATER = "暂时没存下"

/** 没存下的原因；没出错的是 null。 */
internal fun faultOf(task: KeepTask): String? = when {
    task.phase == KeepPhase.Missing -> GONE
    task.phase != KeepPhase.Failed -> null
    task.reason == UNFIT -> UNFIT
    else -> LATER
}

internal fun faultsOf(tasks: Iterable<KeepTask>): KeepFaults {
    val all = tasks.mapNotNull(::faultOf).groupingBy { it }.eachCount()
    return KeepFaults(all[GONE] ?: 0, all[UNFIT] ?: 0, all[LATER] ?: 0)
}

internal fun timeLeft(seconds: Long): String {
    val minutes = (seconds + 59) / 60
    return when {
        seconds < 60 -> "不到 1 分钟"
        minutes < 60 -> "大约还要 $minutes 分钟"
        minutes % 60 == 0L -> "大约还要 ${minutes / 60} 小时"
        else -> "大约还要 ${minutes / 60} 小时 ${minutes % 60} 分钟"
    }
}

/** 总状态怎么说、能做什么。[rested] 是系统到点让存歌停下，不是用户按的暂停。 */
internal fun keepNotice(s: KeepSummary, faults: KeepFaults, offline: Boolean, rested: Boolean, size: (Long) -> String): KeepNotice {
    val count = "存好 ${s.stored} / ${s.total} 首"
    val left = (s.estimatedBytes - s.bytes).coerceAtLeast(0)
    val which = if (s.failed > 0) listOf(KeepAct.Which) else emptyList()
    fun notice(title: String, detail: String, vararg acts: KeepAct, alert: Boolean = false, songs: Boolean = true) =
        KeepNotice(title, detail, acts.toList() + (if (songs) listOf(KeepAct.Songs) else emptyList()), alert)
    return when (s.status) {
        KeepStatus.Loading -> notice("正在读取车里的歌…", "马上就好。")
        KeepStatus.StorageError -> notice("车机的存储打不开", "没有删掉任何歌。再试一次，还不行就重启车机。", KeepAct.Again, alert = true)
        KeepStatus.Idle -> notice("还没选要存的歌", if (offline) "现在没网。连上家里的 Wi-Fi 或手机热点，再来勾歌单。" else "勾上想听的歌单就开始存，存好后路上没网也能听。")
        KeepStatus.Saving -> notice("存好 ${s.stored} 首，共 ${s.total} 首",
            listOfNotNull(s.secondsLeft?.let { "正在存，${timeLeft(it)}。" } ?: "正在存，还在算要多久。",
                "${s.shortSongs} 首放不下，还差 ${size(s.shortBytes)}。".takeIf { s.shortSongs > 0 },
                "${s.failed} 首没存下。".takeIf { s.failed > 0 }).joinToString(""),
            KeepAct.Pause, *which.toTypedArray())
        KeepStatus.Paused -> notice("已暂停，$count", if (rested) "存了很久，系统让它歇一下。点「继续」接着存。" else "点「继续」接着存。", KeepAct.Resume, *which.toTypedArray())
        KeepStatus.Offline -> notice("没网了，$count", if (s.stored > 0) "存好的现在就能听，连上后自动接着存。" else "连上后自动接着存。", *which.toTypedArray())
        KeepStatus.Metered -> notice("要用现在的网络存吗？", "$count。现在用的是热点或外面的网络，" + when {
            left > 0 && s.unknownSongs > 0 -> "剩下的大约要 ${size(left)} 流量，另有 ${s.unknownSongs} 首还不知道多大。"
            left > 0 -> "剩下的大约要 ${size(left)} 流量。"
            else -> "剩下的歌还不知道多大。"
        }, KeepAct.Once, KeepAct.Always, KeepAct.NotNow, alert = true)
        KeepStatus.NoSpace -> notice("空间不够，$count",
            "${s.shortSongs} 首放不下，还差 ${size(s.shortBytes)}。可以取消几张不听的歌单，或到「设置 → 车机模式」清空自动存的歌。",
            KeepAct.Clean, KeepAct.Again, *which.toTypedArray(), alert = true)
        KeepStatus.Complete -> notice(if (s.total == 1) "1 首存好了" else "${s.total} 首都存好了", "占 ${size(s.bytes)}，没网也能听。")
        KeepStatus.Failed -> notice("存好 ${s.stored} / ${s.total} 首，${s.failed} 首没存下", faults.words.ifEmpty { "可以再试一次" } + "。",
            KeepAct.Retry, KeepAct.Which, alert = true)
    }
}

/** 首页那一行。 */
internal fun keepLine(s: KeepSummary, notice: KeepNotice): String = when (s.status) {
    KeepStatus.Idle, KeepStatus.Loading -> "趁有网把想听的歌存到车里，路上没网也能听"
    KeepStatus.Saving -> "正在存歌，${notice.title}"
    KeepStatus.Metered -> "存歌在等你确认网络"
    else -> notice.title
}

/** 还没读歌单时按一首四分钟估；原文件大小不一，不猜。 */
internal fun roughBytes(songs: Int, kbps: Int): Long? = if (kbps <= 0 || songs <= 0) null else songs * 240_000L * kbps / 8

internal fun bytesOf(songs: List<NasTrack>, kbps: Int): Long? {
    if (kbps <= 0) return null
    val known = songs.filter { it.id > 0 }.distinctBy { it.id }.sumOf { it.duration.coerceAtLeast(0) }
    return (known * kbps / 8).takeIf { it > 0 }
}

/** 来源那一行的小字。 */
internal fun sourceNote(state: KeepListState?, reading: Boolean, count: Int, rough: String?): String {
    if (reading) return "正在处理…"
    if (state == null) return listOfNotNull("$count 首".takeIf { count > 0 }, rough?.let { "约 $it" }).joinToString(" · ")
    val all = state.list.ids.size
    val skipped = "${state.list.skipped} 首在线歌不存".takeIf { state.list.skipped > 0 }
    val done = if (state.stored == all) when (all) { 0 -> "没有能存的歌"; 1 -> "存好了"; else -> "$all 首都存好了" } else "存好 ${state.stored} / $all 首"
    val more = when {
        state.failed > 0 -> "${state.failed} 首没存下"
        state.status == KeepStatus.Paused -> "已暂停"
        state.status == KeepStatus.Metered -> "等确认网络"
        state.status == KeepStatus.Offline -> "等有网"
        state.status == KeepStatus.NoSpace -> "空间不够"
        else -> null
    }
    return listOfNotNull(done, more, skipped).joinToString(" · ")
}

/** 歌曲菜单里那一行。[own] 是单独存的，不是跟着歌单存的。 */
internal data class CarSongWords(val label: String, val note: String, val on: Boolean)
internal fun carSongWords(task: KeepTask?, own: Boolean, busy: Boolean, sure: Boolean): CarSongWords {
    if (busy) return CarSongWords("存到车里", "正在处理…", task != null)
    if (task == null) return CarSongWords("存到车里", "没网也能听", false)
    val fault = faultOf(task)
    val label = when {
        fault != null -> "没存到车里：$fault"
        task.phase == KeepPhase.Stored -> if (own) "已存到车里" else "已随歌单存到车里"
        else -> if (own) "正在等着存到车里" else "正随歌单存到车里"
    }
    return CarSongWords(label, if (!own) "" else if (sure) "再点一次就取消" else "点一下取消", true)
}

internal fun dropWords(only: Int, shared: Int, gone: Boolean): String = listOfNotNull(
    if (only == 0) "里面的歌别处也勾了，都会留着。"
    else if (gone) "有 $only 首只在这里用到。现在没开自动存歌，取消后会从车里删掉。"
    else "有 $only 首只在这里用到，会变回自动存的，空间不够时可能被清掉。",
    "另外 $shared 首别处也勾了，照样留着。".takeIf { only > 0 && shared > 0 },
).joinToString("")

// ——— 勾选 ———

/** 还能放多少。一首都没存过时存歌的目录还没建，底层问不到，会回 0，这时看它要建在的地方。 */
internal suspend fun carRoom(context: Context): Long {
    val room = CarKeeper.available(context)
    if (room > 0) return room
    return withContext(Dispatchers.IO) {
        val home = context.noBackupFilesDir
        if (File(home, "car_songs").exists()) 0 else (home.usableSpace - spareSpace(home.totalSpace)).coerceAtLeast(0)
    }
}

internal data class CarPick(val key: KeepKey, val title: String, val item: Collection? = null, val song: NasTrack? = null) {
    companion object {
        private val sources = setOf("playlist", "favorites", "album", "artist")
        fun of(item: Collection): CarPick? = if (item.source in sources) CarPick(KeepKey.of(item), item.title, item) else null
        fun of(song: NasTrack): CarPick? = if (song.id > 0) CarPick(KeepKey.song(song.id), song.title, song = song) else null
    }
}

internal sealed interface CarAsk {
    /** 放不下。[need] 是新勾的，[queued] 是早先勾了还没存完的，[room] 是还能放的。 */
    data class NoRoom(val pick: CarPick, val need: Long, val queued: Long, val room: Long) : CarAsk
    data class Drop(val key: KeepKey, val title: String, val only: Int, val shared: Int, val gone: Boolean) : CarAsk
}

/** 勾选要读歌单、算大小，用户可以勾完就走，所以不跟着页面的作用域。 */
internal object CarPicks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val working = MutableStateFlow(emptySet<KeepKey>())
    private val words = MutableStateFlow("")
    private val asking = MutableStateFlow<CarAsk?>(null)
    val busy: StateFlow<Set<KeepKey>> = working
    val said: StateFlow<String> = words
    val ask: StateFlow<CarAsk?> = asking

    fun hush() { words.value = "" }
    fun dismiss() { asking.value = null }

    fun toggle(context: Context, pick: CarPick) {
        if (CarKeeper.state.value.byKey[pick.key] != null) askDrop(pick.key, pick.title) else add(context, pick)
    }

    /** [anyway]：已经说过放不下，用户要先存放得下的。 */
    fun add(context: Context, pick: CarPick, anyway: Boolean = false) = work(pick.key, "没存上，稍后再试") {
        asking.value = null
        if (pick.item != null && CarNet.offline.value) { words.value = "现在没网，连上后再勾"; return@work }
        if (!anyway) {
            val songs = pick.song?.let(::listOf) ?: pick.item?.let { read(it) }
            if (songs != null) {
                if (songs.none { it.id > 0 }) { words.value = "「${pick.title}」里没有能存的歌，在线歌不存"; return@work }
                lack(context, pick, songs)?.let { asking.value = it; return@work }
            }
        }
        val skipped = if (pick.item != null) CarKeeper.select(context, pick.item) else CarKeeper.select(context, checkNotNull(pick.song))
        withTimeoutOrNull(3_000) { CarKeeper.list(pick.key).first { it != null } }
        words.value = "「${pick.title}」勾上了" + when {
            CarMode.keepPaused.value -> "，存歌暂停着，点「继续」才会存"
            skipped > 0 -> "，其中 $skipped 首在线歌不存"
            CarNet.offline.value -> "，连上后开始存"
            else -> ""
        }
    }

    /** 配对被拒时交给 select 再问一次，由它核对配对并报错。 */
    private suspend fun read(item: Collection): List<NasTrack>? {
        val nas = checkNotNull(NasPlayback.connection)
        return try { runInterruptible(Dispatchers.IO) { nas.listeningQueue(item).tracks } }
        catch (e: TvHttpError) { if (e.status == 401) null else throw e }
    }

    private suspend fun lack(context: Context, pick: CarPick, songs: List<NasTrack>): CarAsk.NoRoom? {
        val now = CarKeeper.state.value
        val fresh = withContext(Dispatchers.Default) { songs.filter { it.id > 0 && it.id !in now.songs } }
        if (fresh.isEmpty()) return null
        val need = CarKeeper.estimate(context, fresh).bytes
        val queued = (now.estimatedBytes - now.bytes).coerceAtLeast(0)
        // 听过自动存的会给特意存的让位
        val spare = (CarStore.used.value - CarKeeper.usage(context).sumOf { it.bytes }).coerceAtLeast(0)
        val room = carRoom(context) + spare
        return if (need + queued <= room) null else CarAsk.NoRoom(pick, need, queued, room)
    }

    fun askDrop(key: KeepKey, title: String) {
        scope.launch {
            val now = CarKeeper.state.value
            asking.value = withContext(Dispatchers.Default) {
                val mine = now.byKey[key]?.list?.ids?.toHashSet() ?: return@withContext null
                val others = HashSet<Long>()
                for (list in now.lists) if (list.list.key != key) others.addAll(list.list.ids)
                val shared = mine.count { it in others }
                CarAsk.Drop(key, title, mine.size - shared, shared, CarMode.keep.value == CarKeep.Off)
            }
        }
    }

    fun drop(key: KeepKey, title: String) = work(key, "没取消成，稍后再试") {
        asking.value = null
        CarKeeper.unselect(key)
        withTimeoutOrNull(3_000) { CarKeeper.list(key).first { it == null } }
        words.value = "「$title」已取消"
    }

    /** 设置里删歌、换音质这类要一会儿的事，离开页面也做完。同时只做一件，做完说一句。 */
    val CHORE = KeepKey("chore", "")
    fun chore(failed: String, act: suspend () -> String) = work(CHORE, failed) { words.value = act() }

    private fun work(key: KeepKey, failed: String, act: suspend () -> Unit) {
        if (key in working.value) return
        working.update { it + key }
        words.value = ""
        scope.launch {
            try { act() } catch (e: CancellationException) { throw e }
            catch (e: IllegalStateException) { words.value = if (CarLibrary.trusted) failed else "车机的存储打不开，$failed" }
            catch (e: Exception) { words.value = e.tvMessage(failed) }
            finally { working.update { it - key } }
        }
    }

    fun act(context: Context, act: KeepAct) {
        when (act) {
            KeepAct.Pause, KeepAct.NotNow -> CarKeeper.pause(context)
            // 系统叫停过的，用户在眼前点继续才重新申请
            KeepAct.Resume -> { CarKeepService.opened(); CarKeeper.resume(context) }
            KeepAct.Again -> CarKeeper.changed()
            KeepAct.Once -> CarKeeper.confirmHotspot(context)
            KeepAct.Always -> CarKeeper.allowMetered(context, true)
            KeepAct.Retry -> retry(null)
            KeepAct.Which, KeepAct.Clean, KeepAct.Songs -> Unit
        }
    }

    fun retry(track: Long?) {
        scope.launch {
            try { CarKeeper.retry(track); words.value = if (track == null) "正在重试" else "正在重试这首" }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { words.value = "没能重试，稍后再试" }
        }
    }
}

// ——— 给页面收集的几样，都在后台算 ———

internal data class CarFault(val song: NasTrack, val reason: String)

/** 只有勾选变了才变，存歌的进度不会触发它。 */
internal val keptLists: Flow<List<KeptList>> =
    CarKeeper.state.map { now -> now.lists.map { it.list } }.distinctUntilChanged().flowOn(Dispatchers.Default)

internal val keepFaults: Flow<KeepFaults> =
    CarKeeper.state.map { if (it.failed == 0) KeepFaults() else faultsOf(it.songs.values) }.distinctUntilChanged().flowOn(Dispatchers.Default)

internal val faultySongs: Flow<List<CarFault>> = CarKeeper.state.map { now ->
    now.songs.values.mapNotNull { task -> faultOf(task)?.let { CarFault(task.song, it) } }.sortedBy { it.reason }
}.distinctUntilChanged().flowOn(Dispatchers.Default)

/** 能放的歌。[heard] 是听过自动存下的，[alone] 是单独勾的单曲。 */
internal data class CarSongShelf(val all: List<NasTrack>, val heard: List<NasTrack>, val alone: List<NasTrack>, val auto: Set<Long>)

internal fun carShelf(playable: List<NasTrack>, kept: Set<Long>, lists: List<KeptList>): CarSongShelf {
    val single = lists.filter { it.key.type == "song" }.flatMapTo(HashSet()) { it.ids }
    val heard = playable.filter { it.id !in kept }
    return CarSongShelf(playable, heard, playable.filter { it.id in single }, heard.mapTo(HashSet()) { it.id })
}

/** 正在存时每秒都有新歌，几千首的列表三秒换一次就够。 */
internal fun <T> Flow<T>.unhurried(): Flow<T> = conflate().transform { emit(it); delay(3_000) }

internal val carSongShelf: Flow<CarSongShelf> = combine(
    CarStore.songs, CarKeeper.state.map { it.songs.keys }.distinctUntilChanged(), keptLists,
) { copies, kept, lists -> carShelf(copies.map { it.song }, kept, lists) }.unhurried().flowOn(Dispatchers.Default)

/** 一张列表里能放的歌，顺序和续播位置照旧。 */
internal fun carQueue(key: KeepKey): Flow<ListeningQueue?> =
    CarKeeper.list(key).map { CarKeeper.state.value.queue(key) }.unhurried().flowOn(Dispatchers.Default)
