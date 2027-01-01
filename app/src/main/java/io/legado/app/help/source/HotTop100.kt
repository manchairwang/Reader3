package io.legado.app.help.source

import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.config.SourceConfig
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splitties.init.appCtx
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * 蒸馏100书站: 从全部发现站点里选出"含热门书多 + 质量分高"的前100个源,
 * 各源栏目名归一化合并成常用栏目, 点开栏目时并行抓100站的第一页(各站自己的精选),
 * 跨源去重后按 评分/字数/人气/完本 四维排序。
 *
 * 选站数据不用再跑检测: 热门命中体检(HotHitAudit→hothit.json)已有结果, 这里只消费;
 * 没跑过体检的源按质量分+网速兜底排位。
 */
object HotTop100 {

    const val MAX_SITES = 100
    private const val MAX_KINDS = 15
    private const val PER_SITE_TIMEOUT_MS = 20_000L

    /** 墨水屏弱机(ONYX 等)CPU 弱, 重并发会把 GC/CPU 打满触发系统杀进程, 全面降档 */
    private val IS_EINK = io.legado.app.help.config.AppConfig.isEInkMode

    /** 汇总线程数: 普通机 8, 墨水屏 2 */
    private const val COLLECT_WORKERS = 8
    private const val COLLECT_WORKERS_EINK = 2

    /** 抓取 worker 数: 普通机 16, 墨水屏 6 */
    private const val FETCH_WORKERS = 16
    private const val FETCH_WORKERS_EINK = 6

    /** 聚合书目条目: 同名书跨站去重后, 保留信息最全的一条, 统计出现站数 */
    data class AggBook(
        val book: SearchBook,
        /** 出现站数 = 人气 */
        val siteCount: Int,
        /** 聚合来源里字数最大值(站间字数注水差异大, 取上限当该书规模) */
        val maxWordCount: Double,
        /** 聚合来源里评分最大值 */
        val bestScore: Double,
    )

    /** 抓取进度(源粒度) */
    data class FetchProgress(val done: Int, val total: Int, val current: String)

    val progress = MutableStateFlow<FetchProgress?>(null)

    /** 栏目汇总进度(选站后逐源解析栏目, 首开可能几十秒, 必须有反馈) */
    data class KindsProgress(val done: Int, val total: Int, val current: String)

    val kindsProgress = MutableStateFlow<KindsProgress?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 选出蒸馏站点: hothit.json 命中数为主, 质量分与网速兜底。
     */
    fun selectSources(): List<BookSource> {
        val sources = appDb.bookSourceDao.all.filter { it.enabledExplore && !it.exploreUrl.isNullOrBlank() }
        if (sources.isEmpty()) return emptyList()
        val hits = readHits()
        return sources.sortedByDescending { src ->
            val h = hits[src.bookSourceUrl] ?: 0
            val q = SourceConfig.qualityScore(src.bookSourceUrl)
            //命中数是绝对量级, 质量分只在同命中数内微调位次; 没体检过的源按质量分+网速排
            h * 1_000_000L + (q + 50) * 1_000L - (src.respondTime / 1000).coerceIn(0, 999)
        }.take(MAX_SITES)
    }

    private fun readHits(): Map<String, Int> {
        val dir = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
        val txt = runCatching { File(dir, "hothit.json").readText() }.getOrNull() ?: return emptyMap()
        return runCatching {
            val obj = com.google.gson.JsonParser.parseString(txt).asJsonObject
            obj.entrySet().associate { (k, v) -> k to (v.asJsonObject.get("hits")?.asInt ?: 0) }
        }.getOrDefault(emptyMap())
    }

    /**
     * 栏目名归一化: 去掉站点后缀/编号/空白/分隔符差异, 让"全部小说""全部"能归到一起。
     * 只归一化, 不做语义归类——"玄幻"和"都市"就该是两个栏目。
     */
    private fun normKindTitle(title: String): String {
        return title.trim()
            .replace(Regex("[\\s·•：:，,、]+"), "")
            .replace(Regex("[\\[\\]()（）【】「」《》〈〉「」〖〗]"), "")
            .replace(Regex("(小说|频道|书库|书馆|书区|专栏|专区)$"), "")
            .trim()
    }

    /** 相似判定: 一方包含另一方且长度差<=2 视为同一个栏目 */
    private fun similar(a: String, b: String): Boolean {
        if (a == b) return true
        if (abs(a.length - b.length) > 2) return false
        return a.contains(b) || b.contains(a)
    }

    /** 常用栏目: 归一化合并后按出现站数取前 15 */
    data class KindCluster(val title: String, val sourceCount: Int)

    /**
     * 各源栏目合并: 本地解析 exploreKinds()(有 ACache 缓存, 不额外打网络)。
     * 逐源串行要几十秒(有的源解析慢), 改成 8 路并行 + 进度上报。
     * 按 normKindTitle 分桶, 相似栏目并桶, 取出现站数最多的前 MAX_KINDS 个。
     */
    fun collectKinds(sources: List<BookSource>): List<KindCluster> {
        //sourceUrl -> 该源全部栏目标题(去重)
        val sourceTitles = ConcurrentHashMap<String, Set<String>>()
        val done = AtomicInteger()
        val total = sources.size
        kindsProgress.value = KindsProgress(0, total, "选站完成, 正在汇总栏目")
        val queue = LinkedBlockingQueue(sources)
        val workers = if (IS_EINK) COLLECT_WORKERS_EINK else COLLECT_WORKERS
        val threads = (1..workers).map {
            Thread {
                while (true) {
                    val src = queue.poll() ?: break
                    val kinds = runCatching { kotlinx.coroutines.runBlocking { src.exploreKinds() } }
                        .getOrDefault(emptyList())
                    sourceTitles[src.bookSourceUrl] =
                        kinds.map { it.title.orEmpty().trim() }.filter { it.isNotEmpty() }.toSet()
                    val d = done.incrementAndGet()
                    kindsProgress.value = KindsProgress(d, total, src.bookSourceName)
                }
            }.apply { isDaemon = true; start() }
        }
        threads.forEach { it.join() }
        kindsProgress.value = null
        //分桶: rep 是桶内出现次数最多的原文
        data class Bucket(val counts: HashMap<String, Int> = HashMap(), val sites: HashSet<String> = HashSet()) {
            val rep: String get() = counts.maxByOrNull { it.value }?.key.orEmpty()
        }
        val buckets = ArrayList<Bucket>()
        sourceTitles.forEach { (sourceUrl, titles) ->
            titles.forEach { t ->
                val n = normKindTitle(t)
                val bucket = buckets.find { similar(normKindTitle(it.rep), n) || it.counts.keys.any { k -> similar(normKindTitle(k), n) } }
                if (bucket == null) {
                    buckets.add(Bucket().apply {
                        counts[t] = 1; sites.add(sourceUrl)
                    })
                } else {
                    bucket.counts[t] = (bucket.counts[t] ?: 0) + 1
                    bucket.sites.add(sourceUrl)
                }
            }
        }
        return buckets.map { KindCluster(it.rep, it.sites.size) }
            .filter { it.title.isNotBlank() }
            .sortedWith(compareByDescending<KindCluster> { it.sourceCount }.thenBy { it.title.length })
            .take(MAX_KINDS)
    }

    /**
     * 抓一个栏目: 100源并行, 每源只抓第一页(各站精选首屏), 每完成12个源增量聚合一次。
     * 返回的 Job 由调用方在页面销毁时取消。
     */
    fun fetchKind(
        clusterTitle: String,
        sources: List<BookSource>,
        onAggregated: (List<AggBook>) -> Unit,
    ): kotlinx.coroutines.Job {
        val done = AtomicInteger()
        val total = sources.size
        val observed = ArrayList<SearchBook>() // guarded by synchronized(observed)
        return scope.launch {
            val queue = LinkedBlockingQueue(sources)
            val fetchWorkers = if (IS_EINK) FETCH_WORKERS_EINK else FETCH_WORKERS
            val workers = (1..fetchWorkers).map {
                async(Dispatchers.IO) {
                    while (isActive) {
                        val src = queue.poll() ?: break
                        val kinds = runCatching { src.exploreKinds() }.getOrDefault(emptyList())
                        val kind = kinds.firstOrNull { similar(normKindTitle(it.title.orEmpty()), clusterTitle) }
                        val url = kind?.url
                        if (url.isNullOrBlank()) {
                            step(done, total, src, observed, onAggregated)
                            continue
                        }
                        val books = withTimeoutOrNull(PER_SITE_TIMEOUT_MS) {
                            runCatching { WebBook.exploreBookAwait(src, url, 1) }.getOrNull()
                        }.orEmpty()
                        synchronized(observed) { observed.addAll(books) }
                        step(done, total, src, observed, onAggregated)
                    }
                }
            }
            workers.awaitAll()
            progress.value = null
        }
    }

    /** 当前抓取进度快照(供"停止扫描"时取最后值) */
    fun currentProgress(): FetchProgress? = progress.value

    private fun step(
        done: AtomicInteger, total: Int, src: BookSource,
        observed: ArrayList<SearchBook>, onAggregated: (List<AggBook>) -> Unit,
    ) {
        val d = done.incrementAndGet()
        progress.value = FetchProgress(d, total, src.bookSourceName)
        if (d % 12 == 0 || d == total) {
            val snapshot = synchronized(observed) { observed.toList() }
            onAggregated(aggregate(snapshot))
        }
    }

    /** 跨源去重: 同名+同作者为同一本书(作者空时只按书名), 保留信息最全一条 */
    fun aggregate(books: List<SearchBook>): List<AggBook> {
        val map = LinkedHashMap<String, AggBook>()
        books.filter { it.name.isNotBlank() }.forEach { b ->
            val key = b.name.replace(Regex("\\s"), "").lowercase() + "|" +
                (b.author ?: "").replace(Regex("\\s"), "").lowercase()
            val wc = ExploreSortHelp.wordCountOf(b)
            val sc = ExploreSortHelp.scoreOf(b)
            val existing = map[key]
            if (existing == null) {
                map[key] = AggBook(b, 1, wc, sc)
            } else {
                val keep = if (infoRank(b) > infoRank(existing.book)) b else existing.book
                map[key] = AggBook(
                    keep,
                    existing.siteCount + 1,
                    maxOf(existing.maxWordCount, wc),
                    maxOf(existing.bestScore, sc),
                )
            }
        }
        return map.values.toList()
    }

    private fun infoRank(b: SearchBook): Int =
        (if (!b.coverUrl.isNullOrBlank()) 1 else 0) +
            (if (!b.intro.isNullOrBlank()) 1 else 0) +
            (if (!b.latestChapterTitle.isNullOrBlank()) 1 else 0)
}
