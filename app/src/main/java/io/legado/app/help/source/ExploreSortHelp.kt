package io.legado.app.help.source

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import splitties.init.appCtx

/**
 * 发现页排序能力标注(圆圈字 字/评)。
 *
 * 只认实测, 绝不按规则猜: 规则里 kind 带"分"或 wordCount 非空, 不代表列表真能解析出
 * 数字(星空小说/息壤阅读就是规则标了字评、列表里没有)。猜出来的徽章=假承诺。
 *
 * 实测有两处来源, 都算实测:
 * 1. 本机 import 后加载过该栏目 -> prefs 按完整 kind url 记(最精确)
 * 2. 书源自带 exploreKindChars(生成这份书源时扫出来的, 按栏目标题记) -> 随导入文件走,
 *    换设备/清缓存后仍然立刻有徽章
 * 栏目各管各的, 同一站点不同栏目数据可能完全不同, 所以徽章按栏目记。
 */
object ExploreSortHelp {

    private val prefs by lazy { appCtx.getSharedPreferences("explore_sort_chars", 0) }

    private const val CHAR_WORD = '字'
    /** exploreKindChars 里用这个值标记"扫过但一本都没有"的栏目, 空串表示有书但没有排序维度 */
    const val DEAD_MARK = "-"
    private const val CHAR_SCORE = '评'
    //不再有"新"维度: SearchBook.time 是解析时刻, 无真实时间可用

    data class SortBadge(val chars: String, val confirmed: Boolean)

    /** 解析书源自带的栏目维度表, 按 sourceUrl 缓存(整库 1344 个源, 每次 bind 都解析会卡) */
    private val kindMapCache = HashMap<String, Map<String, String>>()

    private fun importedKindMap(src: BookSource): Map<String, String> {
        val raw = src.exploreKindChars ?: return emptyMap()
        return kindMapCache.getOrPut(src.bookSourceUrl) {
            runCatching {
                val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
                obj.entrySet().associate { it.key to it.value.asString }
            }.getOrDefault(emptyMap())
        }
    }

    /** 导出表的键: 标题#序号。标题在一个源里会重名(起点男频 333 个栏目只有 110 个不同标题) */
    fun kindKey(kindTitle: String?, index: Int) = "${kindTitle.orEmpty()}#$index"

    /** 栏目徽章: 本机实测优先, 否则用书源自带的实测表; 两者都没有就不显示 */
    fun kindBadge(part: BookSourcePart?, key: String?, kindUrl: String?): SortBadge {
        if (kindUrl.isNullOrBlank()) return SortBadge("", confirmed = false)
        observed(kindUrl)?.let { return SortBadge(sane(it), confirmed = true) }
        val src = part?.getBookSource() ?: return SortBadge("", confirmed = false)
        val imported = key?.let { importedKindMap(src)[it] }.orEmpty()
        return SortBadge(sane(imported), confirmed = true)
    }

    /** 导出表里标了死的栏目: 发现页直接不显示, 全库体检也跳过 */
    fun importedDead(part: BookSourcePart?, key: String?): Boolean =
        importedDead(part?.getBookSource(), key)

    fun importedDead(src: BookSource?, key: String?): Boolean {
        if (key.isNullOrBlank() || src == null) return false
        return importedKindMap(src)[key] == DEAD_MARK
    }

    private fun sane(chars: String): String =
        chars.filter { it == CHAR_WORD || it == CHAR_SCORE }.toSortedSet().joinToString("")

    /**
     * 站点行徽章: 实测并集。并集对某个具体栏目未必成立, 所以永远淡化(confirmed=false);
     * 精确信息看栏目标签上的 kindBadge。
     */
    fun siteBadge(part: BookSourcePart): SortBadge {
        prefs.getString(siteKey(part.bookSourceUrl), null)?.let {
            return SortBadge(it, confirmed = false)
        }
        val src = part.getBookSource() ?: return SortBadge("", confirmed = false)
        val union = sane(importedKindMap(src).values.joinToString(""))
        return SortBadge(union, confirmed = false)
    }

    /**
     * 从一页书目数据推出真正可用的排序维度。
     * 这是"可用维度"的唯一实现: 列表页的排序按钮和发现页徽章都调它,
     * 不允许任何一处再自己写一套判断(历史 bug 全是两套逻辑各说各话)。
     */
    fun dimsOf(books: List<io.legado.app.data.entities.SearchBook>): String {
        val sb = StringBuilder()
        if (books.count { wordCountOf(it) > 0 } >= 2) sb.append(CHAR_WORD)
        if (books.count { scoreOf(it) > 0 } >= 2) sb.append(CHAR_SCORE)
        return sb.toString()
    }

    /** 评分: 列表里的评分都是"8.5分"这种形态, 没这个字就是没有 */
    fun scoreOf(book: io.legado.app.data.entities.SearchBook): Double {
        val m = Regex("(\\d+(\\.\\d+)?)\\s*分").find(book.kind ?: "") ?: return -1.0
        return m.groupValues[1].toDoubleOrNull() ?: -1.0
    }

    /** 字数: wordCount 字段优先, 退回 kind 标签, 支持 万/亿/k 单位与千分位 */
    fun wordCountOf(book: io.legado.app.data.entities.SearchBook): Double {
        fun parseNum(s: String): Double {
            val m = Regex("(\\d+(\\.\\d+)?)(万|亿|k|K)?").find(s.replace(",", "")) ?: return -1.0
            val n = m.groupValues[1].toDoubleOrNull() ?: return -1.0
            return when (m.groupValues[3]) {
                "万" -> n * 10000
                "亿" -> n * 100000000
                "k", "K" -> n * 1000
                else -> n
            }
        }
        val wc = book.wordCount?.let { parseNum(it) } ?: -1.0
        if (wc > 0) return wc
        return parseNum(book.kind ?: "")
    }

    /** 实测记录, 键是栏目 url。null = 没进过; "" = 进过但没有可用排序维度 */
    fun observed(kindUrl: String): String? = prefs.getString(key(kindUrl), null)

    /** 栏目列表加载后回写实测能力(栏目覆盖写: 后一次结果更准; 站点是并集: 只增不减) */
    @Synchronized
    fun recordObserved(sourceUrl: String, kindUrl: String, chars: String) {
        if (kindUrl.isBlank()) return
        val merged = chars.toSet().filter { !it.isWhitespace() }.sorted().joinToString("")
        val editor = prefs.edit()
        if (prefs.getString(key(kindUrl), null) != merged) {
            editor.putString(key(kindUrl), merged)
        }
        if (sourceUrl.isNotBlank()) {
            val oldSite = prefs.getString(siteKey(sourceUrl), "").orEmpty()
            val siteUnion = (oldSite + merged).toSet().sorted().joinToString("")
            if (siteUnion != oldSite) editor.putString(siteKey(sourceUrl), siteUnion)
        }
        editor.apply()
    }

    /**
     * 按栏目标题记一份实测维度, 导出书源时写成 exploreKindChars 带走。
     * kind url 对 @js 类书源是运行时拼出来的, 只有标题是稳定可移植的键。
     */
    @Synchronized
    fun recordKindTitle(sourceUrl: String, kindTitle: String?, index: Int, chars: String) {
        if (sourceUrl.isBlank() || kindTitle.isNullOrBlank()) return
        val tk = titleMapKey(sourceUrl)
        val map = runCatching {
            com.google.gson.JsonParser.parseString(prefs.getString(tk, "{}")).asJsonObject
                .entrySet().associateTo(HashMap()) { it.key to it.value.asString }
        }.getOrElse { HashMap() }
        //注意: 空串要保留(有书但无排序维度), 死栏目记 DEAD_MARK, 两者都不能丢, 否则导出后无法区分
        val merged = when {
            chars == DEAD_MARK -> DEAD_MARK
            else -> chars.toSet().filter { it == CHAR_WORD || it == CHAR_SCORE }.sorted().joinToString("")
        }
        map[kindKey(kindTitle, index)] = merged
        val jo = com.google.gson.JsonObject()
        map.forEach { (k, v) -> jo.addProperty(k, v) }
        prefs.edit().putString(tk, jo.toString()).apply()
        kindMapCache.remove(sourceUrl)
    }

    /** 空栏目嫌疑次数: >0 表示抓到了但没书, 需要二次确认才判死 */
    fun suspectCount(kindUrl: String): Int = prefs.getInt(suspectKey(kindUrl), 0)

    /** 该栏目进过但一本都没抓到: 隐藏, 免得列表里全是死栏目 */
    fun isDead(kindUrl: String?): Boolean =
        kindUrl != null && prefs.getBoolean(deadKey(kindUrl), false)

    /**
     * 记录栏目有无图书。
     * 空栏目先标"嫌疑", 不立即判死——抽检实测: 同站第一个进的栏目往往是空的
     * (起点男频/手机小说 3 连空), 但后面栏目有书; 反之亦然。判死条件改成
     * "同站确认过有书 + 本栏目二次确认仍空", 单次空不隐藏, 防网络抖动误杀。
     */
    fun recordKindResult(sourceUrl: String, kindUrl: String, hasBooks: Boolean) {
        if (kindUrl.isBlank()) return
        val editor = prefs.edit()
        if (hasBooks) {
            if (sourceUrl.isNotBlank()) {
                editor.putInt(okKey(sourceUrl), prefs.getInt(okKey(sourceUrl), 0) + 1)
            }
            editor.remove(deadKey(kindUrl))
            editor.remove(suspectKey(kindUrl))
        } else {
            val suspect = prefs.getInt(suspectKey(kindUrl), 0) + 1
            editor.putInt(suspectKey(kindUrl), suspect)
            //只有同站确实有活栏目, 且本栏目连续两次(跨启动)都空才判死
            if (prefs.getInt(okKey(sourceUrl), 0) > 0 && suspect >= 2) {
                editor.putBoolean(deadKey(kindUrl), true)
                editor.remove(suspectKey(kindUrl))
                //判死的栏目按源直记一份 url 表, 导出书源时随 testStats 带走
                runCatching {
                    val dk = "tk_dead_${sourceUrl.hashCode()}"
                    val arr = com.google.gson.JsonParser.parseString(prefs.getString(dk, "[]"))
                        .asJsonArray
                    if (!arr.map { it.asString }.contains(kindUrl)) arr.add(kindUrl)
                    editor.putString(dk, arr.toString())
                }
            }
        }
        editor.apply()
    }

    private fun suspectKey(kindUrl: String) = "x_${kindUrl.hashCode()}"

    private fun key(kindUrl: String) = "k_${kindUrl.hashCode()}"

    private fun deadKey(kindUrl: String) = "d_${kindUrl.hashCode()}"

    private fun okKey(sourceUrl: String) = "ok_${sourceUrl.hashCode()}"

    private fun siteKey(sourceUrl: String) = "s_${sourceUrl.hashCode()}"

    /** 标题 -> 维度 的导出表, 键按书源 */
    private fun titleMapKey(sourceUrl: String) = "tk_${sourceUrl.hashCode()}"

    // ---- 导出/导入: 本机实测数据随书源 JSON 走 ----

    /** 本机实测的标题->维度表(键与 recordKindTitle 相同), 供导出 */
    fun exportTitleMap(sourceUrl: String): com.google.gson.JsonObject? {
        val raw = prefs.getString(titleMapKey(sourceUrl), null) ?: return null
        return runCatching {
            com.google.gson.JsonParser.parseString(raw).asJsonObject
        }.getOrNull()
    }

    /** 导入实测标题表(与书源自带的 exploreKindChars 合并: 只补不覆盖) */
    @Synchronized
    fun restoreTitleMap(sourceUrl: String, imported: com.google.gson.JsonObject) {
        val tk = titleMapKey(sourceUrl)
        val map = runCatching {
            com.google.gson.JsonParser.parseString(prefs.getString(tk, "{}")).asJsonObject
        }.getOrElse { com.google.gson.JsonObject() }
        imported.entrySet().forEach { (k, v) ->
            if (!map.has(k) && !v.isJsonNull) {
                runCatching { map.addProperty(k, v.asString) }
            }
        }
        prefs.edit().putString(tk, map.toString()).apply()
        kindMapCache.remove(sourceUrl)
    }

    /** 站点维度并集(本机实测), 没测过返回 null */
    fun siteChars(sourceUrl: String): String? =
        prefs.getString(siteKey(sourceUrl), null)

    fun restoreSiteChars(sourceUrl: String, chars: String?) {
        if (chars.isNullOrBlank()) return
        prefs.edit().putString(siteKey(sourceUrl), sane(chars)).apply()
    }

    /** 同站确认有书的栏目数 */
    fun okCount(sourceUrl: String): Int = prefs.getInt(okKey(sourceUrl), 0)

    fun restoreOkCount(sourceUrl: String, count: Int) {
        if (count <= 0) return
        prefs.edit().putInt(okKey(sourceUrl), count).apply()
    }

    /** 判死的栏目 url 列表: 判死时按源直记(见 recordKindResult), 导出走这张表 */
    fun deadKindUrls(sourceUrl: String): List<String> = runCatching {
        com.google.gson.JsonParser.parseString(prefs.getString("tk_dead_${sourceUrl.hashCode()}", "[]"))
            .asJsonArray.map { it.asString }
    }.getOrElse { emptyList() }

    fun restoreDeadKindUrls(urls: List<String>) {
        if (urls.isEmpty()) return
        prefs.edit().apply { urls.forEach { putBoolean(deadKey(it), true) } }
    }

    private fun sampleKey(sourceUrl: String) = "b_${sourceUrl.hashCode()}"


    /** 该源见过的书名样本(判命中率用), 没见过返回空 */
    fun samples(sourceUrl: String): List<String> = runCatching {
        com.google.gson.JsonParser.parseString(prefs.getString(sampleKey(sourceUrl), "[]"))
            .asJsonArray.map { it.asString }
    }.getOrElse { emptyList() }

    /** 只在源"还没被确认有书"时录样本: 老源不重复录, 免得偏好文件膨胀 */
    @Synchronized
    fun recordSamples(sourceUrl: String, names: List<String>) {
        if (sourceUrl.isBlank() || names.isEmpty()) return
        val old = samples(sourceUrl)
        if (old.isNotEmpty()) return
        val arr = com.google.gson.JsonArray()
        names.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(25)
            .forEach { arr.add(it) }
        prefs.edit().putString(sampleKey(sourceUrl), arr.toString()).apply()
    }

}
