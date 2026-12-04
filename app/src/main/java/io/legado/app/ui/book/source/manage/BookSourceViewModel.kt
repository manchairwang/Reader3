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
     * 加速: 2200+ 源不能一个一个来——
     * 1. 高并发窗口(64路, 挂起IO不占线程)分批跑, 每批全完成立即下一批
     * 2. 超时砍到 5s(死站5秒足够判定), 全程 callTimeout 兜底
     * 3. 连接失败(DNS/SSL/拒绝)立即判死, 不重试
     * 4. OkHttp 自带连接池复用: 同域名多源只握手一次(很多镜像站同 host)
     */
    fun checkSpeedAndCleanup(
        onProgress: (checked: Int, total: Int) -> Unit,
        onResult: (ok: Int, disabled: Int, deleted: Int) -> Unit
    ) {
        execute {
            val sources = appDb.bookSourceDao.all
            val total = sources.size
            val checkedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val results = java.util.Collections.synchronizedList(ArrayList<Pair<BookSource, Long?>>())

            //高并发分批: 64 路/批(挂起IO型, 不受 IO 线程池 64 线程限制, OkHttp 异步调度)
            val window = 64
            var i = 0
            while (i < sources.size) {
                val batch = sources.subList(i, minOf(i + window, sources.size))
                val jobs = batch.map { source ->
                    async(Dispatchers.IO) {
                        val ms = measureSourceMs(source.bookSourceUrl)
                        results.add(source to ms)
                        onProgress(checkedCount.incrementAndGet(), total)
                        ms
                    }
                }
                //批内全完成才放下一批(失败立即返回, 不会拖整批)
                jobs.forEach { runCatching { it.await() } }
                i += window
            }

            val done = results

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

    /** 实测连接毫秒, 不可用返回 null。
     * 超时 5s: 死站 5 秒足够判定; 成功站几乎都在 3s 内。
     * HEAD 失败再试一次 GET(部分站 HEAD 405)。 */
    private suspend fun measureSourceMs(url: String): Long? {
        if (!url.isAbsUrl()) return null
        return try {
            withTimeout(5000L) {
                var start = System.currentTimeMillis()
                val okHead = speedCheckClient.newCall(
                    Request.Builder().url(url).head().build()
                ).execute().use { it.isSuccessful }
                if (okHead) return@withTimeout System.currentTimeMillis() - start
                //HEAD 被拒(405/501)的站用 GET 再试
                start = System.currentTimeMillis()
                val okGet = speedCheckClient.newCall(
                    Request.Builder().url(url).get().build()
                ).execute().use { it.isSuccessful }
                if (okGet) System.currentTimeMillis() - start else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private val speedCheckClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .connectionPool(okhttp3.ConnectionPool(64, 30, TimeUnit.SECONDS))
            .retryOnConnectionFailure(false)
            .build()
    }

}