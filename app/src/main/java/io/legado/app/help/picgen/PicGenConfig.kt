package io.legado.app.help.picgen

import android.content.Context
import android.content.SharedPreferences
import io.legado.app.constant.PreferKey
import io.legado.app.utils.getBoolean
import io.legado.app.utils.getFloat
import io.legado.app.utils.putBoolean
import io.legado.app.utils.putFloat
import io.legado.app.utils.putString
import splitties.init.appCtx
import java.io.File

/**
 * 图片窗口配置（SharedPreferences，与 LocalConfig 同机制）
 */
@Suppress("ConstPropertyName")
object PicGenConfig : SharedPreferences
by appCtx.getSharedPreferences("picgen", Context.MODE_PRIVATE) {

    //总开关：显示图片窗口
    var windowShow: Boolean
        get() = if (contains(PreferKey.picWindowShow)) getBoolean(PreferKey.picWindowShow) else true
        set(value) = putBoolean(PreferKey.picWindowShow, value)

    //左下角诊断层：提示词 + 生成来源(服务器/模型)
    var showInfo: Boolean
        get() = if (contains(PreferKey.picWindowShowInfo)) getBoolean(PreferKey.picWindowShowInfo) else false
        set(value) = putBoolean(PreferKey.picWindowShowInfo, value)

    //生图提示词包含当前阅读窗口全文
    //安全修复(1.2.99)默认 false: 全文会发给第三方生图 API(可还原用户在读内容), 摘要模式够用;
    //老用户已显式保存过该偏好则不变
    var promptIncludeFullText: Boolean
        get() = if (contains(PreferKey.picGenIncludeFullText)) getBoolean(PreferKey.picGenIncludeFullText) else false
        set(value) = putBoolean(PreferKey.picGenIncludeFullText, value)

    //全文预读生成：翻页时把当前章剩余所有页送入生图（缓存复用，跳页自动放弃旧任务）
    //1.3.37 起默认开: 就绪率优先, 空闲并发槽把后面整章页都备上图
    var prefetchWholeBook: Boolean
        get() = if (contains(PreferKey.picGenPrefetchWholeBook)) getBoolean(PreferKey.picGenPrefetchWholeBook) else true
        set(value) = putBoolean(PreferKey.picGenPrefetchWholeBook, value)

    //竖屏：图片窗口高度占屏幕高度比例（旧默认 0.30 自动升级 0.45）
    var heightRatio: Float
        get() = getFloat(PreferKey.picWindowHeightRatio, 0f)
            .takeIf { it >= 0.15f && it != 0.30f } ?: 0.45f
        set(value) = putFloat(PreferKey.picWindowHeightRatio, value)

    //横屏：图片窗口宽度占屏幕宽度比例（旧默认 0.30 自动升级 0.45）
    var widthRatio: Float
        get() = getFloat(PreferKey.picWindowWidthRatio, 0f)
            .takeIf { it >= 0.15f && it != 0.30f } ?: 0.45f
        set(value) = putFloat(PreferKey.picWindowWidthRatio, value)

    //渠道开关
    var channelAgnesCn: Boolean
        get() = if (contains(PreferKey.picGenChannelAgnesCn)) getBoolean(PreferKey.picGenChannelAgnesCn) else true
        set(value) = putBoolean(PreferKey.picGenChannelAgnesCn, value)

    var channelAgnesCom: Boolean
        get() = if (contains(PreferKey.picGenChannelAgnesCom)) getBoolean(PreferKey.picGenChannelAgnesCom) else true
        set(value) = putBoolean(PreferKey.picGenChannelAgnesCom, value)

    var channelOmniWin: Boolean
        get() = if (contains(PreferKey.picGenChannelOmniWin)) getBoolean(PreferKey.picGenChannelOmniWin) else true
        set(value) = putBoolean(PreferKey.picGenChannelOmniWin, value)

    var channelOmniCat: Boolean
        get() = if (contains(PreferKey.picGenChannelOmniCat)) getBoolean(PreferKey.picGenChannelOmniCat) else true
        set(value) = putBoolean(PreferKey.picGenChannelOmniCat, value)

    //pony/qwen 生图：后台探活自动启用（不持久化、不在界面显示）
    @Volatile
    var channelPony: Boolean = false
    @Volatile
    var channelQwen: Boolean = false

    //提示词 LLM 竞速开关（关闭则直接本地正则兜底）
    var llmEnable: Boolean
        get() = if (contains(PreferKey.picGenLlmEnable)) getBoolean(PreferKey.picGenLlmEnable) else true
        set(value) = putBoolean(PreferKey.picGenLlmEnable, value)

    //用户自定义 agnes key：cn / com 各自多行文本（每行一个 key），分别加入对应站竞速
    var agnesKeysCn: String
        get() = getString("picGenAgnesKeysCn", null) ?: ""
        set(value) = putString("picGenAgnesKeysCn", value)

    var agnesKeysCom: String
        get() = getString("picGenAgnesKeysCom", null) ?: ""
        set(value) = putString("picGenAgnesKeysCom", value)

    //用户自定义 SenseNova key：cn（api.sensenova.cn）/ com（api.sensenova.ai）各自多行文本，加入摘要 LLM 竞速
    var sensenovaKeysCn: String
        get() = getString("picGenSensenovaKeysCn", null) ?: ""
        set(value) = putString("picGenSensenovaKeysCn", value)

    var sensenovaKeysCom: String
        get() = getString("picGenSensenovaKeysCom", null) ?: ""
        set(value) = putString("picGenSensenovaKeysCom", value)

    //上次「检 测」回显文本：key 管理对话框导出时带上，导入后回显
    var keysLastTest: String
        get() = getString("picGenKeysLastTest", null) ?: ""
        set(value) = putString("picGenKeysLastTest", value)

    //用户自定义 Nvidia NIM key：多行文本（每行一个 nvapi-…），加入摘要 LLM 与生图竞速
    var nimKeys: String
        get() = getString("picGenNimKeys", null) ?: ""
        set(value) = putString("picGenNimKeys", value)

    //key 备份(防升级/清数据丢 key): 保存 key 时同步写 JSON 备份, 读取时 prefs 为空则自动回填。
    //备份放 getExternalFilesDir——同签名覆盖安装不会动它, 清数据(prefs 清空而外部目录保留)
    //时兜底恢复; 完整卸载会连外部目录一起删, 那是系统行为无解, 靠 WebDav 备份。
    private val keyBackupFile: File?
        get() = runCatching {
            appCtx.getExternalFilesDir(null)?.let { File(it, "picgen_keys_backup.json") }
        }.getOrNull()

    /** 把 5 组 key 写入备份文件(保存时调用) */
    fun backupKeys() {
        val f = keyBackupFile ?: return
        runCatching {
            val obj = com.google.gson.JsonObject()
            obj.addProperty("agnesCn", agnesKeysCn)
            obj.addProperty("agnesCom", agnesKeysCom)
            obj.addProperty("sensenovaCn", sensenovaKeysCn)
            obj.addProperty("sensenovaCom", sensenovaKeysCom)
            obj.addProperty("nim", nimKeys)
            f.writeText(obj.toString())
        }
    }

    /** prefs 里没有 key 且备份文件有内容时自动回填(app 启动时调用) */
    fun restoreKeysIfEmpty() {
        val f = keyBackupFile ?: return
        if (!f.exists()) return
        val hasAnyKey = agnesKeysCn.isNotBlank() || agnesKeysCom.isNotBlank() ||
            sensenovaKeysCn.isNotBlank() || sensenovaKeysCom.isNotBlank() || nimKeys.isNotBlank()
        if (hasAnyKey) return
        runCatching {
            val obj = com.google.gson.JsonParser.parseString(f.readText()).asJsonObject
            fun str(k: String) = runCatching { obj.get(k)?.asString }.getOrNull() ?: ""
            agnesKeysCn = str("agnesCn")
            agnesKeysCom = str("agnesCom")
            sensenovaKeysCn = str("sensenovaCn")
            sensenovaKeysCom = str("sensenovaCom")
            nimKeys = str("nim")
            io.legado.app.utils.LogUtils.d("PicGenConfig", "key 从备份回填完成")
        }
    }

    //运行时缓存：tailscale 网关可达状态（不持久化，每 10 分钟刷新）
    @Volatile
    var omniWinReachable: Boolean = false
    @Volatile
    var omniCatReachable: Boolean = false

    init {
        //app 进程启动即尝试回填(清数据场景)
        restoreKeysIfEmpty()
    }
}
