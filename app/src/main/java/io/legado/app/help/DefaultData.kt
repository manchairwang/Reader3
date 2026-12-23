package io.legado.app.help

import io.legado.app.constant.AppConst
import io.legado.app.data.appDb
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.model.BookCover
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.printOnDebug
import splitties.init.appCtx
import java.io.File

object DefaultData {

    fun upVersion() {
        if (LocalConfig.versionCode < AppConst.appInfo.versionCode) {
            Coroutine.async {
                if (LocalConfig.needUpHttpTTS) {
                    importDefaultHttpTTS()
                }
                if (LocalConfig.needUpTxtTocRule) {
                    importDefaultTocRules()
                }
                if (LocalConfig.needUpRssSources) {
                    importDefaultRssSources()
                }
                if (LocalConfig.needUpDictRule) {
                    importDefaultDictRules()
                }
            }.onError {
                it.printOnDebug()
            }
        }
        //内置 Kokoro 在线朗读规则补种: 不走版本号(本地打包 versionCode 不变,
        //上面的版本块永远不成立), 用独立标记补一次, 缺哪条补哪条
        if (!LocalConfig.kokoroTtsSeeded) {
            Coroutine.async {
                //REPLACE 覆盖同 id 旧条目: 规则/名称改版后能就地更新, 不会残留老名字
                val kokoro = httpTTS.filter { it.id in KOKORO_TTS_ID_MIN..KOKORO_TTS_ID_MAX }
                if (kokoro.isNotEmpty()) {
                    appDb.httpTTSDao.insert(*kokoro.toTypedArray())
                }
                LocalConfig.kokoroTtsSeeded = true
            }.onError {
                it.printOnDebug()
            }
        }
        //内置百度汉语词典补种: dict.baidu.com 改成 SPA 了, 老规则查出来是空页;
        //1.3.31 的规则又漏了 <style>, 新页面里的 CSS 被 setHtml 当文本显示成"乱码"
        //只在 urlRule 还是我们发过的默认值(没被用户改过)或压根没这条时替换
        if (!LocalConfig.baiduDictSeeded) {
            Coroutine.async {
                val name = "百度汉语"
                val oldUrls = setOf(
                    "https://dict.baidu.com/s?wd={{key}}",
                    "https://dict.baidu.com/s?wd={{key}},{\"headers\":{\"User-Agent\":\"Mozilla/5.0 (compatible; Baiduspider/2.0; +http://www.baidu.com/search/spider.html)\"}}"
                )
                val cur = appDb.dictRuleDao.getByName(name)
                val newRule = dictRules.firstOrNull { it.name == name }
                if (newRule != null) {
                    if (cur == null) {
                        appDb.dictRuleDao.insert(newRule)
                    } else if (cur.urlRule in oldUrls) {
                        appDb.dictRuleDao.insert(
                            newRule.copy(enabled = cur.enabled, sortNumber = cur.sortNumber)
                        )
                    }
                }
                LocalConfig.baiduDictSeeded = true
            }.onError {
                it.printOnDebug()
            }
        }
    }

    /** 内置 Kokoro 规则 id 段(-205..-198), 与 defaultData/httpTTS.json 对应 */
    private const val KOKORO_TTS_ID_MIN = -205L
    private const val KOKORO_TTS_ID_MAX = -198L

    val httpTTS: List<HttpTTS> by lazy {
        val json =
            String(
                appCtx.assets.open("defaultData${File.separator}httpTTS.json")
                    .readBytes()
            )
        HttpTTS.fromJsonArray(json).getOrElse {
            emptyList()
        }
    }

    val readConfigs: List<ReadBookConfig.Config> by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}${ReadBookConfig.configFileName}")
                .readBytes()
        )
        GSON.fromJsonArray<ReadBookConfig.Config>(json).getOrNull()
            ?: emptyList()
    }

    val txtTocRules: List<TxtTocRule> by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}txtTocRule.json")
                .readBytes()
        )
        GSON.fromJsonArray<TxtTocRule>(json).getOrNull() ?: emptyList()
    }

    val themeConfigs: List<ThemeConfig.Config> by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}${ThemeConfig.configFileName}")
                .readBytes()
        )
        GSON.fromJsonArray<ThemeConfig.Config>(json).getOrNull() ?: emptyList()
    }

    val rssSources: List<RssSource> by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}rssSources.json")
                .readBytes()
        )
        GSON.fromJsonArray<RssSource>(json).getOrDefault(emptyList())
    }

    val coverRule: BookCover.CoverRule by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}coverRule.json")
                .readBytes()
        )
        GSON.fromJsonObject<BookCover.CoverRule>(json).getOrThrow()
    }

    val dictRules: List<DictRule> by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}dictRules.json")
                .readBytes()
        )
        GSON.fromJsonArray<DictRule>(json).getOrThrow()
    }

    val keyboardAssists: List<KeyboardAssist> by lazy {
        val json = String(
            appCtx.assets.open("defaultData${File.separator}keyboardAssists.json")
                .readBytes()
        )
        GSON.fromJsonArray<KeyboardAssist>(json).getOrThrow()
    }

    fun importDefaultHttpTTS() {
        appDb.httpTTSDao.deleteDefault()
        appDb.httpTTSDao.insert(*httpTTS.toTypedArray())
    }

    fun importDefaultTocRules() {
        appDb.txtTocRuleDao.deleteDefault()
        appDb.txtTocRuleDao.insert(*txtTocRules.toTypedArray())
    }

    fun importDefaultRssSources() {
        appDb.rssSourceDao.deleteDefault()
        appDb.rssSourceDao.insert(*rssSources.toTypedArray())
    }

    fun importDefaultDictRules() {
        appDb.dictRuleDao.insert(*dictRules.toTypedArray())
    }

}