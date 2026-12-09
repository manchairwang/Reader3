package io.legado.app.help.source

import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全库栏目体检。
 *
 * 为什么要有它: 徽章/排序按钮/死栏目隐藏都依赖"这个栏目第一页到底有没有书、
 * 有哪些字段"。靠用户一个个点进去试等于没有流程, 规则又不可信(规则里写着
 * kind 不代表列表真有评分)。所以由 App 自己在后台把每个栏目抓一遍, 结果落
 * 到 ExploreSortHelp 的缓存里, 徽章从此等于事实。
 *
 * 判空很保守: 抓取异常/超时不算空, 只有正常返回且零本才算死栏目。
 */
object ExploreAudit {

    data class Progress(
        val done: Int,
        val total: Int,
        val dead: Int,
        val failed: Int,
        val current: String,
    )

    /** 跑在应用级作用域: 关掉进度框、切到别的页面都不影响, 只有杀进程才停 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 并发数。每个 worker 都是"抓完一个立刻取下一个"的滑动窗口, 没有分块等待,
     * 慢站点只会占住自己那个 worker, 不会拖住整批。
     */
    private const val WORKERS = 16

    val progress = MutableStateFlow<Progress?>(null)

    /** 跑完的结果。界面提示过之后置空; 放后台跑完, 回来照样能看到弹窗 */
    val finish = MutableStateFlow<Progress?>(null)

    @Volatile
    var running = false
        private set

    @Volatile
    var cancelled = false
        private set

    fun cancel() {
        cancelled = true
    }

    /**
     * @param onlySourceUrl 非空时只体检这个站点(栏目页菜单用), 空则全库
     */
    fun run(onlySourceUrl: String? = null) {
        if (running) return
        running = true
        cancelled = false
        progress.value = null
        finish.value = null
        scope.launch { runInner(onlySourceUrl) }
    }

    private suspend fun runInner(onlySourceUrl: String?) {
        //体检期间禁用源验证弹窗: 禁漫天堂等源的 JS 会 startBrowserAwait 拉起验证页,
        //体检批量跑时前台全被验证页占满(实测)。体检结果不需要验证, 跳过即可
        SourceVerificationHelp.suspendForAudit = true
        val done = AtomicInteger()
        val dead = AtomicInteger()
        val failed = AtomicInteger()
        try {
            val sources: List<BookSource> = if (onlySourceUrl != null) {
                listOfNotNull(appDb.bookSourceDao.getBookSource(onlySourceUrl))
            } else {
                appDb.bookSourceDao.all
            }
            //只测"还没结论"的栏目: 已实测(observed()!=null, 空串=有书但无排序维度)或已确认死的跳过
            val jobs = ArrayList<Pair<BookSource, List<Pair<Int, ExploreKind>>>>()
            //全部栏目(含已测的), 收尾时用它把 url 缓存里的维度回写成 标题#序号 表
            val allJobs = ArrayList<Pair<BookSource, List<Pair<Int, ExploreKind>>>>()
            sources.forEach { source ->
                val all = runCatching { source.exploreKinds() }.getOrDefault(emptyList())
                allJobs.add(source to all.mapIndexed { i, k -> i to k })
                //带上原始序号: 过滤会重排下标, 而导出键是 标题#原始序号
                val kinds = all.withIndex().filter { (index, kind) ->
                    val url = kind.url ?: return@filter false
                    if (ExploreSortHelp.isDead(url)) return@filter false
                    //书源文件里已经标死的栏目, 不必再抓
                    if (ExploreSortHelp.importedDead(
                            source, ExploreSortHelp.kindKey(kind.title, index)
                        )
                    ) return@filter false
                    val chars = ExploreSortHelp.observed(url)
                        //没测过 -> 要测
                        ?: return@filter true
                    //测过且有维度, 或抓到书但没有排序维度(嫌疑 0) -> 不用再测
                    if (chars.isNotEmpty()) return@filter false
                    ExploreSortHelp.suspectCount(url) > 0
                }.map { it.index to it.value }
                if (kinds.isNotEmpty()) jobs.add(source to kinds)
            }
            val total = jobs.sumOf { it.second.size }
            if (total == 0) {
                progress.value = Progress(0, 0, 0, 0, "没有需要体检的栏目")
                finish.value = progress.value
                return
            }
            //按栏目序号轮转入队: 相邻任务落在不同站点, 避免 16 个请求砸同一个域名
            val queue = Channel<Triple<BookSource, ExploreKind, Int>>(Channel.UNLIMITED)
            val maxKinds = jobs.maxOf { it.second.size }
            for (i in 0 until maxKinds) {
                jobs.forEach { (source, kinds) ->
                    kinds.getOrNull(i)?.let { (idx, kind) ->
                        queue.trySend(Triple(source, kind, idx))
                    }
                }
            }
            queue.close()
            progress.value = Progress(0, total, 0, 0, "开始")

            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "explore-audit").apply { isDaemon = true }
            }
            val workers = (1..WORKERS).map {
                scope.launch {
                    for ((source, kind, index) in queue) {
                        if (cancelled) break
                        val url = kind.url ?: continue
                        //在独立线程里跑: withTimeout 取消不了阻塞中的 JS/HTTP, 会永久占住 worker
                        val books = runCatching {
                            pool.submit<Any?> {
                                runBlocking { WebBook.exploreBookAwait(source, url, 1) }
                            }.get(20, TimeUnit.SECONDS) as? List<io.legado.app.data.entities.SearchBook>
                        }.getOrNull()
                        if (books == null) {
                            failed.incrementAndGet()
                        } else {
                            val dims = ExploreSortHelp.dimsOf(books)
                            ExploreSortHelp.recordObserved(source.bookSourceUrl, url, dims)
                            //按标题也记一份: @js 书源的栏目 url 不可移植, 标题才是导出用的键
                            ExploreSortHelp.recordKindTitle(
                                source.bookSourceUrl, kind.title, index,
                                if (books.isEmpty()) ExploreSortHelp.DEAD_MARK else dims
                            )
                            //新源首批书名样本: 用来算与热门榜单的命中率
                            ExploreSortHelp.recordSamples(
                                source.bookSourceUrl, books.mapNotNull { it.name }
                            )
                            ExploreSortHelp.recordKindResult(
                                source.bookSourceUrl, url, books.isNotEmpty()
                            )
                            if (books.isEmpty()) dead.incrementAndGet()
                        }
                        progress.value = Progress(
                            done.incrementAndGet(), total, dead.get(), failed.get(),
                            source.bookSourceName
                        )
                    }
                }
            }
            //看门狗: 卡住的请求(JS 引擎/长连接)会永久占住 worker, 90 秒没有进展就收尾, 免得静默卡死
            val watchdog = scope.launch {
                var last = -1
                var idle = 0
                while (isActive) {
                    delay(5_000L)
                    val now = done.get()
                    idle = if (now == last) idle + 1 else 0
                    last = now
                    if (idle >= 18) {
                        cancelled = true
                        queue.close()
                        val p = Progress(now, total, dead.get(), failed.get(), "已停止(超时收尾)")
                        progress.value = p
                        finish.value = p
                        running = false
                        return@launch
                    }
                }
            }
            try {
                workers.forEach { it.join() }
            } finally {
                watchdog.cancel()
                pool.shutdownNow()
                //用已测结果重建 标题#序号 表: 旧版本写过错位数据, 这里一次性覆盖修正
                runCatching {
                    allJobs.forEach { (src, kinds) ->
                        kinds.forEach { (idx, kind) ->
                            val url = kind.url ?: return@forEach
                            val chars = ExploreSortHelp.observed(url) ?: return@forEach
                            //空栏目且已确认死 -> 打 - 标记, 让别的设备导入后直接隐藏
                            val val2 = if (chars.isEmpty() && ExploreSortHelp.isDead(url)) "-" else chars
                            ExploreSortHelp.recordKindTitle(src.bookSourceUrl, kind.title, idx, val2)
                        }
                    }
                }
                //自愈: 体检结论回写发现开关。原"一键测速"会把慢站的 enabledExplore 关掉
                //且没有恢复路径(发现页从此消失), 这里只做"实测有书就点亮", 绝不主动关
                runCatching { healExploreEnabled(allJobs) }
            }
            val p = Progress(
                done.get(), total, dead.get(), failed.get(),
                if (cancelled) "已停止" else "完成"
            )
            progress.value = p
            finish.value = p
        } finally {
            running = false
            SourceVerificationHelp.suspendForAudit = false
        }
    }

    /**
     * 体检结论自愈发现开关: 只要有栏目实测返回过书, 就把 enabledExplore 点亮。
     * 只向上不向下 —— 测速误关的源靠这里恢复, 而"关"仍由用户手动决定。
     * 判据用 observed(kind.url)(url 键), 老数据只有标题键也能用 isDead 排除。
     */
    private suspend fun healExploreEnabled(
        allJobs: List<Pair<BookSource, List<Pair<Int, ExploreKind>>>>
    ) {
        val toEnable = ArrayList<BookSource>()
        allJobs.forEach { (src, kinds) ->
            if (src.enabledExplore) return@forEach
            val alive = kinds.any { (_, kind) ->
                val url = kind.url ?: return@any false
                val chars = ExploreSortHelp.observed(url) ?: return@any false
                chars.isNotEmpty() || !ExploreSortHelp.isDead(url)
            }
            if (alive) toEnable.add(src)
        }
        if (toEnable.isEmpty()) return
        toEnable.forEach { it.enabledExplore = true }
        appDb.bookSourceDao.update(*toEnable.toTypedArray())
    }
}