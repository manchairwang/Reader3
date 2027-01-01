package io.legado.app.data.entities

import com.google.gson.JsonObject
import io.legado.app.help.CacheManager
import io.legado.app.help.SearchScoreStore
import io.legado.app.help.config.SourceConfig
import io.legado.app.help.source.ExploreSortHelp
import splitties.init.appCtx
import java.io.File

/**
 * 站点测试数据汇总(随书源导出/导入走, 不入库):
 * 把分散在各处的测试数据收进一个结构, 导出时填、导入时写回, 保证界面数据一致。
 * 各字段可为 null: 没测过的项不导出。
 */
data class BookSourceTestStats(
    // 换源校对累计的文本质量分(SourceConfig q_)
    var qualityScore: Int? = null,
    // 换源记录的源评分(SourceConfig <origin>)
    var sourceScore: Int? = null,
    // 搜索命中累计分(search_scores.json)
    var searchScore: Long? = null,
    // 热门书命中体检(hothit.json): {hits, chapters, tested, ms}
    var hotHit: JsonObject? = null,
    // 站测速连败次数(CacheManager sourceFailCount_)
    var speedFailCount: Int? = null,
    // 发现栏目实测维度(按栏目标题键的表, 与 exploreKindChars 同构)
    var kindChars: JsonObject? = null,
    // 发现页实测记录: 站点维度并集/活栏目确认数/死栏目 url 列表
    var siteExploreChars: String? = null,
    var exploreOkCount: Int? = null,
    var deadKindUrls: List<String>? = null,
)

object BookSourceTestStatsHelp {

    /** 从各存储收集某源的测试数据; 全空返回 null(不导出空对象) */
    fun collect(sourceUrl: String): BookSourceTestStats? {
        val s = BookSourceTestStats()
        SourceConfig.qualityScore(sourceUrl).takeIf { it != 0 }?.let { s.qualityScore = it }
        SourceConfig.getSourceScore(sourceUrl).takeIf { it != 0 }?.let { s.sourceScore = it }
        SearchScoreStore.score(sourceUrl).takeIf { it > 0 }?.let { s.searchScore = it }
        hotHitResult(sourceUrl)?.let { s.hotHit = it }
        (CacheManager.getInt("sourceFailCount_$sourceUrl") ?: 0).takeIf { it > 0 }
            ?.let { s.speedFailCount = it }
        ExploreSortHelp.exportTitleMap(sourceUrl)?.let { s.kindChars = it }
        ExploreSortHelp.siteChars(sourceUrl)?.let { s.siteExploreChars = it }
        ExploreSortHelp.okCount(sourceUrl).takeIf { it > 0 }?.let { s.exploreOkCount = it }
        ExploreSortHelp.deadKindUrls(sourceUrl).takeIf { it.isNotEmpty() }
            ?.let { s.deadKindUrls = it }
        return if (s.qualityScore == null && s.sourceScore == null && s.searchScore == null &&
            s.hotHit == null && s.speedFailCount == null && s.kindChars == null &&
            s.siteExploreChars == null && s.exploreOkCount == null && s.deadKindUrls == null
        ) null else s
    }

    /** 把导入的测试数据写回各存储(只覆盖存在的项) */
    fun restore(sourceUrl: String, stats: BookSourceTestStats?) {
        stats ?: return
        stats.qualityScore?.let { SourceConfig.setQualityScore(sourceUrl, it) }
        stats.sourceScore?.let { SourceConfig.setSourceScore(sourceUrl, it) }
        stats.searchScore?.let { SearchScoreStore.mergeInto(mapOf(sourceUrl to it)) }
        stats.hotHit?.let { mergeHotHit(sourceUrl, it) }
        stats.speedFailCount?.let {
            CacheManager.put("sourceFailCount_$sourceUrl", it)
        }
        stats.kindChars?.let { ExploreSortHelp.restoreTitleMap(sourceUrl, it) }
        stats.siteExploreChars?.let { ExploreSortHelp.restoreSiteChars(sourceUrl, it) }
        stats.exploreOkCount?.let { ExploreSortHelp.restoreOkCount(sourceUrl, it) }
        stats.deadKindUrls?.let { ExploreSortHelp.restoreDeadKindUrls(it) }
    }

    // ---- hothit.json 读写(与 HotHitAudit 同文件同结构) ----

    private fun resultFile(): File? = runCatching {
        val dir = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
        dir.mkdirs()
        File(dir, "hothit.json")
    }.getOrNull()

    fun readHotHit(): JsonObject? {
        val f = resultFile() ?: return null
        val txt = runCatching { f.readText() }.getOrNull() ?: return null
        return runCatching {
            com.google.gson.JsonParser.parseString(txt).asJsonObject
        }.getOrNull()
    }

    private fun writeHotHit(obj: JsonObject) {
        runCatching { resultFile()?.writeText(obj.toString()) }
    }

    private fun hotHitResult(sourceUrl: String): JsonObject? =
        readHotHit()?.get(sourceUrl)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun mergeHotHit(sourceUrl: String, value: JsonObject) {
        val root = readHotHit() ?: JsonObject()
        root.add(sourceUrl, value)
        writeHotHit(root)
    }
}
