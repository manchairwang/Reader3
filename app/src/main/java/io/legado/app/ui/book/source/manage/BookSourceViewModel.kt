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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
            //质量分/源评分不在书源表里, 导出时附带进 JSON(respondTime 等字段本身已在实体中)
            sources.forEach { s ->
                io.legado.app.help.config.SourceConfig.qualityScore(s.bookSourceUrl)
                    .takeIf { it != 0 }?.let { s.qualityScore = it }
                io.legado.app.help.config.SourceConfig.getSourceScore(s.bookSourceUrl)
                    .takeIf { it != 0 }?.let { s.sourceScore = it }
            }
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
     * 加速: 2000+ 源——
     * 0. 先去重: 同 bookSourceUrl 只保留 customOrder 最小的一个, 其余删除(重复源是测速浪费的大头)
     * 1. 200 路滑窗(挂起IO型, 不占线程; 失败立即回填槽位, 不等整批)
     * 2. URL 去重缓存: 同 URL 并发合并成一次请求, 结果共享
     * 3. 超时 5s(死站5秒足够判定), 全程 callTimeout 兜底, 连接失败不重试
     * 4. OkHttp 连接池: 同域名复用连接, 另加单 host 并发限 4 防目标站限流
     */
    data class SpeedCheckResult(
        val okCount: Int,
        val disabledCount: Int,
        val failCandidates: List<Pair<BookSource, Int>>
    )

    fun checkSpeedAndCleanup(
        onProgress: (checked: Int, total: Int) -> Unit,
        onResult: (ok: Int, disabled: Int, failCandidates: List<Pair<BookSource, Int>>) -> Unit
    ) {
        execute {
            //清上一轮测速的去重缓存: 不清则第二次测速全命中旧结果, 拿不到真实状态
            speedCache.clear()
            val sources = appDb.bookSourceDao.all
            //去重: 同 URL 只留 customOrder 最小的, 其余删掉(重复源是测速浪费的大头)
            val dupGroup = sources.groupBy { it.bookSourceUrl }.filterValues { it.size > 1 }
            val dupes = dupGroup.values.flatMap { group ->
                val keep = group.minByOrNull { it.customOrder }!!
                group.filter { it !== keep }
            }
            if (dupes.isNotEmpty()) {
                appDb.bookSourceDao.delete(*dupes.toTypedArray())
            }
            //按引用过滤掉被删的(同 URL 的 keep 留下)
            val sources2 = sources.filter { it !in dupes }
            val total = sources2.size
            val checkedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val results = java.util.Collections.synchronizedList(ArrayList<Pair<BookSource, Long?>>())

            //滑窗 200 路: 失败/超时立即回填槽位放下一个, 不等整批最慢的 5s 站
            val window = 200
            var i = 0
            val jobs = ArrayList<Deferred<Unit>>()
            //全局兜底: 单个站最多 6s(await 超时), 整轮最多等 window*6s, 防任何意外死锁
            withTimeoutOrNull(60_000L * sources2.size / window + 30_000L) {
                while (i < sources2.size || jobs.isNotEmpty()) {
                    while (jobs.size < window && i < sources2.size) {
                        val source = sources2[i++]
                        jobs.add(async(Dispatchers.IO) {
                            val ms = measureSourceMsDedup(source.bookSourceUrl)
                            //主站测速结果不再碰发现开关: 测速只测主站首页(6s 超时),
                            //而发现页是另一条 URL、另一套规则, 慢站/镜像站的发现页常常反而可用。
                            //原逻辑"主站死→关发现"实测会把 467/648 个有发现页的源一次性关掉,
                            //而且没有恢复路径(发现页从此消失)。发现可用性只由栏目体检结论决定
                            if (ms != null) {
                                checkExploreUrl(source.exploreUrl)?.let { source.enabledExplore = it }
                            }
                            results.add(source to ms)
                            onProgress(checkedCount.incrementAndGet(), total)
                        })
                    }
                    //等任意一个完成后立刻回填槽位
                    select<Unit> {
                        jobs.forEach { job -> job.onJoin { } }
                    }
                    jobs.removeAll { it.isCompleted }
                }
            }
            //兜底超时后强制收尾: 等所有未完成 job(最多再 6s), 然后取消
            jobs.forEach { runCatching { withTimeoutOrNull(6000L) { it.await() } } }
            jobs.forEach { it.cancel() }

            val done = results

            var okCount = 0
            var disabledCount = 0
            val toUpdate = arrayListOf<BookSource>()
            //连续失败≥3 次的源, 收集起来让 UI 弹窗询问是否批量删除(不自动删)
            val failCandidates = arrayListOf<Pair<BookSource, Int>>()
            for ((source, ms) in done) {
                if (ms != null) {
                    okCount++
                    source.enabled = true
                    source.respondTime = ms
                    CacheManager.delete("sourceFailCount_${source.bookSourceUrl}")
                    toUpdate.add(source)
                } else {
                    val failKey = "sourceFailCount_${source.bookSourceUrl}"
                    val failCount = (CacheManager.getInt(failKey) ?: 0) + 1
                    CacheManager.put(failKey, failCount)
                    disabledCount++
                    source.enabled = false
                    toUpdate.add(source)
                    if (failCount >= 3) {
                        failCandidates.add(source to failCount)
                    }
                }
            }
            if (toUpdate.isNotEmpty()) {
                appDb.bookSourceDao.update(*toUpdate.toTypedArray())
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
            SpeedCheckResult(okCount, disabledCount, failCandidates)
        }.onSuccess { (ok, disabled, fails) ->
            onResult(ok, disabled, fails)
        }
    }

    /** 实测连接毫秒, 不可用返回 null。
     * 超时 5s: 死站 5 秒足够判定; 成功站几乎都在 3s 内。
     * HEAD 失败再试一次 GET(部分站 HEAD 405)。
     * 去重: 同 URL 并发只发一次请求, 后到者共享结果(2000 源大量重复/镜像)。 */
    private val speedCache = java.util.concurrent.ConcurrentHashMap<String, Deferred<Long?>>()
    private suspend fun measureSourceMsDedup(url: String): Long? {
        while (true) {
            val existing = speedCache[url]
            if (existing != null) {
                //await 加超时: 防止共享的 deferred 卡在 OkHttp 内部无超时阶段(DNS 阻塞等)
                return runCatching {
                    withTimeout(6000L) { existing.await() }
                }.getOrNull()
            }
            val deferred = CoroutineScope(Dispatchers.IO).async { measureSourceMs(url) }
            if (speedCache.putIfAbsent(url, deferred) == null) {
                return runCatching {
                    withTimeout(6000L) { deferred.await() }
                }.getOrNull()
            }
            //别人先插入了, 取消自己的重复请求, 共享结果
            deferred.cancel()
        }
    }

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

    /** 检测发现页可用性: 提取 exploreUrl 第一个分类的 URL(去 {{}} 占位)测连通。
     * 可用 true(点亮绿点), 不可用 false(关掉)。JS 规则/无法提取/无网络则保持原状返回 null。 */
    private suspend fun checkExploreUrl(exploreUrl: String?): Boolean? {
        if (exploreUrl.isNullOrBlank()) return null
        //JS 规则解析重(需执行脚本), 测速场景跳过, 不动 enabledExplore
        if (exploreUrl.startsWith("<js>", true) || exploreUrl.startsWith("@js:", true)) return null
        //取第一条分类(格式 "标题::url", 多条用 | 或换行分隔)
        val kind = exploreUrl.split("(&&|\n|\\|)".toRegex()).firstOrNull { it.isNotBlank() } ?: return null
        val url = kind.substringAfter("::", "").trim()
        if (!url.isAbsUrl()) return null
        //去 {{page}} 等占位(替换成 1 仍是合法 URL)
        val realUrl = url.replace(Regex("\\{\\{.*?\\}\\}"), "1")
        return measureSourceMsDedup(realUrl) != null
    }

    private val speedCheckClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .connectionPool(okhttp3.ConnectionPool(256, 30, TimeUnit.SECONDS))
            .dispatcher(
                okhttp3.Dispatcher().apply { maxRequests = 256; maxRequestsPerHost = 4 }
            )
            .retryOnConnectionFailure(false)
            .build()
    }

}