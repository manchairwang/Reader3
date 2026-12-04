package io.legado.app.ui.book.source.manage

import android.app.Application
import android.text.TextUtils
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.toBookSource
import io.legado.app.help.source.SourceHelp
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.cnCompare
import io.legado.app.utils.outputStream
import io.legado.app.utils.splitNotBlank
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.writeToOutputStream
import splitties.init.appCtx
import io.legado.app.help.CacheManager
import io.legado.app.utils.isAbsUrl
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.io.File

/**
 * 书源管理数据修改
 * 修改数据要copy,直接修改会导致界面不刷新
 */
class BookSourceViewModel(application: Application) : BaseViewModel(application) {

    fun topSource(vararg sources: BookSourcePart) {
        execute {
            sources.sortBy { it.customOrder }
            val minOrder = appDb.bookSourceDao.minOrder - 1
            val array = sources.mapIndexed { index, it ->
                it.copy(customOrder = minOrder - index)
            }
            appDb.bookSourceDao.upOrder(array)
        }
    }

    fun bottomSource(vararg sources: BookSourcePart) {
        execute {
            sources.sortBy { it.customOrder }
            val maxOrder = appDb.bookSourceDao.maxOrder + 1
            val array = sources.mapIndexed { index, it ->
                it.copy(customOrder = maxOrder + index)
            }
            appDb.bookSourceDao.upOrder(array)
        }
    }

    fun del(sources: List<BookSourcePart>) {
        execute {
            SourceHelp.deleteBookSourceParts(sources)
        }
    }

    fun update(vararg bookSource: BookSource) {
        execute { appDb.bookSourceDao.update(*bookSource) }
    }

    fun upOrder(items: List<BookSourcePart>) {
        if (items.isEmpty()) return
        execute {
            appDb.bookSourceDao.upOrder(items)
        }
    }

    fun enable(enable: Boolean, items: List<BookSourcePart>) {
        execute {
            appDb.bookSourceDao.enable(enable, items)
        }
    }

    fun enableSelection(sources: List<BookSourcePart>) {
        execute {
            appDb.bookSourceDao.enable(true, sources)
        }
    }

    fun disableSelection(sources: List<BookSourcePart>) {
        execute {
            appDb.bookSourceDao.enable(false, sources)
        }
    }

    fun enableExplore(enable: Boolean, items: List<BookSourcePart>) {
        execute {
            appDb.bookSourceDao.enableExplore(enable, items)
        }
    }

    fun enableSelectExplore(sources: List<BookSourcePart>) {
        execute {
            appDb.bookSourceDao.enableExplore(true, sources)
        }
    }

    fun disableSelectExplore(sources: List<BookSourcePart>) {
        execute {
            appDb.bookSourceDao.enableExplore(false, sources)
        }
    }

    fun selectionAddToGroups(sources: List<BookSourcePart>, groups: String) {
        execute {
            val array = sources.map {
                it.copy().apply {
                    addGroup(groups)
                }
            }
            appDb.bookSourceDao.upGroup(array)
        }
    }

    fun selectionRemoveFromGroups(sources: List<BookSourcePart>, groups: String) {
        execute {
            val array = sources.map {
                it.copy().apply {
                    removeGroup(groups)
                }
            }
            appDb.bookSourceDao.upGroup(array)
        }
    }

    private fun saveToFile(sources: List<BookSource>, success: (file: File) -> Unit) {
        execute {
            val path = "${context.filesDir}/shareBookSource.json"
            FileUtils.delete(path)
            val file = FileUtils.createFileWithReplace(path)
            file.outputStream().buffered().use {
                GSON.writeToOutputStream(it, sources)
            }
            file
        }.onSuccess {
            success.invoke(it)
        }.onError {
            context.toastOnUi(it.stackTraceStr)
        }
    }

    fun saveToFile(
        adapter: BookSourceAdapter,
        searchKey: String?,
        sortAscending: Boolean,
        sort: BookSourceSort,
        success: (file: File) -> Unit
    ) {
        execute {
            val selection = adapter.selection
            val selectedRate = selection.size.toFloat() / adapter.itemCount.toFloat()
            val sources = if (selectedRate == 1f) {
                getBookSources(searchKey, sortAscending, sort)
            } else if (selectedRate < 0.3) {
                selection.toBookSource()
            } else {
                val keys = selection.map { it.bookSourceUrl }.toHashSet()
                val bookSources = getBookSources(searchKey, sortAscending, sort)
                bookSources.filter {
                    keys.contains(it.bookSourceUrl)
                }
            }
            saveToFile(sources, success)
        }
    }

    private fun getBookSources(
        searchKey: String?,
        sortAscending: Boolean,
        sort: BookSourceSort
    ): List<BookSource> {
        return when {
            searchKey.isNullOrEmpty() -> {
                appDb.bookSourceDao.all
            }

            searchKey == appCtx.getString(R.string.enabled) -> {
                appDb.bookSourceDao.allEnabled
            }

            searchKey == appCtx.getString(R.string.disabled) -> {
                appDb.bookSourceDao.allDisabled
            }

            searchKey == appCtx.getString(R.string.need_login) -> {
                appDb.bookSourceDao.allLogin
            }

            searchKey == appCtx.getString(R.string.no_group) -> {
                appDb.bookSourceDao.allNoGroup
            }

            searchKey == appCtx.getString(R.string.enabled_explore) -> {
                appDb.bookSourceDao.allEnabledExplore
            }

            searchKey == appCtx.getString(R.string.disabled_explore) -> {
                appDb.bookSourceDao.allDisabledExplore
            }

            searchKey.startsWith("group:") -> {
                val key = searchKey.substringAfter("group:")
                appDb.bookSourceDao.groupSearch(key)
            }

            else -> {
                appDb.bookSourceDao.search(searchKey)
            }
        }.let { data ->
            if (sortAscending) when (sort) {
                BookSourceSort.Weight -> data.sortedBy { it.weight }
                BookSourceSort.Name -> data.sortedWith { o1, o2 ->
                    o1.bookSourceName.cnCompare(o2.bookSourceName)
                }

                BookSourceSort.Url -> data.sortedBy { it.bookSourceUrl }
                BookSourceSort.Update -> data.sortedByDescending { it.lastUpdateTime }
                BookSourceSort.Respond -> data.sortedBy { it.respondTime }
                BookSourceSort.Enable -> data.sortedWith { o1, o2 ->
                    var sortNum = -o1.enabled.compareTo(o2.enabled)
                    if (sortNum == 0) {
                        sortNum = o1.bookSourceName.cnCompare(o2.bookSourceName)
                    }
                    sortNum
                }

                else -> data
            }
            else when (sort) {
                BookSourceSort.Weight -> data.sortedByDescending { it.weight }
                BookSourceSort.Name -> data.sortedWith { o1, o2 ->
                    o2.bookSourceName.cnCompare(o1.bookSourceName)
                }

                BookSourceSort.Url -> data.sortedByDescending { it.bookSourceUrl }
                BookSourceSort.Update -> data.sortedBy { it.lastUpdateTime }
                BookSourceSort.Respond -> data.sortedByDescending { it.respondTime }
                BookSourceSort.Enable -> data.sortedWith { o1, o2 ->
                    var sortNum = o1.enabled.compareTo(o2.enabled)
                    if (sortNum == 0) {
                        sortNum = o1.bookSourceName.cnCompare(o2.bookSourceName)
                    }
                    sortNum
                }

                else -> data.reversed()
            }
        }
    }

    fun addGroup(group: String) {
        execute {
            val sources = appDb.bookSourceDao.noGroup
            sources.forEach { source ->
                source.bookSourceGroup = group
            }
            appDb.bookSourceDao.update(*sources.toTypedArray())
        }
    }

    fun upGroup(oldGroup: String, newGroup: String?) {
        execute {
            val sources = appDb.bookSourceDao.getByGroup(oldGroup)
            sources.forEach { source ->
                source.bookSourceGroup?.splitNotBlank(",")?.toHashSet()?.let {
                    it.remove(oldGroup)
                    if (!newGroup.isNullOrEmpty())
                        it.add(newGroup)
                    source.bookSourceGroup = TextUtils.join(",", it)
                }
            }
            appDb.bookSourceDao.update(*sources.toTypedArray())
        }
    }

    fun delGroup(group: String) {
        execute {
            execute {
                val sources = appDb.bookSourceDao.getByGroup(group)
                sources.forEach { source ->
                    source.removeGroup(group)
                }
                appDb.bookSourceDao.update(*sources.toTypedArray())
            }
        }
    }

    /**
     * 一键测速: 测所有源(含禁用)的连接速度。
     * 可用 -> 启用并记录 respondTime; 不可用 -> 禁用并累计连续失败次数, 连续10次失败删除。
     * 完成后按响应速度排序(customOrder 重排, 界面手动排序即按速度从快到慢)。
     * 并发自适应: 从 8 起步, 每 500ms 评估一次硬件负载(CPU 使用率+IO 排队),
     * 负载低(平均CPU<60%)按 1.3 倍增速提并发, 负载高(>80%)立即降 20%, 动态收敛。
     */
    fun checkSpeedAndCleanup(
        onProgress: (checked: Int, total: Int) -> Unit,
        onResult: (ok: Int, disabled: Int, deleted: Int) -> Unit
    ) {
        execute {
            val sources = appDb.bookSourceDao.all
            val total = sources.size
            //动态并发闸: mutable permits, 每轮负载评估后调整
            val permits = java.util.concurrent.atomic.AtomicInteger(8)
            val sem = Semaphore(8, 1)
            val checkedCount = java.util.concurrent.atomic.AtomicInteger(0)

            val deferreds = sources.map { source ->
                async(Dispatchers.IO) {
                    var ms: Long? = null
                    while (true) {
                        try {
                            sem.acquire()
                        } catch (e: InterruptedException) {
                            return@async null
                        }
                        try {
                            ms = measureSourceMs(source.bookSourceUrl)
                            break
                        } finally {
                            sem.release()
                        }
                    }
                    val c = checkedCount.incrementAndGet()
                    onProgress(c, total)
                    ms
                }
            }

            //负载监控协程: 动态调并发, 全部测完退出
            val cores = Runtime.getRuntime().availableProcessors()
            val monitor = kotlinx.coroutines.MainScope().launch(Dispatchers.Default) {
                var last = 0L
                while (checkedCount.get() < total) {
                    kotlinx.coroutines.delay(500)
                    val cpuLoad = systemCpuLoad()
                    val cur = permits.get()
                    val next = when {
                        //负载低: 1.3x 增长, 封顶 8×cores(网络IO型任务, 上限高于cores)
                        cpuLoad < 0.60 -> (cur * 1.3).toInt().coerceAtMost(8 * cores)
                        //负载高: 立即降 20%
                        cpuLoad > 0.80 -> (cur * 0.8).toInt().coerceAtLeast(4)
                        else -> cur
                    }
                    if (next != cur) {
                        val delta = next - cur
                        permits.set(next)
                        if (delta > 0) repeat(delta) { sem.release() }
                        else repeat(-delta) { sem.tryAcquire() }
                        //日志记录调整(toast 会刷屏, 只进 logcat)
                        if (next.toLong() != last) {
                            android.util.Log.d("BookSourceVM", "测速并发: $cur → $next (CPU ${(cpuLoad * 100).toInt()}%)")
                            last = next.toLong()
                        }
                    }
                }
            }

            val done = ArrayList<Pair<BookSource, Long?>>()
            for ((deferred, source) in deferreds.zip(sources)) {
                val ms = try { deferred.await() } catch (e: Exception) { null }
                done.add(source to ms)
            }
            monitor.cancel()

            var okCount = 0
            var disabledCount = 0
            var deletedCount = 0
            val toUpdate = arrayListOf<BookSource>()
            val toDelete = arrayListOf<BookSource>()
            for ((source, ms) in done) {
                if (ms != null) {
                    okCount++
                    source.enabled = true
                    source.respondTime = ms
                    toUpdate.add(source)
                } else {
                    val failKey = "sourceFailCount_${source.bookSourceUrl}"
                    val failCount = (CacheManager.getInt(failKey) ?: 0) + 1
                    if (failCount >= 10) {
                        CacheManager.delete(failKey)
                        toDelete.add(source)
                        deletedCount++
                    } else {
                        CacheManager.put(failKey, failCount)
                        disabledCount++
                        source.enabled = false
                        toUpdate.add(source)
                    }
                }
            }
            if (toUpdate.isNotEmpty()) {
                appDb.bookSourceDao.update(*toUpdate.toTypedArray())
            }
            if (toDelete.isNotEmpty()) {
                toDelete.forEach { appDb.bookSourceDao.delete(it.bookSourceUrl) }
            }
            // 重排 customOrder: 可用在前按响应时间升序(快→慢), 不可用在后
            val enabledSorted = toUpdate.filter { it.enabled }.sortedBy { it.respondTime }
            val disabledList = toUpdate.filter { !it.enabled }
            val base = appDb.bookSourceDao.minOrder
            val orders = (enabledSorted + disabledList).mapIndexed { index, bs ->
                BookSourcePart(
                    bookSourceUrl = bs.bookSourceUrl,
                    bookSourceName = bs.bookSourceName,
                    bookSourceGroup = bs.bookSourceGroup,
                    customOrder = base + index,
                    enabled = bs.enabled,
                    respondTime = bs.respondTime
                )
            }
            appDb.bookSourceDao.upOrder(orders)
            Triple(okCount, disabledCount, deletedCount)
        }.onSuccess { (ok, disabled, deleted) ->
            onResult(ok, disabled, deleted)
        }
    }

    /** 系统 CPU 使用率(0~1): /proc/stat 前后采样差值; 读取失败返回 0(不影响增并发) */
    private fun systemCpuLoad(): Double {
        return try {
            val read = { f: java.io.File ->
                f.readText().split("\n")[0].trim().split(Regex("\\s+"))
                    .mapNotNull { it.toLongOrNull() }
            }
            val stat = java.io.File("/proc/stat")
            val a = read(stat)
            Thread.sleep(100)
            val b = read(stat)
            val idleA = a.getOrElse(4, { 0L }) + a.getOrElse(5, { 0L })
            val idleB = b.getOrElse(4, { 0L }) + b.getOrElse(5, { 0L })
            val totalA = a.sum()
            val totalB = b.sum()
            val dTotal = (totalB - totalA).toDouble()
            val dIdle = (idleB - idleA).toDouble()
            if (dTotal <= 0) 0.0 else (1.0 - dIdle / dTotal).coerceIn(0.0, 1.0)
        } catch (e: Exception) {
            0.0
        }
    }

    /** 实测连接毫秒, 不可用返回 null */
    private suspend fun measureSourceMs(url: String): Long? {
        if (!url.isAbsUrl()) return null
        return try {
            withTimeout(15000L) {
                val request = Request.Builder()
                    .url(url)
                    .head()
                    .build()
                val start = System.currentTimeMillis()
                val ok = speedCheckClient.newCall(request).execute().use { it.isSuccessful }
                if (ok) System.currentTimeMillis() - start else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private val speedCheckClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

}