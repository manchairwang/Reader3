package io.legado.app.help.source

import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import splitties.init.appCtx
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 热门书命中体检: 拿一份"2026 全网热门 100 本"清单, 逐站搜索, 统计每个站点
 * 能搜到多少本、其中多少本带最新章节。结果落 JSON, 用来给书源排序打分。
 *
 * 为什么放进 App: 搜索要跑书源自己的 JS/规则, 外部脚本只能对静态 URL 猜,
 * 命中率会假到没法用(上次只验 37 源还是 1 命中)。
 *
 * 单站时间预算 90s: 坏站不能在 100 本书上各等 12s, 否则一个站占掉 20 分钟。
 */
object HotHitAudit {

    data class Progress(
        val done: Int,
        val total: Int,
        val hitSources: Int,
        val current: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "hot-hit").apply { isDaemon = true }
    }
    private const val WORKERS = 24
    private const val PER_TITLE_TIMEOUT_MS = 12_000L
    private const val PER_SOURCE_BUDGET_MS = 90_000L

    val progress = MutableStateFlow<Progress?>(null)
    val finish = MutableStateFlow<Progress?>(null)

    var running = false
        private set
    var cancelled = false
        private set

    fun cancel() {
        cancelled = true
    }

    private val dir: File
        get() = (appCtx.getExternalFilesDir(null) ?: appCtx.filesDir).apply { mkdirs() }
    private val titleFile: File get() = File(dir, "hot100.txt")
    private val resultFile: File get() = File(dir, "hothit.json")

    fun run() {
        if (running) return
        running = true
        cancelled = false
        progress.value = null
        finish.value = null
        scope.launch { runInner() }
    }

    private suspend fun runInner() {
        val titles = runCatching {
            titleFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrElse { emptyList() }
        if (titles.isEmpty()) {
            progress.value = Progress(0, 0, 0, "缺少 ${titleFile.absolutePath}")
            finish.value = progress.value
            running = false
            return
        }
        //只测"能连上"的源: 主站都打不开的站, 搜不到书是必然的, 不是排名依据
        val sources = appDb.bookSourceDao.all.filter {
            it.enabled && !it.searchUrl.isNullOrBlank() &&
                it.respondTime in 1..5999
        }
        val done = AtomicInteger()
        val hitSources = AtomicInteger()
        val total = sources.size
        progress.value = Progress(0, total, 0, "开始  ${titles.size} 本书")

        val results = java.util.Collections.synchronizedMap(LinkedHashMap<String, Any>())
        //已测过的源跳过(可中断后续跑): 结果按站落盘
        runCatching { resultFile.readText() }.getOrNull()?.let { txt ->
            runCatching {
                com.google.gson.JsonParser.parseString(txt).asJsonObject.entrySet().forEach {
                    results[it.key] = it.value
                }
            }
        }
        val queue = java.util.concurrent.LinkedBlockingQueue<BookSource>(sources)
        val workers = (1..WORKERS).map {
            scope.launch {
                while (isActive && !cancelled) {
                    val source = queue.poll() ?: break
                    if (results.containsKey(source.bookSourceUrl)) {
                        done.incrementAndGet()
                        continue
                    }
                    val r = probeSource(source, titles)
                    results[source.bookSourceUrl] = r
                    if (r.hits > 0) hitSources.incrementAndGet()
                    val d = done.incrementAndGet()
                    progress.value = Progress(d, total, hitSources.get(), source.bookSourceName)
                    if (d % 20 == 0) save(results)
                }
            }
        }
        workers.forEach { it.join() }
        save(results)
        val p = Progress(
            done.get(), total, hitSources.get(),
            if (cancelled) "已停止" else "完成 ${resultFile.absolutePath}"
        )
        progress.value = p
        finish.value = p
        running = false
    }

    private fun save(results: Map<String, Any>) {
        runCatching {
            val obj = com.google.gson.JsonObject()
            results.forEach { (k, v) ->
                obj.add(k, com.google.gson.Gson().toJsonTree(v))
            }
            resultFile.writeText(obj.toString())
        }
    }

    private data class Result(
        val name: String, val group: String?, val hits: Int, val chapters: Int,
        val tested: Int, val ms: Long, val books: List<String>,
    ) {
        val hits2: Int get() = hits
    }

    private suspend fun probeSource(source: BookSource, titles: List<String>): Result {
        val books = ArrayList<String>()
        var hits = 0
        var chapters = 0
        var tested = 0
        val start = System.currentTimeMillis()
        for (title in titles) {
            if (cancelled) break
            if (System.currentTimeMillis() - start > PER_SOURCE_BUDGET_MS) break
            tested++
            val list = runCatching {
                pool.submit<List<io.legado.app.data.entities.SearchBook>?> {
                    runBlocking { WebBook.searchBookAwait(source, title, 1) }
                }.get(PER_TITLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrNull() ?: continue
            //命中判据: 书名包含搜索词或反之(站点常加后缀/去标点)
            val book = list.firstOrNull {
                val n = it.name.trim()
                n.contains(title, true) || title.contains(n, true)
            } ?: continue
            hits++
            books.add(book.name)
            if (!book.latestChapterTitle.isNullOrBlank()) chapters++
        }
        return Result(
            source.bookSourceName, source.bookSourceGroup, hits, chapters, tested,
            System.currentTimeMillis() - start, books,
        )
    }

    /** 结果文件里每个站的命中数, 给外部脚本算排名用 */
    fun resultSummary(): String = runCatching { resultFile.readText() }.getOrElse { "" }
}
