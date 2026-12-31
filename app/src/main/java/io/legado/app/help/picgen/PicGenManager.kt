package io.legado.app.help.picgen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.R
import io.legado.app.help.book.BookHelp
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.postJson
import io.legado.app.constant.AppLog
import io.legado.app.model.ReadBook
import io.legado.app.utils.LogUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import splitties.init.appCtx
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 生图管理器（移植自 LayaAirReaderWithPic Gen.ts）：
 * - 文字 → 关键字 → TAGS LLM（竞速）→ 正则兜底 → 生图（agnes/omni 双族竞速 + pony/qwen 本地）
 * - 翻页任务集 diff：换页时中断不再需要的任务，命中的继续
 * - 磁盘 + 内存缓存
 */
object PicGenManager {

    private const val TAG = "PicGenManager"
    private val gson = Gson()
    private const val IMG_TIMEOUT_MS = 110_000L  //单次生图请求上限(mybestvision 实测 105s)
    private const val CHAT_TIMEOUT_MS = 60_000L
    private const val COOLDOWN_SEC = 45L          //连续失败冷却
    private const val MAX_FAIL = 2                //连续失败次数阈值
    private const val MAX_CONCURRENT = 5         //并发任务上限(基线, 进化旋钮可调 1..5)
    private const val AGNES_WAVE = 2             //agnes 一波并发请求数; 限流闸 8 次/分/站, wave 越大吞吐越低, 3 只在单 key 可疑时有用
    private const val PROMPT_MAX = 3000         //生图提示词上限（含当前页全文，远超旧 900）
    //提示词 LLM 等待上限: chat 全渠道故障时 raceFirst 会等到每个任务自己超时(实测 60s/页),
    //生图请求被提示词拖住 —— 读一页 10s, 等提示词就 60s, 图永远不可能就绪
    private const val CHAT_WAIT_MS = 8_000L
    private const val CHAT_DOWN_MS = 120_000L    //chat 全渠道失败后的熔断期, 期间直接用正则提示词
    private const val AGNES_HEDGE_DELAY_MS = 6_000L //网关可用时 agnes 延迟入场(网关先跑, 慢则 agnes 接手)

    //竞速整场上限: 固定 115s 在快网络(G≈6s)下让坏任务烧满全场拖慢补图。
    //自适应: G 有样本时取 min(115s, G×6+20s)——6 张图的排队余量; 慢网络仍给长尾(实测 105s)
    private val RACE_TIMEOUT_MS: Long
        get() = successGenTimeMs().takeIf { it > 0 }?.let { (it * 6 + 20_000L).coerceAtMost(115_000L) } ?: 115_000L

    //动态分辨率档位：综合就绪度+耗时决策（decideSize）
    //注意: cat 网关 schnell 仅支持 >=768 的尺寸(512/576/640 均 422), 下限即 768
    private const val LOW_SIZE = "768x768"
    private const val BASE_SIZE = "768x768"
    private const val HIGH_SIZE = "1024x1024"
    private const val FAST_MS = 2_000L    //耗时≤2s 视为足够快
    private const val SLOW_MS = 30_000L   //耗时>30s 视为偏慢
    @Volatile
    private var dynamicSizePx = BASE_SIZE
    @Volatile
    private var windowAspect = 1f
    @Volatile
    private var aspectCacheKey = "1x1"

    /** 图片窗口当前宽高比标识；参与页面缓存 key，横竖屏或窗口尺寸变化后自然分批缓存。 */
    fun windowAspectTag(): String = aspectCacheKey

    /** 窗口尺寸改变时更新请求比例；返回比例是否变化。 */
    @Synchronized
    fun setWindowSize(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        windowAspect = width.toFloat() / height
        var a = width
        var b = height
        while (b != 0) { val t = a % b; a = b; b = t }
        val key = "${width / a}x${height / a}"
        if (key == aspectCacheKey) return false
        aspectCacheKey = key
        dynamicSizePx = fitWindowSize(dynamicSizePx)
        // 旧比例的在途任务不再有用；取消并清掉保留页，避免占着并发槽位
        val stale = jobs.values.toList()
        jobs.clear()
        prevVisibleKeys = emptySet()
        stale.forEach { it.cancel() }
        return true
    }

    private fun fitWindowSize(levelSize: String): String {
        val level = levelSize.substringBefore("x").toIntOrNull() ?: 768
        val r = kotlin.math.sqrt(windowAspect.toDouble().coerceIn(0.25, 4.0))
        var w = kotlin.math.round(level * r).toInt()
        var h = kotlin.math.round(level / r).toInt()
        val min = minOf(w, h)
        if (min < 768) {
            val k = 768f / min
            w = kotlin.math.round(w * k).toInt()
            h = kotlin.math.round(h * k).toInt()
        }
        fun snap(v: Int) = maxOf(768, ((v + 8) / 16) * 16)
        return "${snap(w)}x${snap(h)}"
    }

    //后台协程里任何漏网异常若没人接, 会走默认未捕获处理器直接崩进程。
    //生图是后台副业, 单次异常没有理由拖垮阅读: 兜住并记日志
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> AppLog.put("PicGen 后台协程异常", e) }
    )

    /** 供 UI 层(PicWindowView)启动拼图生成协程 */
    fun mosaicScope(): CoroutineScope = scope

    /**
     * 自动生图工作标记: 带此标记的协程所发 HTTP 请求登记在 genCalls, 关窗时 shutdownAll 统一取消;
     * 用户手动点「检测」的请求不带标记, 不受关窗影响。
     */
    private class GenWorkMarker : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<GenWorkMarker>
    }

    // 生图/摘要/预取等一次性工作作用域: 关窗 shutdownAll 取消 genWorkJob 并换新,
    // 原来这些协程都直接 scope.async, 只 cancel jobs 表取消不到 → 关窗后仍持续打各模型(用户实测)
    private val genWorkParent: Job? = scope.coroutineContext[Job]
    @Volatile
    private var genWorkJob = SupervisorJob(genWorkParent)
    private val genScope: CoroutineScope
        get() = CoroutineScope(scope.coroutineContext + genWorkJob + GenWorkMarker())

    // 常驻循环(探活/恢复/基准/预取/进化)不挂 genWorkJob(关了还要能再开), 只带标记:
    // 关窗后在途 Call 被 cancel, 新请求在 executeCall 入口按 windowShow 拦截
    private val autoScope: CoroutineScope
        get() = CoroutineScope(scope.coroutineContext + GenWorkMarker())

    // 在途自动生图 HTTP Call: shutdownAll 里 call.cancel() 立即打断阻塞中的 execute()
    private val genCalls: MutableSet<okhttp3.Call> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<okhttp3.Call, Boolean>())

    init {
        //注意：Kotlin object 属性和 init 块按声明顺序执行，此处(文件头部)await 不到靠后的字段，
        //组合注册/恢复循环放到协程内执行——那时所有字段已初始化完成。
        autoScope.launch {
            registerAllCombos()
            loadStats()
            startComboRecoveryLoop()
            startPrefetchLoop()
            startBenchmarkLoop()
            startEvolutionLoop()
            //全渠道探活循环(自动重试 win/cat/tailscale/本地模型):
            //内网断链或本地渠道缺失时 30s 快速重试; 全部健康后 2min 慢扫
            //模型发现(svcModels)带 5min 节流, 不随探活频率打满 agnes 限流额度
            while (true) {
                if (PicGenConfig.windowShow) {
                    probeOmniHosts()
                    refreshSvcModels()
                }
                val healthy = internalReachable &&
                    (PicGenConfig.channelQwen || PicGenConfig.channelPony || PicGenConfig.channelOmniCat)
                //分段 sleep: 网络切换(lastNetworkChangedAt 更新)时立即醒来补探活,
                //不等 2min 慢扫——切网后 2min 内就绪率掉零是实测痛点
                //窗口关闭时拉长到 60s 步进: 没有探测任务还 2s 一醒纯耗电
                val target = if (!PicGenConfig.windowShow) 60_000L
                else if (healthy) 120_000L else 30_000L
                val step = if (PicGenConfig.windowShow) 2_000L else 60_000L
                var waited = 0L
                while (waited < target) {
                    kotlinx.coroutines.delay(step)
                    waited += step
                    if (networkFresh()) break
                }
            }
        }
    }

    /**
     * 滚动预取调度循环：每 10s 一轮。所有参数实时从记录推导——
     * R=最近10次翻页间隔均值, G=最近6次生图耗时均值, 视界/截止时间随 R/G 动态变化。
     * 覆盖失败页补图(退避期后自动重排)与空闲容量填充(更远页提前缓存)。
     */
    private fun startPrefetchLoop() {
        autoScope.launch {
            while (true) {
                kotlinx.coroutines.delay(10_000L)
                //兜住单轮异常: 调度循环静默死掉 = 之后不再预取, 就绪率永久 0 且无迹象
                try {
                    if (!PicGenConfig.windowShow) continue
                    prefetchPass()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtils.d(TAG, "预取循环异常: ${e.message}")
                }
            }
        }
    }

    /** 组合恢复循环: 窗口关闭时同样不需要恢复探测, 睡长步进省电 */

    /**
     * 图片窗口关闭时调用：取消全部生图任务与拼图轮换，停掉一切文生图相关的后台活动。
     * （探活/模型发现循环按 windowShow 跳过；jobs 全部取消清空）
     */
    fun shutdownAll() {
        // 1) 连根取消全部自动生图协程(竞速/摘要/通用图/章节摘要), 换新 Job 供下次开窗使用
        genWorkJob.cancel()
        genWorkJob = SupervisorJob(genWorkParent)
        // 2) 中断在途 HTTP 请求: 阻塞中的 execute() 被 call.cancel() 立即打断
        genCalls.forEach { runCatching { it.cancel() } }
        genCalls.clear()
        // 3) 取消单页任务表
        if (jobsMutex.tryLock()) {
            try {
                jobs.values.forEach { it.cancel() }
                jobs.clear()
            } finally {
                jobsMutex.unlock()
            }
        }
        // 4) 章节摘要任务不在 jobs 表, 单独取消
        chapterKwJob?.cancel()
        chapterKwJob = null
        chapterKwJobIdx = -1
    }

    // ---- DNS 回退: 已知污染域名内置真IP优先, 其余先用系统解析, 失败再补内置 IP ----
    //手机实测: token.sensenova.* 被运营商 DNS 污染到假 IP, 且 unsafeHostnameVerifier 放行
    //假服务器自签证书 → 真实格式的假 404 "model is not found"(PC 同 key 同请求 200)。
    //内置 IP 放前面直接连真服务器; 若内置 IP 过期, OkHttp 会自动再试系统解析结果
    private val fallbackDns = object : okhttp3.Dns {
        private val ipPriority = mapOf(
            "token.sensenova.ai" to "202.122.157.107",
            "token.sensenova.cn" to "180.184.249.196"
        )
        private val ipFallback = mapOf(
            "api.agnes-ai.cn" to "60.9.4.76",
            "integrate.api.nvidia.com" to "18.245.199.98"
        )
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            //已知污染域名: 内置真 IP 优先, 系统解析(可能被污染)排后仍保留作冗余
            val priority = ipPriority[hostname]?.let { ip ->
                try {
                    listOf(java.net.InetAddress.getByName(ip))
                } catch (e: Exception) {
                    emptyList()
                }
            } ?: emptyList()
            val system = try {
                okhttp3.Dns.SYSTEM.lookup(hostname)
            } catch (e: java.net.UnknownHostException) {
                emptyList()
            }
            val fallback = ipFallback[hostname]?.let { ip ->
                try {
                    listOf(java.net.InetAddress.getByName(ip))
                } catch (e2: Exception) {
                    emptyList()
                }
            } ?: emptyList()
            val merged = priority + system + fallback
            if (merged.isEmpty()) throw java.net.UnknownHostException(hostname)
            return merged
        }
    }

    // ---- 境外站代理: 模拟器直连境外站(.ai/.com)被污染返回假响应(实测 sensenova.ai chat 假404),
    // win 上 v2rayN 走系统代理所以正常; 模拟器/app 不读系统代理必须显式指定 ----
    //代理可达性自适应: 探活失败(未开局域网共享/非模拟器环境)自动退回直连
    private val PROXY_HOST = "192.168.1.27"
    private val PROXY_PORT = 10808
    @Volatile
    private var proxyUsable: Boolean? = null   //null=未探测

    private suspend fun proxyAvailable(): Boolean {
        //网络切换后 60s 内每次重探: 缓存的"可用"可能是上个网络的结论(切蜂窝后局域网代理不可达)
        if (!networkFresh()) proxyUsable?.let { return it }
        val ok = probeHttp("http://$PROXY_HOST:$PROXY_PORT", null)
        proxyUsable = ok
        LogUtils.d(TAG, "win代理探测($PROXY_HOST:$PROXY_PORT): ${if (ok) "可用" else "不可用(直连)"}${if (networkFresh()) "(切网重探)" else ""}")
        return ok
    }

    // ---- 网络切换自适应: 网络变化(蜂窝↔WiFi↔tailscale)时所有探活缓存/路由决策/退避全部过期 ----
    //实测场景: WiFi 下探测代理可用→切蜂窝后仍走 192.168.1.27:10808, 连接挂起烧满 110s 超时;
    //切换后探活循环要等 30~120s 才自愈, 期间就绪率掉零。onNetworkChanged() 由阅读页网络监听回调
    @Volatile
    private var lastNetworkChangedAt = 0L
    //切换后 60s 内视为"网络新鲜期": 探活缓存作废, 代理等关键路由决策每次重探
    private fun networkFresh(): Boolean =
        lastNetworkChangedAt > 0L && System.currentTimeMillis() - lastNetworkChangedAt < 60_000L

    fun onNetworkChanged() {
        val prev = lastNetworkChangedAt
        lastNetworkChangedAt = System.currentTimeMillis()
        //1s 内的重复回调(蜂窝切换常连发 onAvailable)去抖
        if (prev > 0L && lastNetworkChangedAt - prev < 1_000L) return
        LogUtils.d(TAG, "网络切换: 作废代理/探活缓存, 清网络型失败退避")
        //代理可用性缓存作废: 切网后首次请求重探, 不再挂死在不可达的局域网代理上
        proxyUsable = null
        //探活结论作废: 下一轮探活循环立即跑(主循环 sleep 时长短窗内会自然触发,
        //这里直接把 omniReachable 置 false 会在网络恢复前错误解禁 agnes 内置 key——
        //更安全的做法是让"探活缓存新鲜度"过期, 阅读页回调后 scope 内补一轮探活
        autoScope.launch {
            kotlinx.coroutines.delay(2_000L)  //等网络栈稳定(tailscale 重连要几秒)
            if (PicGenConfig.windowShow) {
                LogUtils.d(TAG, "网络切换: 立即补一轮全渠道探活+调度")
                try {
                    probeOmniHosts()
                    refreshSvcModels()
                    prefetchPass()
                } catch (e: Exception) {
                    LogUtils.d(TAG, "网络切换补探活失败: ${e.message}")
                }
            }
        }
        //网络型失败(连接错误)的退避立即清: 切到好网络后这些页马上重排, 不傻等 60s~5min
        //保守清法: 只清退避中且失败时间早于本次切换的页(那些失败可能就是网络断造成的)
        if (prev > 0L) {
            lastFailAt.keys.forEach { k ->
                if ((lastFailAt[k] ?: 0L) < prev) lastFailBackoff.remove(k)
            }
            //渠道冷却(45s)也清: 连接错误计入的失败冷却对好网络无意义
            cooldownUntil.clear()
            failCount.clear()
        }
    }

    //需要走代理的境外站(直连被污染); 国内站(.cn)直连
    //实测(模拟器Uu): token.sensenova.cn 直连被 MITM 返回真实格式的假404(PC curl同key同请求200,
    //走v2ray也200)——模拟器网络层对直连TLS做中间人, unsafeHostnameVerifier 放行了假证书。
    //c n站也强制走代理(v2ray出口PC已验证可达), 绕开模拟器的劫持层
    private val proxiedHosts = setOf(
        "token.sensenova.ai", "token.sensenova.cn", "integrate.api.nvidia.com", "apihub.agnes-ai.com"
    )

    /** PicGen 专用 HTTP client: DNS 带域名→IP 回退; 境外站经 win v2ray 代理(可用时) */
    private fun buildPicClient(useProxy: Boolean): okhttp3.OkHttpClient {
        val b = okHttpClient.newBuilder().dns(fallbackDns)
        //安全修复(1.2.99): 移除 trust-all(unsafeTrustManager)。生图公网站点
        //(agnes/sensenova/nvidia)全是正经 CA 证书, 系统 CA 校验即可; HttpHelper 同步移除后
        //这里的 newBuilder 本就继承系统校验, 之前显式重建 unsafe 工厂反而重新引入 MITM 面
        //(假证书会校验失败直接拒连——sensenova 假404事件本该如此, 而非静默放行)
        runCatching {
            //保留标准 TLS context: HttpHelper 的 SSLContext("SSL") 是 Conscrypt 老式
            //cipher 列表, sensenova 网关对其 POST 风控404(1.2.96 实锤), 必须 TLS
            val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
            ctx.init(null, null, java.security.SecureRandom())  //null=系统默认信任库
            b.sslSocketFactory(ctx.socketFactory, systemTrustManager())
        }
        if (useProxy) {
            b.proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(PROXY_HOST, PROXY_PORT)))
        }
        return b.build()
    }

    /** 系统 CA 信任管理器: 修复3 配套。自签网关走 http 明文/tailscale 真证书, 不经此 client 的 https 路径 */
    private fun systemTrustManager(): javax.net.ssl.X509TrustManager {
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as java.security.KeyStore?)
        return tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
    }

    private val directClient by lazy { buildPicClient(false) }
    private val proxyClient by lazy { buildPicClient(true) }

    /** 按目标 host 选 client: 境外站且代理可达 → 代理 client; 其余直连 */
    private suspend fun clientFor(url: String): okhttp3.OkHttpClient {
        val host = try {
            java.net.URI(url).host ?: ""
        } catch (e: Exception) {
            ""
        }
        val viaProxy = host in proxiedHosts && proxyAvailable()
        //路由决策可观测: 排查"app 内仍 404"类问题必须知道实际走了哪条路
        LogUtils.d(TAG, "http路由: $host → ${if (viaProxy) "proxy($PROXY_HOST:$PROXY_PORT)" else "direct"}")
        return if (viaProxy) proxyClient else directClient
    }

    /** 探测一个 HTTP 地址：任何响应（含 5xx）都视为服务存在；401/403 为 key 无效，生图同样会失败，视为不可达 */
    private suspend fun probeHttp(url: String, token: String?): Boolean {
        return try {
            withTimeoutOrNull(8_000L) {
                val builder = Request.Builder().url(url)
                if (token != null) builder.header("Authorization", "Bearer $token")
                executeCall(clientFor(url), builder.build()).use { it.code !in 401..403 }
            } ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** 探测地址网络可达性：收到任何 HTTP 响应(含 401/403/404/5xx)都算可达，连接失败/超时不 */
    private suspend fun probeReachable(url: String): Boolean {
        return try {
            withTimeoutOrNull(8_000L) {
                executeCall(clientFor(url), Request.Builder().url(url).build()).use { true }
            } ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** tailscale 网络检测: 任一 tailscale 专属地址可达(排除 localhost, 即 win/cat 的 ts 域名/IP) */
    private suspend fun probeTailscale(): Boolean {
        for (host in PicGenChannels.OMNI_HOSTS) {
            if (host.name == "win-local") continue
            if (probeReachable("${host.base}/v1/models")) return true
        }
        return false
    }

    /** 探活并检查 models 列表里是否包含指定模型(如 mybestvision) */
    private suspend fun probeModelsContains(url: String, token: String, modelId: String): Boolean {
        return try {
            withTimeoutOrNull(10_000L) {
                val builder = Request.Builder().url(url)
                builder.header("Authorization", "Bearer $token")
                executeCall(clientFor(url), builder.build()).use { resp ->
                    if (resp.code !in 200..299) return@use false
                    //只取前 512KB: models 列表异常大时 string() 会把整包读进内存, 实测 OOM 崩进程
                    val body = resp.peekBody(512L * 1024).string()
                    body.contains(modelId, ignoreCase = true)
                }
            } ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** 各 host 上 mybestvision 模型的可用性(探活结果, 供诊断/日志) */
    private val mbvAvailableHosts = ConcurrentHashMap<String, Boolean>()

    /**
     * 全渠道探活：omni win/cat/win-local 网关 + pony/qwen 生图服务（本机、tailscale win 机候选）。
     * 能用就用，不能用不提示，仅记调试日志。
     * 同时判定内置 key 启用条件：cat 网关可达 → 内置 agnes key 启用；
     * 不可达 → 只用用户 key；win/qwen/pony 仅代表本地生图可用，不启用内置 key。
     */
    private suspend fun probeOmniHosts() {
        var winTs = false
        var winLocal = false
        var cat = false
        //探活防误杀: models 端点慢/503 ≠ 生图坏(win 实测生图 4.8s 而 models 8s 超时),
        //10 分钟内有 omni 生图成功时, 探活失败也保持渠道开启
        val freshSuccess = System.currentTimeMillis() - omniLastSuccessAt < OMNI_FRESH_SUCCESS_MS
        //mybestvision 专项检测: 查 /v1/models 返回里是否含 mybestvision, 比单纯 HTTP 可达更准确
        val mbvStatus = mutableMapOf<String, Boolean>()  //hostName -> mybestvision 可用
        for (host in PicGenChannels.OMNI_HOSTS) {
            val modelsOk = probeModelsContains("${host.base}/v1/models", host.token, "mybestvision")
            val reachable = modelsOk || probeHttp("${host.base}/v1/models", host.token) || freshSuccess
            when (host.name) {
                "win" -> { winTs = reachable; if (host.name != "win-local") mbvStatus["win"] = modelsOk }
                "win-local" -> winLocal = reachable
                "cat" -> { cat = reachable; mbvStatus["cat"] = modelsOk }
            }
        }
        //记录 mybestvision 可用性(供诊断/日志)
        mbvAvailableHosts.clear()
        mbvAvailableHosts.putAll(mbvStatus)
        LogUtils.d(TAG, "mybestvision检测: win=${mbvStatus["win"] ?: "未测"} cat=${mbvStatus["cat"] ?: "未测"} (models列表含mybestvision=可用)")
        PicGenConfig.omniWinReachable = winTs || winLocal
        PicGenConfig.omniCatReachable = cat
        //win/cat 网关任一可达即参与生图(mybestvision)，都可用则都启用
        PicGenConfig.channelOmniWin = winTs || winLocal
        PicGenConfig.channelOmniCat = cat
        //pony/qwen：候选地址逐个探活，取首个可达的作为活跃地址
        ponyActiveBase = PicGenChannels.PONY_HOSTS.firstOrNull { probeHttp("$it/v1/models", null) }
        qwenActiveBase = PicGenChannels.QWEN_HOSTS.firstOrNull { probeHttp("$it/v1/models", null) }
        PicGenConfig.channelPony = ponyActiveBase != null
        PicGenConfig.channelQwen = qwenActiveBase != null
        //win/cat 网关任一可达即视为内网可用（探活结果缓存，供诊断用）
        val gatewayOk = winTs || winLocal || cat
        internalReachable = gatewayOk
        if (gatewayOk) {
            needUserKey = false
            //win/cat 可达: 生图走 win/cat 的 mybestvision, 禁止直接访问 agnes(省流量防风控);
            //其它用户 key 渠道(sensenova/nim/自定义agnes)照常可用
            PicGenConfig.channelAgnesCn = false
            PicGenConfig.channelAgnesCom = false
            //确保内置 key 已注册进组合健康表（用户可能从未打开过 key 管理窗）
            registerAllCombos()
        } else {
            //win/cat 均不可达: 不使用内置 key, 云端只用用户自己配置的 key; win/cat 网关也不参与
            PicGenConfig.channelAgnesCn = false
            PicGenConfig.channelAgnesCom = false
            //无本地生图渠道(qwen 在 win 上, 任何时候可达都算可用)且无用户 key 时,
            //首次生图前弹窗要求配置 key
            needUserKey = ponyActiveBase == null && qwenActiveBase == null
        }
        LogUtils.d(TAG, "渠道探活: omni_win_ts=$winTs omni_win_local=$winLocal omni_cat=$cat " +
            "pony=$ponyActiveBase qwen=$qwenActiveBase builtinKeys=$gatewayOk needUserKey=$needUserKey")
    }

    /** 网关可达性判断：用探活缓存值（win-local 也以本轮探活结果为准） */
    private fun hostReachable(host: PicGenChannels.OmniHost): Boolean {
        return if (host.name == "cat") PicGenConfig.omniCatReachable
        else PicGenConfig.omniWinReachable
    }

    //缓存
    private val cacheDir by lazy { File(appCtx.cacheDir, "picgen").apply { mkdirs() } }
    //按字节限(原按张数: 24张×1024²ARGB=96MB, 叠加拼图/窗口副本轻松吃满 heap 触发 OOM)。
    //预算 = 最大 heap 的 1/8, 超预算的条目被逐出
    private val memCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceAtLeast(12 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    //任务表：cacheKey -> Job；换页 diff 用
    private val jobs = ConcurrentHashMap<String, Job>()
    private val jobsMutex = Mutex()

    //生图信息表：cacheKey -> "prompt\nsource"（图片窗口左下角诊断层用）
    private val genInfoCache = ConcurrentHashMap<String, String>()

    // ---- 组合健康管理：每个(供应商, base, token) 一个状态；慢/失败自动下线，指数退避恢复 ----
    data class ComboHealth(
        val siteKey: String,
        val base: String,
        val token: String,
        @Volatile var ok: Boolean = true,
        @Volatile var slowStreak: Int = 0,
        @Volatile var retryDelayMs: Long = COMBO_RETRY_INIT_MS,
        @Volatile var nextProbeAt: Long = 0L
    ) {
        //健康组合路由 key（与旧冷却表共用一套）
        val key: String get() = "combo:$base:${token.takeLast(8)}"
        fun isSlow(): Boolean = slowStreak >= COMBO_SLOW_MAX
    }

    //注意：combos 必须声明在 init{registerAllCombos()} 之前（object 属性按声明顺序初始化）
    private val combos = ConcurrentHashMap<String, ComboHealth>()

    //冷却表：路由 key -> 恢复时间戳
    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val failCount = ConcurrentHashMap<String, Int>()
    private val routeMutex = Mutex()

    //慢判定与恢复重试参数（用户确认：>90s 连 2 次下线；60s 起翻倍封顶 30min）
    private const val COMBO_SLOW_MS = 90_000L
    private const val COMBO_SLOW_MAX = 2
    private const val COMBO_RETRY_INIT_MS = 60_000L
    private const val COMBO_RETRY_MAX_MS = 30 * 60_000L
    private const val COMBO_PROBE_INTERVAL_MS = 30_000L   //恢复探测扫描周期

    /** 注册一个组合（启动/新增 key 时调用；已存在则复用） */
    private fun combo(siteKey: String, base: String, token: String): ComboHealth =
        combos.getOrPut("$base:${token.takeLast(8)}") { ComboHealth(siteKey, base, token) }

    /** 该组合当前是否可用（未下线且未在退避期） */
    private fun comboOk(c: ComboHealth): Boolean =
        c.ok && (c.nextProbeAt == 0L || c.nextProbeAt <= System.currentTimeMillis())

    /** 记录一次成功：清零慢计数与退避 */
    private fun comboSuccess(c: ComboHealth) {
        c.slowStreak = 0
        c.retryDelayMs = COMBO_RETRY_INIT_MS
        c.ok = true
    }

    /** 记录一次慢/失败：连慢 COMBO_SLOW_MAX 次 → 下线并安排恢复探测 */
    private fun comboSlow(c: ComboHealth) {
        c.slowStreak++
        if (c.isSlow()) {
            c.ok = false
            c.nextProbeAt = System.currentTimeMillis() + c.retryDelayMs
        }
    }

    /** 恢复探测成功：立即回到可用列表 */
    private fun comboRecovered(c: ComboHealth) {
        c.ok = true
        c.slowStreak = 0
        c.retryDelayMs = COMBO_RETRY_INIT_MS
        c.nextProbeAt = 0L
    }

    /** 探测失败：翻倍退避（封顶 30min），安排下次探测 */
    private fun comboProbeFail(c: ComboHealth) {
        c.retryDelayMs = (c.retryDelayMs * 2).coerceAtMost(COMBO_RETRY_MAX_MS)
        c.nextProbeAt = System.currentTimeMillis() + c.retryDelayMs
    }

    /** 启动时全量注册所有供应商×token 组合（生图+摘要统一登记） */
    private fun registerAllCombos() {
        //agnes 内置 + 用户自定义
        for (site in PicGenChannels.AGNES_SITES) {
            site.tokens.forEach { combo(site.key, site.base, it) }
            val custom = if (site.key == "agnes_cn") PicGenConfig.agnesKeysCn else PicGenConfig.agnesKeysCom
            userKeys(custom).forEach { combo(site.key, site.base, it) }
        }
        //nim / sensenova 用户 key
        userKeys(PicGenConfig.nimKeys).forEach { combo(PicGenChannels.NIM_SITE.key, PicGenChannels.NIM_SITE.base, it) }
        for (site in PicGenChannels.SENSENOVA_SITES) {
            val custom = if (site.key == "sensenova_cn") PicGenConfig.sensenovaKeysCn else PicGenConfig.sensenovaKeysCom
            userKeys(custom).forEach { combo(site.key, site.base, it) }
        }
        //omni 网关
        for (h in PicGenChannels.OMNI_HOSTS) combo(h.name, h.base, h.token)
    }

    /** 后台恢复探测循环：扫描下线的组合，到点探测 /v1/models，恢复则回可用列表 */
    private fun startComboRecoveryLoop() {
        autoScope.launch {
            while (true) {
                kotlinx.coroutines.delay(COMBO_PROBE_INTERVAL_MS)
                if (!PicGenConfig.windowShow) continue
                val now = System.currentTimeMillis()
                for (c in combos.values) {
                    if (!PicGenConfig.windowShow) break
                    if (c.ok || c.nextProbeAt > now) continue
                    try {
                        //探测也过 agnes 限流闸(恢复循环会对下线组合逐个探测, 不闸会突破 8/min)
                        rateGate("${c.base}/v1/models")
                        val reachable = withTimeoutOrNull(5_000L) {
                            val req = Request.Builder().url("${c.base}/v1/models")
                                .header("Authorization", "Bearer ${c.token}")
                                .build()
                            executeCall(clientFor("${c.base}/v1/models"), req).use { it.isSuccessful }
                        } == true
                        if (reachable) comboRecovered(c) else comboProbeFail(c)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        if (!PicGenConfig.windowShow) break
                        throw e
                    } catch (e: Exception) {
                        comboProbeFail(c)
                    }
                }
            }
        }
    }

    //轮换计数器
    @Volatile
    private var agnesRR = 0

    //omni 同上游归一并发闸：cat(win) 的域名/IP 双候选视为同一服务器, 各限 2 并发
    private val omniUpstreamSemaphores = ConcurrentHashMap<String, Semaphore>()

    //omni 生图成败驱动渠道开关: 探活端点不可靠(models 503/慢 ≠ 生图坏),
    //渠道"开"由探活决定, "关"只看连续生图失败
    //连败按 host 隔离: cat 403 不拖累 win, win 断链不拖累 cat(实测教训: 全局计数互相污染)
    @Volatile
    private var omniLastSuccessAt = 0L
    private val omniHostFailStreak = ConcurrentHashMap<String, Int>()
    private val omniHostDisabledUntil = ConcurrentHashMap<String, Long>()
    private const val OMNI_FAIL_STREAK_MAX = 3          //连败 3 次禁用
    private const val OMNI_DISABLE_MS = 5 * 60_000L     //禁用 5 分钟后由探活/重试恢复
    private const val OMNI_FRESH_SUCCESS_MS = 10 * 60_000L

    /** 该 host 上游(归一后)当前是否参与生图(未被连败禁用) */
    private fun omniHostAlive(hostName: String): Boolean {
        val up = if (hostName == "win-local") "win" else hostName
        return System.currentTimeMillis() >= (omniHostDisabledUntil[up] ?: 0L)
    }

    /** omni 族当前是否该参与生图(至少一个上游未被连败禁用) */
    private fun omniAlive(): Boolean {
        val anyOn = PicGenConfig.channelOmniWin || PicGenConfig.channelOmniCat
        return anyOn && (omniHostAlive("win") || omniHostAlive("cat"))
    }

    /**
     * 内网生图"实际"可用——agnes_user 是否解禁以此为准:
     * 网关活着且 10 分钟内有成功; 网关慢性死亡(无成功也够不到连败禁用)时
     * agnes_user 照常解禁兜底, 保证阅读有图(实测: cat 254s 慢死期间就绪率掉到 0)
     */
    private fun omniUsable(): Boolean =
        omniAlive() && System.currentTimeMillis() - omniLastSuccessAt < OMNI_FRESH_SUCCESS_MS

    //本地生图(pony/qwen sdcpp)单 GPU 串行闸: 2 并发会让两个请求一起排队超时(实测 110s/138s)
    private val localSemaphore = Semaphore(1)

    //pony/qwen 探活后的活跃地址（null 表示全部不可达）
    @Volatile
    private var ponyActiveBase: String? = null
    @Volatile
    private var qwenActiveBase: String? = null

    //tailscale 内网是否可达（win/cat 网关任一可达即 true；诊断用缓存）
    @Volatile
    var internalReachable: Boolean = false

    //完全离线时置 true：首次生图前要求用户配置 key（复用 AgnesKeysDialog）
    @Volatile
    private var needUserKey: Boolean = false

    /** 生图前是否需要用户先配置 key（win/cat 网关和本地生图均不可用且未配置任何用户 key） */
    fun userKeyRequired(): Boolean {
        //win/cat 网关可达(生图走 mybestvision)或有本地生图渠道时不要求
        if (PicGenConfig.channelOmniWin || PicGenConfig.channelOmniCat ||
            PicGenConfig.channelPony || PicGenConfig.channelQwen
        ) return false
        //用户配置了任一来源 key 即视为已满足（sensenova/nim/agnes 自定义）
        val hasUserKey = userKeys(PicGenConfig.sensenovaKeysCn).isNotEmpty() ||
            userKeys(PicGenConfig.sensenovaKeysCom).isNotEmpty() ||
            userKeys(PicGenConfig.nimKeys).isNotEmpty() ||
            userKeys(PicGenConfig.agnesKeysCn).isNotEmpty() ||
            userKeys(PicGenConfig.agnesKeysCom).isNotEmpty()
        if (hasUserKey) needUserKey = false
        return !hasUserKey
    }

    /** 配置窗口回调：无内网时首次生图前弹 AgnesKeysDialog 让用户填 key */
    @Volatile
    var onRequestUserKey: (() -> Unit)? = null

    // ---- 服务模型发现：/v1/models → 文生图/摘要模型分组（探活周期刷新，检测按钮即时刷新）----
    data class SvcModels(val image: List<String>, val chat: List<String>)

    private val svcCache = ConcurrentHashMap<String, SvcModels>()

    //文生图模型名特征 / 非对话模型排除
    private val IMAGE_MODEL_RE =
        Regex("(?i)flux|diffusion|sd3|sdxl|stable|image|dall|kolors|cogview|seedream|mirage|irag|sora|janus")
    private val NON_CHAT_RE =
        Regex("(?i)embed|rerank|rank|whisper|clip|ocr|guard|moderation|retriev|speech|tts|asr|safety|yolo|detect")

    //模型名含数字版本号(如 sensenova-u1.6-lite、flux.2-klein)的 u 系列模型是生图模型
    //(sensenova 实测: /v1/models 的 output_modalities=["image"], 名字不含 image)
    private val U_SERIES_IMAGE_RE = Regex("(?i)u\\d+\\.\\d+")

    private fun classifyModels(ids: List<String>, imageIds: List<String> = emptyList()): SvcModels {
        //商汤类列表自带 input_modalities/output_modalities: output 含 image 的模型就是生图模型
        //实测: sensenova_cn 列表里生图模型是 sensenova-u1.6-lite(output_modalities:["image"]),
        //名字里根本没有 image/flux 字样——只靠名字正则会把真正的生图模型漏成图0
        val image = ids.filter {
            IMAGE_MODEL_RE.containsMatchIn(it) || U_SERIES_IMAGE_RE.containsMatchIn(it) ||
                imageIds.any { s -> s.equals(it, true) }
        }
        val imageSet = image.toSet()
        val chat = ids.filter {
            it !in imageSet && !IMAGE_MODEL_RE.containsMatchIn(it) && !NON_CHAT_RE.containsMatchIn(it) &&
                !U_SERIES_IMAGE_RE.containsMatchIn(it)
        }
        //偏好常见摘要模型排前
        val prefer = Regex("(?i)instruct|nemotron|llama|qwen|deepseek|sensenova|sensechat|agnes|step|gpt|flash")
        return SvcModels(image.take(6), chat.sortedByDescending { prefer.containsMatchIn(it) }.take(6))
    }

    /** GET /v1/models 结果：ids 为 null 表示发现失败（httpCode/err 供诊断） */
    data class ModelsDiscovery(
        val ids: List<String>?,
        val httpCode: Int?,
        val err: String?,
        val imageIds: List<String> = emptyList()
    )

    private suspend fun discoverModels(base: String, token: String): ModelsDiscovery {
        return try {
            var code: Int? = null
            //agnes 的 /v1/models 同样计入每分钟 8 请求限额
            rateGate("$base/v1/models")
            val data = withTimeoutOrNull(15_000L) {
                val req = Request.Builder().url("$base/v1/models")
                    .header("Authorization", "Bearer $token")
                    .build()
                executeCall(clientFor("$base/v1/models"), req).use { resp ->
                    code = resp.code
                    //模型列表可能很大, 限读 512KB 防 OOM
                    if (resp.isSuccessful) resp.peekBody(512L * 1024).string() else null
                }
            }
            if (data == null) return ModelsDiscovery(null, code, if (code == null) "超时" else null)
            val obj = parseJson(data) ?: return ModelsDiscovery(null, code, "解析失败")
            val arr = obj.safeArr("data") ?: return ModelsDiscovery(null, code, "无data")
            val ids = ArrayList<String>()
            val imageIds = ArrayList<String>()
            arr.forEach { it ->
                val o = runCatching { it.asJsonObject }.getOrNull() ?: return@forEach
                val id = o.get("id")?.takeIf { s -> !s.isJsonNull }?.let { runCatching { it.asString }.getOrNull() } ?: return@forEach
                //列表自带 output_modalities 含 image → 该模型是生图模型(商汤 u 系列名字里没
                //image 字样, 只靠名字正则会漏); 名字含 image 等关键字的也照记
                val mods = o.safeArr("output_modalities")
                    ?.mapNotNull { m -> m.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() } }
                    ?: emptyList()
                val caps = o.safeArr("capabilities")
                    ?.mapNotNull { c -> c.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() } }
                    ?: emptyList()
                if (mods.any { it.equals("image", true) } || caps.any { it.equals("image", true) }) {
                    imageIds.add(id)
                }
                ids.add(id)
            }
            LogUtils.d(TAG, "discoverModels $base → ${ids.size}个: ${ids.take(20)} 生图${imageIds.size}个: $imageIds")
            return ModelsDiscovery(ids, code, null, imageIds)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            ModelsDiscovery(null, null, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 某站可用模型组（缓存优先，缓存为空则现场发现一次） */
    private suspend fun svcModels(siteKey: String, base: String, token: String): SvcModels? {
        svcCache[siteKey]?.let { return it }
        val models = discoverModels(base, token).let { d ->
            d.ids?.let { classifyModels(it, d.imageIds) }
        }
        if (models != null) svcCache[siteKey] = models
        return models
    }

    /** 探活周期刷新所有用户服务的模型清单（agnes 用户 key；sensenova/nim 用户 key）
     *  规则: cat 可达时不直连 agnes(生图走 cat 的 mybestvision, 模型发现也不必打 agnes);
     *  cat 不可达时 agnes 仅用用户自定义 key(不用内置 key)。
     *  节流: 缓存 5 分钟内有效不重发——探活 30s 一轮时模型发现不再消耗限流额度 */
    @Volatile
    private var lastSvcRefreshAt = 0L
    private suspend fun refreshSvcModels() {
        val now = System.currentTimeMillis()
        if (now - lastSvcRefreshAt < 5 * 60_000L && svcCache.isNotEmpty()) return
        lastSvcRefreshAt = now
        val targets = ArrayList<Triple<String, String, String>>() //siteKey, base, token
        if (!PicGenConfig.omniCatReachable) {
            //仅用户自定义 agnes key 参与发现
            for (site in PicGenChannels.AGNES_SITES) {
                val tk = userKeys(if (site.key == "agnes_cn") PicGenConfig.agnesKeysCn else PicGenConfig.agnesKeysCom)
                    .firstOrNull()
                if (tk != null) targets.add(Triple(site.key, site.base, tk))
            }
        }
        for (site in PicGenChannels.SENSENOVA_SITES) {
            val tk = userKeys(if (site.key == "sensenova_cn") PicGenConfig.sensenovaKeysCn else PicGenConfig.sensenovaKeysCom)
                .firstOrNull()
            if (tk != null) targets.add(Triple(site.key, site.base, tk))
        }
        userKeys(PicGenConfig.nimKeys).firstOrNull()?.let {
            targets.add(Triple(PicGenChannels.NIM_SITE.key, PicGenChannels.NIM_SITE.base, it))
        }
        targets.map { (k, b, t) ->
            genScope.async {
            discoverModels(b, t).let { d ->
                d.ids?.let { svcCache[k] = classifyModels(it, d.imageIds) }
            }
            }
        }.forEach { it.join() }
    }

    /** 用户多行 key 拆分 */
    private fun userKeys(text: String): List<String> =
        text.split('\n', ',').map { it.trim() }.filter { it.length > 8 }

    /** 导出 AI key + 各站模型检测信息为 JSON 文本(key 管理对话框「导出」) */
    fun exportKeyInfo(): String {
        val root = JsonObject()
        root.addProperty("app", "Reader3Pic")
        root.addProperty("type", "picgenKeyInfo")
        root.addProperty("exportedAt", System.currentTimeMillis())
        // key 与其用途说明
        val keys = JsonObject()
        val keyDesc = JsonObject()
        fun key(name: String, titleRes: Int, value: String) {
            keys.addProperty(name, value)
            keyDesc.addProperty(name, appCtx.getString(titleRes))
        }
        key("agnesCn", R.string.agnes_keys_cn_title, PicGenConfig.agnesKeysCn)
        key("agnesCom", R.string.agnes_keys_com_title, PicGenConfig.agnesKeysCom)
        key("sensenovaCn", R.string.sensenova_keys_cn_title, PicGenConfig.sensenovaKeysCn)
        key("sensenovaCom", R.string.sensenova_keys_com_title, PicGenConfig.sensenovaKeysCom)
        key("nim", R.string.nim_keys_title, PicGenConfig.nimKeys)
        root.add("keys", keys)
        root.add("keyDesc", keyDesc)
        root.addProperty("lastTest", PicGenConfig.keysLastTest)
        // 各站模型清单(文字/文生图) + 实测平均耗时(越小越好用)
        val sites = JsonObject()
        fun arr(list: List<String>): JsonArray = JsonArray().apply { list.forEach { add(it) } }
        fun site(name: String, base: String, desc: String, chat: List<String>, image: List<String>) {
            val svc = svcCache[name]
            val o = JsonObject()
            o.addProperty("base", base)
            o.addProperty("desc", desc)
            o.add("chatModels", arr(svc?.chat?.takeIf { it.isNotEmpty() } ?: chat))
            o.add("imageModels", arr(svc?.image?.takeIf { it.isNotEmpty() } ?: image))
            val avg = JsonObject()
            var best: String? = null
            var bestMs = Long.MAX_VALUE
            modelTimes.forEach { (k, q) ->
                if (k.startsWith("$base|")) {
                    val ms = synchronized(q) { if (q.isEmpty()) 0L else q.sum() / q.size }
                    if (ms > 0) {
                        val m = k.substringAfter("|")
                        avg.addProperty(m, ms)
                        if (ms < bestMs) { bestMs = ms; best = m }
                    }
                }
            }
            if (best != null) {
                o.addProperty("bestModel", best)
                o.addProperty("bestMs", bestMs)
            }
            o.add("avgMs", avg)
            sites.add(name, o)
        }
        for (s in PicGenChannels.AGNES_SITES)
            site(s.key, s.base, "agnes-ai(内置key, 可加自定义key)",
                PicGenChannels.AGNES_CHAT_MODELS, PicGenChannels.AGNES_IMAGE_MODELS[s.key].orEmpty())
        for (s in PicGenChannels.SENSENOVA_SITES)
            site(s.key, s.base, "SenseNova 日日新(自备key)",
                PicGenChannels.SENSENOVA_CHAT_MODELS, emptyList())
        site(PicGenChannels.NIM_SITE.key, PicGenChannels.NIM_SITE.base, "NVIDIA NIM(自备key)",
            PicGenChannels.NIM_CHAT_MODELS, PicGenChannels.NIM_IMAGE_MODELS)
        for (n in listOf("win", "cat"))
            site(n, n, "omniroute 网关 $n",
                PicGenChannels.PREFERRED_CHAT_COMBOS, PicGenChannels.OMNI_IMAGE_MODELS)
        root.add("sites", sites)
        // 原始耗时样本, 导入后可还原模型耗时统计
        val stats = JsonObject()
        modelTimes.forEach { (k, q) ->
            val a = JsonArray()
            synchronized(q) { q.forEach { a.add(it) } }
            stats.add(k, a)
        }
        root.add("modelStats", stats)
        return gson.toJson(root)
    }

    /** 导入 exportKeyInfo 导出的 JSON: 还原 5 组 key + 模型耗时样本 + 上次检测结果 */
    fun importKeyInfo(text: String): String {
        val root = parseJson(text)
        val keys = root?.safeObj("keys")
        if (root == null || keys == null) return "导入失败: 文件不是 key 导出文件"
        fun str(o: JsonObject, n: String): String =
            runCatching { o.get(n)?.takeIf { !it.isJsonNull }?.asString }.getOrNull() ?: ""
        PicGenConfig.agnesKeysCn = str(keys, "agnesCn")
        PicGenConfig.agnesKeysCom = str(keys, "agnesCom")
        PicGenConfig.sensenovaKeysCn = str(keys, "sensenovaCn")
        PicGenConfig.sensenovaKeysCom = str(keys, "sensenovaCom")
        PicGenConfig.nimKeys = str(keys, "nim")
        PicGenConfig.backupKeys()
        var statN = 0
        root.safeObj("modelStats")?.entrySet()?.forEach { (k, v) ->
            val a = runCatching { v.asJsonArray }.getOrNull() ?: return@forEach
            val q = modelTimes.getOrPut(k) { ArrayDeque(5) }
            synchronized(q) {
                q.clear()
                a.forEach { e -> if (!e.isJsonNull) runCatching { q.addLast(e.asLong) } }
                while (q.size > 5) q.removeFirst()
            }
            modelSampleAt[k] = 0L
            statN++
        }
        if (statN > 0) saveStats()
        str(root, "lastTest").takeIf { it.isNotBlank() }?.let { PicGenConfig.keysLastTest = it }
        return "导入成功: key 已恢复" + if (statN > 0) " · 模型耗时统计${statN}项" else ""
    }

    /** key 管理对话框检测：模型发现 + 摘要模型实测，返回结果描述 */
    suspend fun testService(siteKey: String, token: String): String {
        //候选 key：用户输入的 key 优先，随后该站全部用户 key + 内置 key 逐个试——
        //多行 key 中部分失效(实测 NIM 6个key里2个403)不代表服务不可用, 必须挨个试
        val candidateTokens = buildList {
            if (token.isNotBlank()) add(token)
            when (siteKey) {
                "agnes_cn" -> addAll(userKeys(PicGenConfig.agnesKeysCn))
                "agnes_com" -> addAll(userKeys(PicGenConfig.agnesKeysCom))
                "sensenova_cn" -> addAll(userKeys(PicGenConfig.sensenovaKeysCn))
                "sensenova_com" -> addAll(userKeys(PicGenConfig.sensenovaKeysCom))
                "nim" -> addAll(userKeys(PicGenConfig.nimKeys))
            }
            if (siteKey == "agnes_cn" || siteKey == "agnes_com") {
                addAll(PicGenChannels.AGNES_SITES.first { it.key == siteKey }.tokens)
            }
        }.distinct()
        if (candidateTokens.isEmpty()) return "$siteKey: ✗ 无可用 key"
        var lastFail: String? = null
        for (tk in candidateTokens) {
            val r = testServiceOnce(siteKey, tk)
            //检测结果进 logcat+进化日志: 弹窗文案外部工具看不到, 排查模拟器网络问题时必须
            //安全修复(1.2.99): key 尾号不再进 LogUtils(可落盘), evoLog 无尾号本来安全
            LogUtils.d(TAG, "服务检测[$siteKey]: $r")
            evoLog("服务检测[$siteKey]: $r")
            if (r.contains("✓")) return r
            lastFail = r
        }
        return lastFail ?: "$siteKey: ✗ 无可用 key"
    }

    private suspend fun testServiceOnce(siteKey: String, token: String): String {
        val (base, fallbackChat) = when (siteKey) {
            "agnes_cn" -> PicGenChannels.AGNES_SITES.first { it.key == "agnes_cn" }.base to PicGenChannels.AGNES_CHAT_MODELS
            "agnes_com" -> PicGenChannels.AGNES_SITES.first { it.key == "agnes_com" }.base to PicGenChannels.AGNES_CHAT_MODELS
            "sensenova_cn" -> PicGenChannels.SENSENOVA_SITES.first { it.key == "sensenova_cn" }.base to PicGenChannels.SENSENOVA_CHAT_MODELS
            "sensenova_com" -> PicGenChannels.SENSENOVA_SITES.first { it.key == "sensenova_com" }.base to PicGenChannels.SENSENOVA_CHAT_MODELS
            else -> PicGenChannels.NIM_SITE.base to PicGenChannels.NIM_CHAT_MODELS
        }
        return try {
            val t0 = System.currentTimeMillis()
            //发现失败不算服务不可用：很多站（如 agnes）不提供 /v1/models，直接用兜底模型实测
            val disc = discoverModels(base, token)
            if (disc.ids != null) {
                svcCache[siteKey] = classifyModels(disc.ids, disc.imageIds)
            } else {
                //发现失败清旧缓存: 否则文案出现"发现0个(图3/文6)"两处口径不一致
                svcCache.remove(siteKey)
            }
            val ms = System.currentTimeMillis() - t0
            val svc = svcCache[siteKey]
            val chatModels = svc?.chat?.takeIf { it.isNotEmpty() } ?: fallbackChat
            //实测试所有候选模型（发现 + 兜底去重）：单个模型 403/404/429 不代表服务不可用，
            //任一模型返回 HTTP 200（含空响应）即判定服务可用
            val attempts = LinkedHashSet(chatModels)
            attempts += fallbackChat
            var okModel: String? = null
            var lastRes: String? = null
            var lastModel = attempts.first()
            var quotaMsg: String? = null
            for (m in attempts) {
                lastModel = m
                lastRes = testChat(base, token, m)
                if (lastRes != null && lastRes.startsWith("✓")) {
                    okModel = m
                    break
                }
                //实测破案: sensenova /v1/models 列出幽灵模型(404 not found)与
                //key 套餐无权限模型(quota exhausted code 8)——实际只有少数模型可用。
                //记下来, 只有全部模型都失败才用它做提示(不能因单个模型限流就中断,
                //否则排在后面的可用模型测不到, 实测 lite 可用但 deepseek-flash 429 会误报)
                if (quotaMsg == null && (
                        lastRes?.contains("entitlement exhausted") == true ||
                            lastRes?.contains("quota_exceeded") == true
                        )
                ) {
                    quotaMsg = "$siteKey: ✗ key套餐无此模型权限($m): $lastRes · /v1/models 列表含未开放模型, " +
                        "可用模型需在商汤控制台确认套餐范围"
                }
            }
            if (okModel == null && quotaMsg != null) return quotaMsg
            if (okModel != null) {
                //文生图模型实测: 硬编码的站点可用模型 + 发现的 image 候选, 去重后逐个真实出图验证
                val imageResults = ArrayList<String>()
                //u 系列等名字没关键字的模型: 先用 OpenAI 格式真出一次图; 失败再用 message 端点探测
                //(商汤实测 /v1/images/generations 不支持 u 系列, 但 u1.6 的出图在别的端点/能力里)
                val hardcodedImage = PicGenChannels.AGNES_IMAGE_MODELS[siteKey].orEmpty()
                val imCandidates = (hardcodedImage + (svc?.image ?: disc.imageIds ?: emptyList()).take(3)).distinct()
                imCandidates.forEach { im ->
                    val t1 = System.currentTimeMillis()
                    val r = try {
                        imageOpenai(base, token, im, "a simple red apple")
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        null
                    }
                    val sec = (System.currentTimeMillis() - t1) / 1000
                    if (r != null) {
                        imageResults.add("$im=${sec}s✓")
                    } else {
                        //OpenAI 格式失败 → 再按 message 端点试一次(返回含图/URL 即算可用)
                        val msgRes = try {
                            probeImageChat(base, token, im)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            null
                        }
                        imageResults.add(
                            if (msgRes != null) "$im=${sec}s✓(${msgRes})" else "$im✗"
                        )
                    }
                }
                //文案口径: 发现失败/实测用兜底模型时明确标注, 不再显示误导性的"发现模型0个"
                val discPart = if (disc.ids != null) {
                    "发现模型${disc.ids.size}个(图${svc?.image?.size ?: 0}/文${svc?.chat?.size ?: 0})"
                } else {
                    "发现失败(兜底实测)"
                }
                val srcTag = if (svc != null && okModel in svc.chat) "" else "(兜底)"
                "$siteKey: ✓ ${ms}ms · $discPart " +
                    "摘要模型[$okModel]$srcTag · 实测 $lastRes" +
                    if (imageResults.isEmpty()) "" else " · 图实测[${imageResults.joinToString(", ")}]"
            } else {
                "$siteKey: ✗ 试了${attempts.size}个模型全失败(最后 $lastModel) ${lastRes ?: "无响应"} " +
                    "· 发现: HTTP ${disc.httpCode ?: "-"} ${disc.err ?: ""}"
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            "$siteKey: ✗ ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 「检 测」追加段: 先测 tailscale, 通了再测 win/cat 网关、omni 生图模型与本地生图模型,
     * 并回填调度列表(channelOmniWin/Cat、channelPony/Qwen)。tailscale 不通返回 null, UI 不显示本段。
     */
    suspend fun testLocalChannels(): String? {
        if (!probeTailscale()) {
            LogUtils.d(TAG, "tailscale 不可达, 检测窗口不显示内网段")
            return null
        }
        probeOmniHosts()
        val sb = StringBuilder()
        sb.append("\n— tailscale 内网 —\n")
        sb.append("tailscale: ✓ 可达\n")
        for (name in listOf("win", "cat")) {
            val reachable = if (name == "cat") PicGenConfig.channelOmniCat else PicGenConfig.channelOmniWin
            sb.append("$name 网关: ")
            if (!reachable) {
                sb.append("✗ 未连接\n")
                continue
            }
            val host = PicGenChannels.OMNI_HOSTS.firstOrNull { it.name == name && it.base.contains("100.") }
                ?: PicGenChannels.OMNI_HOSTS.firstOrNull { it.name == name }
            val mbv = mbvAvailableHosts[name] != false
            val schnell = host?.let { probeModelsContains("${it.base}/v1/models", it.token, "flux.2-klein-4b") } == true
            //大模型对话实测：手机连上 tailscale 不代表网关可用，用与生图相同的 combo 真发一次 chat
            var chat = "✗ 网关无响应"
            chatHosts@ for (h in PicGenChannels.OMNI_HOSTS.filter { it.name == name }) {
                if (!probeReachable("${h.base}/v1/models")) continue
                for (m in PicGenChannels.PREFERRED_CHAT_COMBOS) {
                    val r = testChat(h.base, h.token, m)
                    if (r?.startsWith("✓") == true) {
                        chat = "$m $r"
                        break@chatHosts
                    }
                    chat = "✗ ${r ?: "超时"}"
                }
            }
            sb.append("✓ mybestvision=${if (mbv) "✓" else "✗"} schnell=${if (schnell) "✓" else "✗"} " +
                "大模型=$chat\n")
        }
        sb.append("本地生图 pony: ")
        sb.append(if (ponyActiveBase != null) "✓ $ponyActiveBase" else "✗")
        sb.append("\n本地生图 qwen: ")
        sb.append(if (qwenActiveBase != null) "✓ $qwenActiveBase" else "✗")
        return sb.toString()
    }

    /** 结果回调：cacheKey -> bitmap */
    @Volatile
    var onImageReady: ((cacheKey: String, bitmap: Bitmap, source: String) -> Unit)? = null

    @Volatile
    var onStatus: ((cacheKey: String, status: String) -> Unit)? = null

    /**
     * 翻页/加载后调用：重估任务集。
     * @param pages (stableKey, 生图文字) 列表。stableKey 由调用方给（阅读位置，横竖屏不变）。
     * 调用方负责把当前章剩余真实分页 + 后续页一并传入（实现全书预读）。
     */
    /**
     * 稀疏生成步长: 平均单页阅读耗时 / 平均单张生图耗时, 向上取整, 封顶 10。
     * 例: 10s/页 阅读, 70s/张 生图 → 每 7 页生成 1 张, 让阅读推进 7 页时正好有 1 张就绪。
     * 无耗时数据或生图足够快(≤阅读)时为 1(每页都生成)。
     * 2026-12-21: 生图耗时改用成功样本中位数(慢失败样本会把 G 抬到 58s → stride 被算成 7,
     * 实际成功只要 14~24s, 生成密度被压掉 3 倍, 就绪率上不去)
     */
    fun sparseStride(): Int {
        val readMs = avgReadMs()
        val genMs = successGenTimeMs().takeIf { it > 0 } ?: avgGenTimeMs()
        if (readMs <= 0 || genMs <= 0) return 1
        if (genMs <= readMs) return 1
        return ((genMs + readMs - 1) / readMs).toInt().coerceIn(1, 10)
    }

    // ---- 进化旋钮: 运行中可调的调度参数, 由进化控制器(LLM 辅助)按就绪率反馈自动调节 ----
    @Volatile var knobMaxConcurrent = MAX_CONCURRENT   //1..5 并发任务上限
    @Volatile var knobHorizonPad = 6                    //2..10 视界 = stride + pad
    @Volatile var knobFill = 1                          //0/1 空闲容量填充更远页
    @Volatile var knobBackoffSec = 60                   //20..120 失败退避(秒)

    // ---- 自修复状态: 连续多页 0 就绪时临时加大视界/并发, 回升后自动撤销 ----
    @Volatile private var starveBoost = 0
    @Volatile private var lastStarveAt = 0L

    /** 当前旋钮值快照(调试日志+LLM 输入用) */
    fun knobs(): String = "maxConcurrent=$knobMaxConcurrent horizonPad=$knobHorizonPad fill=$knobFill backoffSec=$knobBackoffSec"

    // ---- 进化控制器: 运行中把调度统计发给大模型, 由大模型调旋钮, 就绪率对比决定保留/回滚 ----
    //无 LLM 通道时退化为本地爬山: 就绪率降了回滚上一次调整, 升了保留并试探
    private var lastReadyRate = -1
    private var lastKnobs = ""

    /** 应用一组旋钮值(带范围钳制) */
    private fun applyKnobs(mc: Int, hp: Int, fill: Int, bs: Int) {
        knobMaxConcurrent = mc.coerceIn(1, MAX_CONCURRENT)
        knobHorizonPad = hp.coerceIn(2, 10)
        knobFill = fill.coerceIn(0, 1)
        knobBackoffSec = bs.coerceIn(20, 120)
    }

    private fun snapshotKnobs(): String = knobs()

    // ---- 内置改进库: 历史改进措施沉淀为运行时可执行的动作, 由诊断信号触发, LLM 参与选择 ----
    data class Diagnosis(
        val signal: String,     //诊断信号描述
        val facts: String       //支撑数据
    )

    /** 运行诊断: 从当前统计推导系统状态, 返回诊断列表(喂给 LLM 选处方) */
    private fun diagnose(): List<Diagnosis> {
        val out = ArrayList<Diagnosis>()
        val rate = avgReadyRate()
        val g = successGenTimeMs().takeIf { it > 0 } ?: avgGenTimeMs()
        //1. 慢性死亡渠道: omni host 模型平均耗时 >90s 仍参与(只诊断 omni——云端用户key渠道是兜底不许禁)
        for (up in listOf("win", "cat")) {
            val entry = modelTimes.entries.firstOrNull { it.key.startsWith("$up|") }
            val avg = entry?.let { synchronized(it.value) { if (it.value.isEmpty()) 0L else it.value.sum() / it.value.size } } ?: 0L
            if (avg > 90_000L && omniHostAlive(up)) out.add(Diagnosis("慢渠道活跃", "$up=${avg / 1000}s"))
        }
        //2. 生图远慢于翻页: 就绪率必然低
        if (g > 0 && g > avgReadMs() * 3) out.add(Diagnosis("生图远慢于翻页", "G=${g / 1000}s vs R=${avgReadMs() / 1000}s"))
        //3. 就绪率低迷
        if (rate in 0..30) out.add(Diagnosis("就绪率低", "$rate%(${readyScoresCount()}样本)"))
        //4. 失败页堆积
        if (lastFailAt.size >= 3) out.add(Diagnosis("失败页堆积", "${lastFailAt.size}页"))
        //5. 并发未用满
        if (jobs.size < knobMaxConcurrent - 1 && lastPages.count { !isReady(it.first) } > jobs.size) {
            out.add(Diagnosis("并发闲置", "jobs=${jobs.size}/${knobMaxConcurrent}"))
        }
        return out
    }

    /** 改进措施执行器: 按措施 ID 执行(全部来自历史成功改进, 参数带范围钳制) */
    private fun executeMeasure(id: String, arg: Int): String {
        return when (id) {
            "disableSlowHost" -> {           //R01: 慢渠道快速禁用
                //只作用于 omni 网关 host(win/cat)——agnes/sensenova/nim 是用户 key 云端兜底渠道,
                //不许此措施触碰(实测教训: LLM按诊断选措施后执行器按前缀匹配误杀了唯一稳定的agnes_user,
                //全部渠道被禁, 就绪率掉0); 且不许禁用最后活着的omni host
                val aliveBefore = listOf("win", "cat").filter { omniHostAlive(it) }
                var disabled = 0
                for (up in aliveBefore) {
                    val entry = modelTimes.entries.firstOrNull { it.key.startsWith("$up|") }
                    val avg = entry?.let { synchronized(it.value) { if (it.value.isEmpty()) 0L else it.value.sum() / it.value.size } } ?: 0L
                    if (avg > arg * 1000L && aliveBefore.size - disabled > 1) {
                        omniHostFailStreak[up] = OMNI_FAIL_STREAK_MAX
                        omniHostDisabledUntil[up] = System.currentTimeMillis() + OMNI_DISABLE_MS
                        disabled++
                    }
                }
                if (disabled > 0) "禁用>=${arg}s的慢渠道×$disabled" else "无>=${arg}s的慢渠道(保护兜底渠道)"
            }
            "extendHorizon" -> {             //扩大预取视界
                knobHorizonPad = (knobHorizonPad + arg).coerceIn(2, 10)
                "视界pad→${knobHorizonPad}"
            }
            "shrinkBackoff" -> {             //缩短失败退避加速补图
                knobBackoffSec = (knobBackoffSec - arg).coerceIn(20, 120)
                "退避→${knobBackoffSec}s"
            }
            "fillMore" -> {                  //已废弃: 容量填充会为迟到页烧模型调用, 现由通用图接管
                "容量填充已由通用图接管"
            }
            "raiseConcurrent" -> {           //提并发
                knobMaxConcurrent = (knobMaxConcurrent + arg).coerceIn(1, MAX_CONCURRENT)
                "并发→${knobMaxConcurrent}"
            }
            else -> "未知措施$id"
        }
    }

    /**
     * 进化一步(每 3 分钟由循环调用):
     * 1. 有就绪率样本时, 与上次对比: 变差 → 回滚上一组旋钮
     * 2. 诊断当前系统状态 → 连同旋钮/统计发给 LLM
     * 3. LLM 输出: 旋钮调参 JSON + 从内置改进库选择措施
     * 4. 执行; LLM 不可用 → 按诊断信号本地执行默认处方
     */
    private suspend fun evolveStep() {
        val rate = avgReadyRate()
        val diags = diagnose()
        val diagText = if (diags.isEmpty()) "无异常" else diags.joinToString("; ") { "${it.signal}(${it.facts})" }

        // ---- 第一层: 策略自进化(StrategyEvolver, 独立策略库+A/B评估) ----
        //优先于 LLM: 策略库记录了本环境实测最优参数组合, 重启即复用;
        //LLM 咨询继续作为第二层记录(诊断+运行数据+回答进进化日志, 供 ZCode 分析)
        try {
            val next = StrategyEvolver.evolve(rate, diagText)
            if (next != null) {
                applyKnobs(next.maxConcurrent, next.horizonPad, next.fill, next.backoffSec)
                lastKnobs = snapshotKnobs()
                evoLog("进化应用: 策略库[${next.key()}] (就绪率$rate%, 诊断[$diagText])")
                LogUtils.d(TAG, "进化: 策略库应用 ${next.key()} (就绪率$rate%)")
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }

        // ---- 第二层: LLM 咨询(记录为主, 措施仍可执行) ----
        lastReadyRate = rate
        val models = modelTimes.entries.take(6).joinToString(", ") { (k, q) ->
            val avg = synchronized(q) { if (q.isEmpty()) 0L else q.sum() / q.size }
            "$k=${avg / 1000}s"
        }
        val prompt = """你是移动阅读应用的图片预取调度优化器。根据诊断和运行数据, 输出改进措施。
当前参数: ${knobs()}
诊断: $diagText
运行数据: 就绪率=$rate%, 平均阅读=${avgReadMs() / 1000}s/页, 平均生图=${avgGenTimeMs() / 1000}s/张, 模型耗时[$models], 失败页${lastFailAt.size}个, 进行中${jobs.size}任务
可用措施: disableSlowHost(禁用慢渠道, arg=耗时阈值秒), extendHorizon(扩大视界, arg=页数), shrinkBackoff(缩短退避, arg=秒), fillMore(开容量填充), raiseConcurrent(提并发, arg=数量)
输出一行 JSON: {"maxConcurrent":N,"horizonPad":N,"fill":0或1,"backoffSec":N,"measures":[{"id":"措施名","arg":N}]}"""
        var applied = false
        try {
            val resp = chatRace(prompt)
            if (resp != null) {
                evoLog("LLM 咨询: 诊断[$diagText] → 回答: ${resp.take(500)}")
                //剥 Markdown 代码块围栏(LLM 常包裹 ```json ... ```); 围栏文字在 { 之前不影响提取
                val cleaned = resp.replace("```", "")
                //嵌套花括号的安全提取: 找第一个 '{' 起到与之配平的 '}'(LLM 回答可能含 measures 数组,
                //原 \{[^}]*\} 在嵌套处截断导致解析失败静默落本地处方)
                val jsonStr = run {
                    val start = cleaned.indexOf('{')
                    if (start < 0) null else {
                        var depth = 0
                        var end = -1
                        for (i in start until cleaned.length) {
                            when (cleaned[i]) {
                                '{' -> depth++
                                '}' -> { depth--; if (depth == 0) { end = i; break } }
                            }
                        }
                        if (end > start) cleaned.substring(start, end + 1) else null
                    }
                }
                if (jsonStr != null) {
                    val obj = parseJson(jsonStr)
                    if (obj != null) {
                        val mc = runCatching { obj.get("maxConcurrent")?.asInt }.getOrNull() ?: knobMaxConcurrent
                        val hp = runCatching { obj.get("horizonPad")?.asInt }.getOrNull() ?: knobHorizonPad
                        val fl = runCatching { obj.get("fill")?.asInt }.getOrNull() ?: knobFill
                        val bs = runCatching { obj.get("backoffSec")?.asInt }.getOrNull() ?: knobBackoffSec
                        lastKnobs = snapshotKnobs()
                        applyKnobs(mc, hp, fl, bs)
                        //执行改进库措施
                        val results = ArrayList<String>()
                        obj.safeArr("measures")?.forEach { el ->
                            val m = runCatching { el.asJsonObject }.getOrNull() ?: return@forEach
                            val id = runCatching { m.get("id")?.asString }.getOrNull() ?: return@forEach
                            val arg = runCatching { m.get("arg")?.asInt }.getOrNull() ?: 0
                            results.add(executeMeasure(id, arg))
                        }
                        applied = true
                        LogUtils.d(TAG, "进化: LLM诊断调参 ${knobs()} + 措施[${results.joinToString(",")}](就绪率$rate%)")
                        evoLog("进化应用: LLM调参 ${knobs()} + 措施[${results.joinToString(",")}](就绪率$rate%)")
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
        if (!applied) {
            //LLM 不可用: 按诊断信号执行本地默认处方
            lastKnobs = snapshotKnobs()
            val done = ArrayList<String>()
            for (d in diags) {
                when (d.signal) {
                    "慢渠道活跃" -> done.add(executeMeasure("disableSlowHost", 90))
                    "就绪率低" -> { done.add(executeMeasure("extendHorizon", 2)); done.add(executeMeasure("shrinkBackoff", 15)) }
                    "失败页堆积" -> done.add(executeMeasure("shrinkBackoff", 15))
                    "并发闲置" -> done.add(executeMeasure("raiseConcurrent", 1))
                    "生图远慢于翻页" -> done.add(executeMeasure("fillMore", 0))
                }
            }
            if (done.isEmpty()) {
                applyKnobs(
                    knobMaxConcurrent + listOf(-1, 0, 1).random(),
                    knobHorizonPad + listOf(-1, 0, 1).random(),
                    knobFill,
                    knobBackoffSec + listOf(-10, 0, 10).random()
                )
                done.add("爬山试探 ${knobs()}")
            }
            LogUtils.d(TAG, "进化: 本地处方[${done.joinToString(",")}](就绪率$rate%)")
            evoLog("进化应用: 本地处方[${done.joinToString(",")}](就绪率$rate%)")
        }
    }

    private const val EVO_POLL_MS = 15_000L       //进化循环小步轮询间隔
    private const val EVO_INTERVAL_MS = 180_000L  //进化一轮的实际间隔(3 分钟)

    private fun startEvolutionLoop() {
        LogUtils.d(TAG, "进化循环: 已启动(每3分钟一轮)")
        autoScope.launch {
            //用 15s 小步累加代替一次 delay(180s): 实测在部分机型上单个长 delay 的续体
            //迟迟不恢复(20s 能准点跑, 180s 十分钟都不 tick), 累加式不受影响
            var waitedMs = 0L
            while (true) {
                kotlinx.coroutines.delay(EVO_POLL_MS)
                waitedMs += EVO_POLL_MS
                if (waitedMs < EVO_INTERVAL_MS) continue
                waitedMs = 0L
                //整轮兜住: 统计/进化任一环抛异常都会让这个 while 协程静默死掉 →
                //之后再也 不调参、不写日志(自改进停摆, 且日志里看不出原因)
                try {
                    if (!PicGenConfig.windowShow) {
                        LogUtils.d(TAG, "进化tick: 图片窗已关, 跳过")
                        continue
                    }
                    LogUtils.d(
                        TAG, "进化tick: 就绪率=${avgReadyRate()}% 样本=${readyScoresCount()} " +
                            "视界=${prefetchHorizon()}页 自修复+${starveBoost}页"
                    )
                    evoSnapshot()
                    if (readyScoresCount() < 5) continue  //样本不足不调
                    evolveStep()
                    saveStats()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtils.d(TAG, "进化循环异常: ${e.message}")
                    evoLog("进化循环异常: ${e.message}")
                }
            }
        }
    }

    private fun readyScoresCount(): Int = synchronized(readyScores) { readyScores.size }

    /** 最近 20 页得分分布: 100/50/25/0 各几页(判断是"没生成"还是"生成晚") */
    private fun scoreHistogram(): String = synchronized(readyScores) {
        listOf(100f, 50f, 25f, 0f).joinToString("/") { s -> readyScores.count { it == s }.toString() }
    }

    // ---- 进化日志: 运行数据+LLM 咨询结果持久化, 供外部工具(adb)读取分析 ----
    //写在 external files dir(adb 可直接 pull): /sdcard/Android/data/io.legado.app.debug/files/picgen_evolution.log
    //按天滚动保留最近 1MB; ZCode 定时读取用于整体改进
    private val evoLogFile: File by lazy {
        File(appCtx.getExternalFilesDir(null) ?: appCtx.filesDir, "picgen_evolution.log").apply {
            parentFile?.mkdirs()
        }
    }

    /** 追加一条进化日志(统计快照+LLM 输出/发现) */
    private fun evoLog(entry: String) {
        try {
            if (evoLogFile.length() > 1_000_000L) {
                evoLogFile.delete()  //超 1MB 清空重来(按需保留近期)
            }
            evoLogFile.appendText(
                "[${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $entry\n"
            )
        } catch (e: Exception) {
            //外部存储不可用静默跳过
        }
    }

    /** 周期统计快照写入进化日志(每 10 分钟与进化循环同步) */
    private fun evoSnapshot() {
        val rate = avgReadyRate()
        val models = modelTimes.entries.take(8).joinToString(", ") { (k, q) ->
            val avg = synchronized(q) { if (q.isEmpty()) 0L else q.sum() / q.size }
            "$k=${avg / 1000}s(n${q.size})"
        }
        val fails = lastFailAt.entries.joinToString(", ") { (k, v) ->
            "距上次失败${(System.currentTimeMillis() - v) / 1000}s"
        }
        evoLog(
            "统计: 就绪率=$rate%(${readyScoresCount()}样本) R=${avgReadMs() / 1000}s/页 G=${avgGenTimeMs() / 1000}s/张 " +
                "视界=${prefetchHorizon()}页 旋钮[${knobs()}] size=$dynamicSizePx\n" +
                "  得分[100/50/25/0]=${scoreHistogram()} 队列[${queueStats()}] 自修复+${starveBoost}页\n" +
                "  模型耗时: $models\n" +
                "  失败页: ${lastFailAt.size}个($fails)"
        )
    }

    // ---- 就绪率统计: 图片是否在阅读时间内出现(100/50/25/0 四档) ----
    //翻页时结算上一页: 翻到瞬间已就绪=100%; 读完一半前出现=50%;
    //一半后出现=25%; 读完也没出现=0。滑动窗口最近 20 页, 显示在图片窗口左上角
    private val readyScores = ArrayDeque<Float>(20)
    private var scoreKey: String? = null      //正在阅读的页 key
    private var scoreShownAt = 0L              //该页图片就绪时刻(0=未就绪)
    private var scoreReadyAtShow = false       //翻到该页瞬间图片是否已就绪

    /** 翻页时调用: 结算上一页得分(用翻页间隔=阅读时长), 开始记录新页 */
    fun onPageTurned(currentKey: String?, readMs: Long) {
        //结算上一页: 阅读时长取本页翻页间隔(与 recordPageRead 同源)
        //读者停留超 5 分钟不算阅读(样本会污染就绪率窗口, 冻结诊断)
        val prevKey = scoreKey
        if (prevKey != null && readMs > 0 && readMs <= 5 * 60_000L) {
            val now = System.currentTimeMillis()
            val score = when {
                scoreReadyAtShow -> 100f                    //翻到瞬间已有图
                scoreShownAt > 0L -> {
                    //图中途出现: 阅读时长一半之前=50, 之后=25
                    if (now - scoreShownAt <= readMs / 2) 50f else 25f
                }
                isReady(prevKey) -> 50f                      //结算时才发现已就绪(回调错过)
                else -> 0f                                  //读完也没出现
            }
            synchronized(readyScores) {
                readyScores.addLast(score)
                if (readyScores.size > 20) readyScores.removeFirst()
            }
        }
        //开始记录新页
        scoreKey = currentKey
        scoreReadyAtShow = currentKey != null && isReady(currentKey)
        scoreShownAt = if (scoreReadyAtShow) System.currentTimeMillis() else 0L
        selfRepairAfterSettle()
    }

    /**
     * 自修复: 连续 5 页 0 就绪 → 视界 +4 页、并发拉满、开容量填充, 并立刻补一轮调度;
     * 就绪率回升(近 4 页里 2 页 ≥50)自动撤销。原来的进化控制器 3 分钟才调一次,
     * 慢渠道下读者前 20 页全 0 而参数还没变——这里按页反馈, 一轮内就介入。
     */
    private fun selfRepairAfterSettle() {
        val rates = synchronized(readyScores) { readyScores.toList() }
        if (rates.size < 5) return
        val now = System.currentTimeMillis()
        //分级介入(2026-12-21): 连续5页0%仍用大加成; 近5页均值<50%用小加成——
        //原来只在全 0 时介入, 46% 的低就绪率完全无人管(用户实测"不好用了")
        val last5 = rates.takeLast(5)
        val avg5 = last5.sum() / last5.size
        if (starveBoost == 0 && now - lastStarveAt > 60_000L) {
            if (last5.all { it <= 0f }) {
                starveBoost = 4
                lastStarveAt = now
                applyKnobs(MAX_CONCURRENT, knobHorizonPad, 1, knobBackoffSec)
                evoLog(
                    "自修复: 连续5页就绪0% → 视界+4页(${prefetchHorizon()}页)/并发$knobMaxConcurrent/填充开; " +
                        "队列[${queueStats()}] G=${avgGenTimeMs() / 1000}s R=${avgReadMs() / 1000}s"
                )
                genScope.launch { prefetchPass() }
                return
            }
            if (avg5 < 50f && last5.all { it < 100f }) {
                //低就绪小加成: 只扩视界 2 页, 不动并发(避免过度反应)
                starveBoost = 2
                lastStarveAt = now
                evoLog(
                    "自修复(轻度): 近5页均值${avg5}% <50% → 视界+2页(${prefetchHorizon()}页); " +
                        "队列[${queueStats()}] G=${avgGenTimeMs() / 1000}s R=${avgReadMs() / 1000}s"
                )
                genScope.launch { prefetchPass() }
                return
            }
        }
        if (starveBoost > 0 && rates.takeLast(4).count { it >= 50f } >= 2) {
            starveBoost = 0
            evoLog("自修复恢复: 就绪率回升${avgReadyRate()}%, 视界回落${prefetchHorizon()}页")
        }
    }

    /** 图片就绪回调时调用: 记录当前页图片出现时刻 */
    fun onImageShown(cacheKey: String) {
        if (cacheKey == scoreKey && scoreShownAt == 0L) {
            scoreShownAt = System.currentTimeMillis()
        }
    }

    /** 最近 20 页平均就绪率(0~100), 供图片窗口左上角显示 */
    fun avgReadyRate(): Int = synchronized(readyScores) {
        if (readyScores.isEmpty()) -1 else (readyScores.sum() / readyScores.size).toInt()
    }
    //R = 最近10次翻页间隔中位数(阅读速度); G = 最近6次生图耗时中位数(生图速度)
    //页在距离 d 处, 读者预计 d×R 后到达; 截止判据: 预计就绪时间(G×排队系数) ≤ d×R
    //无数据时 R/G 用保守默认值, 随记录积累自动收敛到真实节奏
    private var lastPages: List<Pair<String, String>> = emptyList()
    private val lastFailAt = ConcurrentHashMap<String, Long>()
    private val lastFailBackoff = ConcurrentHashMap<String, Long>()  //页级指数退避(重排风暴防烧超时)
    private const val RETRY_BACKOFF_MS = 60_000L
    private const val DEFAULT_READ_MS = 8_000L
    private const val DEFAULT_GEN_MS = 30_000L

    // ---- 预测性跳过 + 通用图 ----
    //视界内判定"来不及就绪"的页: 不再打模型(省调用), 显示层改上通用图。
    //例: R=6s/页, G=20s/张 → 一分钟读10页只来得及生成3张, 其余7张原来照样排队
    //生成(读者早翻过去了, 白烧调用)——现在直接标 miss, 共用一张通用图
    private val predictedMiss = ConcurrentHashMap<String, Boolean>()
    @Volatile private var curPageSince = 0L    //当前页开始展示时刻(驻留升级判据)
    @Volatile private var prevPages: List<Pair<String, String>> = emptyList()  //上一轮可见页(通用图取"前文")
    private val genericJobMutex = Mutex()     //通用图单飞: 同刻最多一张在生成

    /** UI: 取某页的通用图(未预测 miss 或未就绪返回 null) */
    fun genericBitmapFor(cacheKey: String): Bitmap? {
        //1.3.38: 不再要求 isPredictedMiss(标记在翻页时被 retainAll 清掉)——
        //本页真图未就绪时, 只要本段通用图存在就直接顶上, 真图 onImageReady 再覆盖。
        //原逻辑: 翻走再翻回 → 标记没了 → 通用图取不到 → 转圈重新生成(用户实测"退回丢图")
        val gkey = genericKeyFor(cacheKey) ?: return null
        return cachedBitmap(gkey)
    }

    /** UI: 通用图诊断信息 */
    fun genericInfoFor(cacheKey: String): String? {
        val gkey = genericKeyFor(cacheKey) ?: return null
        return genInfoCache[gkey] ?: "通用图(本段共用, 预测来不及单独生成)"
    }
    private const val GENERIC_SPAN_CHARS = 18_000  //≈30页换一段通用图

    /** 滑动窗口中位数(比均值抗离群: 停留一页10分钟/渠道超时不会把节奏估计拖飞) */
    private fun medianOf(q: ArrayDeque<Long>): Long {
        if (q.isEmpty()) return 0L
        val s = q.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** 预取视界(页数): 步长+pad(旋钮)+自修复加成, 随 R/G 实时变化, 封顶 24 */
    fun prefetchHorizon(): Int {
        val stride = sparseStride()
        //自修复期额外加 4 页: 连续 0 就绪说明生图入场太晚(单调大 G 时), 先把视界撑开
        return (stride + knobHorizonPad + starveBoost).coerceIn(6, 24)
    }

    /** 队列诊断: 任务集里 已就绪/在途/退避 分布, 用来解释就绪率(进化日志) */
    fun queueStats(): String {
        val now = System.currentTimeMillis()
        val pages = lastPages
        val ready = pages.count { isReady(it.first) }
        val backoff = pages.count { now - (lastFailAt[it.first] ?: 0L) < knobBackoffSec * 1000L }
        return "pages=${pages.size} ready=$ready jobs=${jobs.size}/$knobMaxConcurrent backoff=$backoff"
    }

    //上一轮可见页 key: 翻页时上一轮的在途任务保留至完成(翻回时直接命中缓存, 不重头生成)
    @Volatile
    private var prevVisibleKeys: Set<String> = emptySet()

    //自修复: 换书时清空 20 页就绪率窗口/自修复状态(由 ReadBookViewModel 在真正换书时调用)
    fun resetReadyScores(reason: String) {
        synchronized(readyScores) { readyScores.clear() }
        scoreKey = null
        scoreShownAt = 0L
        scoreReadyAtShow = false
        starveBoost = 0
        lastStarveAt = 0L
        evoLog("就绪率窗口清零($reason)")
    }

    fun onVisiblePagesChanged(pages: List<Pair<String, String>>) {
        if (!PicGenConfig.windowShow) return
        //换页: 新一页开始展示(驻留计时起点), 上一轮页文本转存(通用图取"前文")
        curPageSince = System.currentTimeMillis()
        prevPages = lastPages
        //所有可见页 key(含短文本页): 用于任务取消判断, 避免误取消当前页的生成任务
        val allKeys = pages.filter { it.second.isNotBlank() }.map { it.first }.toSet()
        val cleaned = pages.filter { it.second.isNotBlank() }
            .map { (key, text) -> key to text }
            .filter { it.second.length >= 20 }
        if (cleaned.isEmpty() && allKeys.isEmpty()) return
        lastPages = if (cleaned.isNotEmpty()) cleaned else pages.filter { it.second.isNotBlank() }.map { it.first to it.second }
        //predictedMiss 只对可见页有意义, 翻走的页清掉(防集合无限膨胀)
        if (predictedMiss.isNotEmpty()) {
            val visible = lastPages.map { it.first }.toHashSet()
            predictedMiss.keys.retainAll { it in visible }
        }
        val scheduleAspect = windowAspectTag()
        genScope.launch {
            if (windowAspectTag() != scheduleAspect) return@launch
            //diff：停掉不再需要的任务。上一轮可见页的在途任务保留至完成——
            //翻页后上一页的图可能马上被翻回看, 取消等于浪费已投入的生图算力(翻回时转圈重生成)
            //1.3.37: 任务集(整章预读)内的在途任务一律保留——空闲填充排的远页任务就是
            //"为还没读到的页备图", 在 lastPages 范围内不该被 diff 取消
            val keep = allKeys + prevVisibleKeys + lastPages.map { it.first }
            jobsMutex.withLock {
                val toCancel = jobs.filterKeys { it !in keep }
                toCancel.values.forEach { it.cancel() }
                toCancel.keys.forEach { jobs.remove(it) }
            }
            if (windowAspectTag() != scheduleAspect) return@launch
            prevVisibleKeys = allKeys
            //动态分辨率：综合 就绪度 + 近期生图耗时 决策
            dynamicSizePx = fitWindowSize(decideSize(allKeys))
            prefetchPass()
        }
    }

    /**
     * 一轮预取调度（翻页时 + 每 10s 周期各跑一轮）:
     * 第一优先: 当前页/下一页必生成(读者正在看/马上看)
     * 第二优先: 截止时间内能就绪的页, 按距离升序排队; 来不及的标 predictedMiss 走通用图
     * 失败退避(60s)期内的页跳过, 退避满自动重排(即失败页自动补图)
     */
    private suspend fun prefetchPass() {
        //唯一的调度闸: 图片窗关了就不再排任何生图任务。
        //原来只有 10s 周期循环查了 windowShow, 但翻页自修复(starveBoost)和
        //onNetworkChanged 也直接调这里 → 关掉图片窗后翻几页仍会打大模型(用户实测)
        if (!PicGenConfig.windowShow) return
        val pages = lastPages
        if (pages.isEmpty()) return
        //排版位移复用先行: 改边距/字号后整章 key 全变, 先把老图搬进新 key,
        //下面的 isReady 判定就会全部命中, 不再打模型(见 reuseShiftedCaches)
        runCatching { reuseShiftedCaches() }
        val R = avgReadMs().takeIf { it > 0 } ?: DEFAULT_READ_MS
        //G 优先成功样本中位数(失败样本会把 G 抬到 58s+, 截止窗收缩到 8 页外全不排)
        val G = successGenTimeMs().takeIf { it > 0 } ?: avgGenTimeMs().takeIf { it > 0 } ?: DEFAULT_GEN_MS
        val now = System.currentTimeMillis()
        var scheduled = 0
        var skipped = 0
        var ready = 0
        var active = jobs.size
        curPageSince = if (curPageSince <= 0L) now else curPageSince

        //排序辅助: 页距离 i(0=当前页), 截止判据
        //2026-12-21 重写: ① g 用成功样本中位数(同 sparseStride 原因, 慢失败样本污染 G);
        //② 队列等待不再按 active×g/2 全额估——并发下在途任务是同时跑的, 每个按
        //  g/4 估剩余等待即可; 原来 4 在途×58s/2=174s 把几乎所有远页判成"来不及"标 miss
        fun deadlineOk(dist: Int, active: Int): Boolean {
            val g = successGenTimeMs().takeIf { it > 0 } ?: G
            val queueWait = active.coerceAtLeast(0) * g / 4
            val readyIn = queueWait + g
            return readyIn <= dist * R
        }

        //第一优先: 当前页 + 下一页——当前页无视并发限制强制调度(用户正在看这页)
        for (i in 0..1.coerceAtMost(pages.size - 1)) {
            val (key, text) = pages[i]
            if (isReady(key)) { ready++; continue }
            if (jobs.containsKey(key)) continue
            //当前页退避封顶 20s: 用户正盯着这页, 瞬时失败要尽快重试(全局退避最长 5min 太久)
            val backoff = if (i == 0) 20_000L else (lastFailBackoff[key] ?: knobBackoffSec * 1000L)
            if (now - (lastFailAt[key] ?: 0L) < backoff) continue
            if (i > 0 && active >= knobMaxConcurrent) break  //下一页及以后受并发限制; 当前页(i=0)强制排
            genFor(key, text); active++; scheduled++
        }
        //第二优先: 截止时间内能就绪的页(距离升序)。
        //来不及就绪的页: 不排生图(省模型调用), 标记 predictedMiss → 显示层上通用图。
        //原来这些页照样进队列"迟到也生成", 读者早翻过去了, 纯烧调用次数。
        //驻留升级(自适应): 读者停在本页超过 2×R(在慢慢看/停读)时, 取消 miss 标记
        //并补排本页——停留时间越长, "来得及"的判断越宽, 图最终必出
        val dwellMs = now - curPageSince
        val dwellBoost = dwellMs >= 2 * R
        //驻留越久升级范围越大: 2×R 解锁 3 页, 之后每多 1×R 解锁 2 页, 封顶视界——
        //停读时把整段视界全排真图, 用户回来翻页全是命中
        val dwellReach = if (!dwellBoost) 0
            else (3 + 2 * ((dwellMs - 2 * R) / R)).toInt().coerceAtMost(pages.size - 1)
        for ((i, page) in pages.withIndex()) {
            if (i <= 1) continue
            val key = page.first
            val text = page.second
            if (isReady(key)) { predictedMiss.remove(key); continue }
            if (jobs.containsKey(key)) continue
            if (now - (lastFailAt[key] ?: 0L) < (lastFailBackoff[key] ?: knobBackoffSec * 1000L)) continue
            //满载不打断标记: 当前页强制调度常把并发顶满, break 会让 miss 标记永远打不上,
            //通用图路径随之失效(实测日志: 快速翻页10轮 预测miss一直为0)。满载的页直接标 miss,
            //下轮 10s 调度槽位空出时 deadlineOk 的会重排并摘掉标记
            if (active >= knobMaxConcurrent) { predictedMiss[key] = true; skipped++; continue }
            if (deadlineOk(i, active)) {
                predictedMiss.remove(key)
                genFor(key, text); active++; scheduled++
            } else if (dwellBoost && i <= dwellReach) {
                //驻留升级: 距离判断可能过时(读者停着, 没在按 R 的节奏翻), 停多久排多远
                predictedMiss.remove(key)
                genFor(key, text); active++; scheduled++
            } else {
                predictedMiss[key] = true
                skipped++
            }
        }
        //空闲容量填充: deadlineOk 之外的更远页, 只要有空闲并发槽就排上。
        //旧版担心"迟到的图浪费一次模型调用"而删掉——但用户就绪率优先:
        //生成的图都会落缓存, 同一 key 下次到页直接命中; 读者驻留/停读时
        //槽位闲着也是闲着, 宁可多备图也不让翻页转圈。仅在 knobFill 开时启用。
        if (knobFill == 1) {
            for ((i, page) in pages.withIndex()) {
                if (active >= knobMaxConcurrent) break
                if (i <= 1) continue
                val key = page.first
                val text = page.second
                if (isReady(key)) { predictedMiss.remove(key); continue }
                if (jobs.containsKey(key)) continue
                if (now - (lastFailAt[key] ?: 0L) < (lastFailBackoff[key] ?: knobBackoffSec * 1000L)) continue
                predictedMiss.remove(key)
                genFor(key, text); active++; scheduled++
            }
        }
        //只在预测到有 miss 页且通用图缺失时, 补一张通用图
        if (predictedMiss.isNotEmpty() && pages.any { predictedMiss[it.first] == true }) {
            scheduleGenericIfMissing(pages)
        }
        if (scheduled > 0 || ready > 0 || skipped > 0) {
            LogUtils.d(TAG, "预取调度: 新排$scheduled 已就绪$ready 预测miss走通用图$skipped " +
                "(R=${R / 1000}s/页 G=${G / 1000}s/张 视界=${prefetchHorizon()}页 并发$active/${knobMaxConcurrent} size=$dynamicSizePx)")
        }
    }

    /** 某页图片是否已就绪（内存缓存或磁盘缓存） */
    private fun isReady(cacheKey: String): Boolean {
        if (memCache.get(cacheKey) != null) return true
        return File(cacheDir, "$cacheKey.png").exists()
    }

    /** 撤掉某页在途的生图任务(缓存已被认领复用时调用, 免得白打模型) */
    fun cancelGenJob(cacheKey: String) {
        scope.launch { jobsMutex.withLock { jobs.remove(cacheKey) }?.cancel() }
    }

    // ---- 通用图: 一段(~30页)共用一张, 前后页文本汇聚成提示词, 每几十页自动换新 ----

    /** 某页 key 是否被预测为"来不及生成"→ 显示层应改上通用图 */
    fun isPredictedMiss(cacheKey: String): Boolean = predictedMiss[cacheKey] == true

    /** 当前段通用图 key: 页 key 形如 "b{hash}-c{ch}@p{pos}", 段号=pos/GENERIC_SPAN_CHARS */
    fun genericKeyFor(cacheKey: String): String? {
        //页 key 必须带书前缀(老 key 无前缀跳过, 通用图只在本书内复用)
        val m = Regex("^b[0-9a-z]+-c(\\d+)@p(\\d+)$").find(cacheKey) ?: return null
        val ch = m.groupValues[1]
        val pos = m.groupValues[2].toLongOrNull() ?: return null
        return "generic${cacheKey.substringBefore("-c")}-c${ch}@g${pos / GENERIC_SPAN_CHARS}"
    }

    /** 预测 miss 页存在且通用图缺失 → 单飞补一张(不占预取并发, 失败静默下轮再试) */
    private fun scheduleGenericIfMissing(pages: List<Pair<String, String>>) {
        val pageKeys = pages.map { it.first }
        //只对被标 miss 的页取段 key(它就是读者要到达却来不及生成的页)
        val gkey = pageKeys.firstOrNull { predictedMiss[it] == true }?.let { genericKeyFor(it) } ?: return
        if (isReady(gkey)) return
        val genericAspect = windowAspectTag()
        genScope.launch {
            if (!genericJobMutex.tryLock()) return@launch  //同刻只允许一张在生成
            try {
                if (isReady(gkey)) return@launch            //锁间隙内别的协程可能已补上
                //段文本: 前一轮可见页 + 本轮, 前后覆盖≈20页
                val texts = (prevPages + pages).map { it.second }.filter { it.isNotBlank() }
                val merged = texts.joinToString("\n").take(6_000)
                if (merged.length < 200) return@launch
                val gPrompt = PromptBuilder.buildFallbackPrompt(merged) +
                    ", wide establishing shot, general atmosphere of the scene, single image only, no text"
                status(pageKeys.first(), "通用图生成中…")
                val t0 = System.currentTimeMillis()
                val (bytes, source) = generateImage(gPrompt)
                if (windowAspectTag() != genericAspect) return@launch
                if (isBlackImage(bytes)) throw IllegalStateException("通用图全黑")
                recordSuccess(System.currentTimeMillis() - t0, "generic")
                val bmp = decodeBytes(bytes) ?: throw IllegalStateException("图片解码失败")
                File(cacheDir, "$gkey.png").writeBytes(bytes)
                memCache.put(gkey, bmp)
                genInfoCache[gkey] = "$source(generic)\n${gPrompt.take(400)}"
                LogUtils.d(TAG, "通用图就绪: $gkey (${texts.size}页文本汇聚)")
                //通用图就绪: 告诉显示层当前 miss 页可刷新
                withContext(Dispatchers.Main + NonCancellable) {
                    onStatus?.invoke(pageKeys.first(), "通用图已更新")
                }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    LogUtils.d(TAG, "通用图失败: ${e.message}")
                }
            } finally {
                genericJobMutex.unlock()
            }
        }
    }

    // ---- 生图耗时统计（全局滑动窗口，最近 6 次）----
    private val genTimes = ArrayDeque<Long>(6)
    private val genTimesMutex = Any()

    //按组合(base|token) 记录的最近 10 次生图耗时：用于估计该组合出图速度
    private val comboTimes = ConcurrentHashMap<String, ArrayDeque<Long>>()

    //最近 10 次翻页间隔（单页阅读耗时）：若用户看一页比生成一页还快 → 降分辨率
    private val readTimes = ArrayDeque<Long>(10)
    private val readTimesMutex = Any()

    /** 记录一次生图耗时（毫秒），source 形如 "model@site" */
    private fun recordGenTime(ms: Long, @Suppress("UNUSED_PARAMETER") source: String) {
        synchronized(genTimesMutex) {
            genTimes.addLast(ms)
            if (genTimes.size > 6) genTimes.removeFirst()
        }
        LogUtils.d(TAG, "gen time: ${ms}ms via $source size=$dynamicSizePx")
    }

    /** 记录一次成功生图耗时(截止判据专用, 不掺失败样本) */
    private fun recordSuccess(ms: Long, source: String) {
        recordGenTime(ms, source)
        recordSuccessGenTime(ms)
    }

    /** 按组合记录最近 10 次耗时（base+token 维度，竞速各组合在 imageOpenai/localTxt2Img 成功处调用） */
    private fun recordComboTime(base: String, token: String, ms: Long) {
        val key = "$base|${token.takeLast(8)}"
        val q = comboTimes.getOrPut(key) { ArrayDeque(10) }
        synchronized(q) {
            q.addLast(ms)
            if (q.size > 10) q.removeFirst()
        }
    }

    /** 某组合最近 10 次平均耗时，无样本返回 0 */
    fun avgComboTimeMs(base: String, token: String): Long {
        val q = comboTimes["$base|${token.takeLast(8)}"] ?: return 0L
        synchronized(q) {
            if (q.isEmpty()) return 0L
            return q.sum() / q.size
        }
    }

    /** 记录一次翻页间隔（单页阅读耗时），供分辨率决策 */
    fun recordPageRead(ms: Long) {
        if (ms <= 0 || ms > 60 * 60_000L) return
        synchronized(readTimesMutex) {
            readTimes.addLast(ms)
            if (readTimes.size > 10) readTimes.removeFirst()
        }
        saveStats()
    }

    /** 用户最近 10 次单页阅读耗时中位数，无样本返回 0(自适应: 驻留/走神样本不拖飞节奏) */
    fun avgReadMs(): Long = synchronized(readTimesMutex) { medianOf(readTimes) }

    // ---- 模型级调度：每(base, model) 最近 5 次生图耗时 → ETA 排序, 最快模型优先占用并发闸 ----
    private val modelTimes = ConcurrentHashMap<String, ArrayDeque<Long>>() //key "base|model"
    private val modelSampleAt = ConcurrentHashMap<String, Long>()          //key 最新样本时间戳(数据新鲜度)
    private const val ETA_UNKNOWN_MS = 60_000L  //无实测数据模型的预估耗时(排在已知快模型之后)

    data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    /** 记录一次(base, model)生图耗时(成功/真实慢失败都记, 秒回失败由调用方过滤) */
    private fun recordModelTime(base: String, model: String, ms: Long) {
        val key = "$base|$model"
        modelSampleAt[key] = System.currentTimeMillis()
        val q = modelTimes.getOrPut(key) { ArrayDeque(5) }
        synchronized(q) {
            //样本过期: 同渠道出现明显更快的新样本时, 丢弃旧的超时样本——
            //服务重启后历史慢样本(实测 532s×5)还会陪跑禁用好渠道数轮, 保护误触发
            if (ms < 30_000L) {
                val it = q.iterator()
                while (it.hasNext()) {
                    if (it.next() > 90_000L) it.remove()
                }
            }
            q.addLast(ms)
            if (q.size > 5) q.removeFirst()
        }
        saveStats()
    }

    /** (base, model) 最近平均生图耗时，无样本返回 0 */
    private fun avgModelTimeMs(base: String, model: String): Long {
        val q = modelTimes["$base|$model"] ?: return 0L
        synchronized(q) {
            if (q.isEmpty()) return 0L
            return q.sum() / q.size
        }
    }

    /** 该服务器上实测最快的模型；全部无数据时按 seed 轮换(保证都能被采样) */
    private fun fastestModel(base: String, models: List<String>, seed: Int): String {
        if (models.isEmpty()) return ""
        val known = models.map { it to avgModelTimeMs(base, it) }.filter { it.second > 0 }
        return if (known.isNotEmpty()) {
            //同速差异小(<1s)时轮换, 避免永远打同一个模型
            val best = known.minByOrNull { it.second }!!
            if (known.size > 1 && best.second - (known.maxByOrNull { it.second }!!.second) < 1_000L) {
                models[seed % models.size]
            } else best.first
        } else models[seed % models.size]
    }

    // ---- 统计持久化: 模型耗时/阅读速度 跨启动保留(files/picgen_stats.json, <10KB) ----
    private val statsFile: File by lazy { File(appCtx.filesDir, "picgen_stats.json") }

    private fun loadStats() {
        try {
            if (!statsFile.exists()) return
            val obj = parseJson(statsFile.readText()) ?: return
            obj.safeObj("models")?.entrySet()?.forEach { (k, v) ->
                val arr = runCatching { v.asJsonArray }.getOrNull() ?: return@forEach
                val q = modelTimes.getOrPut(k) { ArrayDeque(5) }
                synchronized(q) {
                    arr.forEach { e -> if (!e.isJsonNull) runCatching { q.addLast(e.asLong) } }
                    while (q.size > 5) q.removeFirst()
                }
                //恢复的样本标记为过期: 持久化的死样本(实测 532s×5)不得在新会话触发保护禁用,
                //让渠道先试探, 新样本自然刷新(修复 qwen 重启后仍被历史永久禁用的死锁)
                modelSampleAt[k] = 0L
            }
            obj.safeArr("reads")?.forEach { e -> if (!e.isJsonNull) runCatching { recordPageRead(e.asLong) } }
            //自改进跨重启: 上一轮进化好的旋钮直接恢复, 否则每次启动都从默认值重新震荡
            runCatching { obj.get("knobs")?.asString }.getOrNull()?.split(",")?.mapNotNull { it.toIntOrNull() }
                ?.takeIf { it.size == 4 }
                ?.let { applyKnobs(it[0], it[1], it[2], it[3]) }
            LogUtils.d(TAG, "统计恢复: 模型${modelTimes.size}组(阅读${readTimes.size}样本, 全部标记过期待试探) 旋钮[${knobs()}]")
        } catch (e: Exception) {
            //坏档直接弃用
        }
    }

    private fun saveStats() {
        try {
            val models = JsonObject()
            modelTimes.forEach { (k, q) ->
                val arr = JsonArray()
                synchronized(q) { q.forEach { arr.add(it) } }
                models.add(k, arr)
            }
            val reads = JsonArray()
            synchronized(readTimesMutex) { readTimes.forEach { reads.add(it) } }
            val root = JsonObject()
            root.add("models", models)
            root.add("reads", reads)
            root.addProperty("knobs", "$knobMaxConcurrent,$knobHorizonPad,$knobFill,$knobBackoffSec")
            statsFile.writeText(root.toString())
        } catch (e: Exception) {
            //写失败不影响功能
        }
    }

    // ---- 内置基准测试: 空闲时每 10 分钟实测一个(服务器,模型)组合的出图延迟 ----
    //让调度器无需等真实阅读就有全量采样; 走正常生图路径, 自动受并发/限流闸约束
    private var benchRR = 0
    private const val BENCH_PROMPT = "a simple red apple, minimalist illustration"
    private fun startBenchmarkLoop() {
        autoScope.launch {
            while (true) {
                kotlinx.coroutines.delay(10 * 60_000L)
                if (!PicGenConfig.windowShow) continue
                if (jobs.isNotEmpty()) continue  //阅读中不打扰
                runBenchmark()
            }
        }
    }

    private suspend fun runBenchmark() {
        val candidates = ArrayList<suspend () -> Unit>()
        //agnes 用户 key × 全部模型
        if (!internalReachable) {
            for (site in PicGenChannels.AGNES_SITES) {
                val custom = if (site.key == "agnes_cn") PicGenConfig.agnesKeysCn else PicGenConfig.agnesKeysCom
                for (tk in userKeys(custom)) {
                    for (m in PicGenChannels.AGNES_IMAGE_MODELS[site.key].orEmpty()) {
                        candidates.add { imageOpenai(site.base, tk, m, BENCH_PROMPT) }
                    }
                }
            }
        }
        //omni 网关 × 全部模型
        for (host in PicGenChannels.OMNI_HOSTS) {
            val chOn = if (host.name == "cat") PicGenConfig.channelOmniCat else PicGenConfig.channelOmniWin
            if (!chOn || !hostReachable(host)) continue
            for (m in PicGenChannels.OMNI_IMAGE_MODELS) {
                candidates.add { omniOnce(host.base, host.token, host.name, m, BENCH_PROMPT) }
            }
        }
        //本地 qwen
        qwenActiveBase?.let { base -> candidates.add { localTxt2Img(base, BENCH_PROMPT) } }
        if (candidates.isEmpty()) return
        val i = benchRR % candidates.size
        benchRR++
        val t0 = System.currentTimeMillis()
        try { candidates[i]() } catch (e: Exception) { /* 基准失败照常记冷却, 不打断 */ }
        LogUtils.d(TAG, "内置测试 #${i + 1}/${candidates.size}: ${System.currentTimeMillis() - t0}ms")
        statsLog()
        saveStats()
    }

    /** 调度摘要日志: 各(服务器|模型)平均耗时 + 阅读速度 + 稀疏步长 + 当前分辨率 */
    private fun statsLog() {
        val parts = modelTimes.entries.take(8).map { (k, q) ->
            val avg = synchronized(q) { if (q.isEmpty()) 0L else q.sum() / q.size }
            val n = synchronized(q) { q.size }
            "$k=${avg / 1000}s(n$n)"
        }
        LogUtils.d(TAG, "调度统计: [${parts.joinToString(", ")}] " +
            "阅读=${avgReadMs() / 1000}s/页 stride=${sparseStride()} size=$dynamicSizePx")
    }

    /** 近期平均生图耗时（毫秒），无样本返回 0 */
    private fun avgGenTimeMs(): Long {
        synchronized(genTimesMutex) { return medianOf(genTimes) }
    }

    //成功样本单独窗口: 截止判据用成功均值(慢失败样本会把 avgGenTimeMs 抬到 45s+,
    //快速阅读(R=6s)时截止窗收缩到 8 页外, 视界内全不排, 就绪率崩 0)
    private val successGenTimes = ArrayDeque<Long>(6)
    private fun recordSuccessGenTime(ms: Long) {
        synchronized(genTimesMutex) {
            successGenTimes.addLast(ms)
            if (successGenTimes.size > 6) successGenTimes.removeFirst()
        }
    }

    /** 近期成功生图中位数, 无样本返回 0 */
    private fun successGenTimeMs(): Long = synchronized(genTimesMutex) { medianOf(successGenTimes) }

    /**
     * 动态分辨率决策：综合 就绪度 + 近期耗时
     * - 全部就绪 且 均耗时快(≤FAST_MS)  → 维持高档（够快，质量优先）
     * - 全部就绪 但 均耗时慢(>SLOW_MS)  → 降回基准（别让下一张等太久）
     * - 全部就绪 且 中等耗时            → 高档（有余量）
     * - 当前页就绪、部分预读缺          → 中等耗时升高档，慢则基准
     * - 当前页都没图                    → 快(≤FAST_MS)时基准即可（已够快），
     *                                     慢时低档加速追赶
     */
    private fun decideSize(keys: Set<String>): String {
        val readyCount = keys.count { isReady(it) }
        val allReady = keys.isNotEmpty() && readyCount >= keys.size
        val noneReady = readyCount == 0
        val avg = avgGenTimeMs()
        val noData = genTimesSize() == 0
        //阅读耗时 < 生图耗时 → 用户翻页比出图快（看图等不及），降一档保证能追上前一页
        val readMs = if (noData) 0L else avgReadMs()
        val tooSlowForReading = readMs in 1 until avg || (avg > 0 && noData && readMs == 0L)
        return when {
            allReady && (noData || avg <= SLOW_MS) && !tooSlowForReading -> HIGH_SIZE
            allReady -> BASE_SIZE
            noneReady && noData -> BASE_SIZE
            noneReady && avg <= FAST_MS -> BASE_SIZE
            noneReady && tooSlowForReading -> LOW_SIZE
            noneReady -> LOW_SIZE
            else -> if (avg <= FAST_MS && !tooSlowForReading) HIGH_SIZE else BASE_SIZE
        }
    }

    private fun genTimesSize(): Int {
        synchronized(genTimesMutex) { return genTimes.size }
    }

    fun onActivityDestroy() {
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        jobs.clear()
    }

    /** 单页生图：缓存命中直接回调，否则起任务 */
    private suspend fun genFor(cacheKey: String, pageText: String) {
        if (jobs.size >= knobMaxConcurrent) return  //与 prefetchPass 同一旋钮, evolver 降并发时这里同步收紧
        //图片窗已关: 不再弹 key 窗。等待期协程不在 jobs 表里(占位注册在其后),
        //shutdownAll 取消不到——关窗后卡在等待循环/逐页排队的调度仍会反复弹 AgnesKeysDialog(用户实测)
        if (!PicGenConfig.windowShow) return
        //首次生图前的 key 拦截：tailscale 不可达且无用户 key 时，弹出配置窗口直到填好
        if (userKeyRequired()) {
            withContext(Dispatchers.Main) { if (PicGenConfig.windowShow) onRequestUserKey?.invoke() }
            //等待用户完成配置（最多 3 分钟，期间每 2s 复查是否已配好; 关窗即放弃等待）
            var waited = 0
            while (userKeyRequired() && waited < 180 && PicGenConfig.windowShow) {
                kotlinx.coroutines.delay(2_000L)
                waited += 2
            }
            if (userKeyRequired()) {
                if (PicGenConfig.windowShow) {
                    withContext(Dispatchers.Main + NonCancellable) { onStatus?.invoke(cacheKey, "需先配置生图 key（设置→图片生成→key 管理）") }
                }
                return
            }
        }
        memCache.get(cacheKey)?.let {
            withContext(Dispatchers.Main + NonCancellable) { onImageReady?.invoke(cacheKey, it, "cache") }
            return
        }
        val file = File(cacheDir, "$cacheKey.png")
        if (file.exists()) {
            decodeFile(file)?.let { bmp ->
                memCache.put(cacheKey, bmp)
                withContext(Dispatchers.Main + NonCancellable) { onImageReady?.invoke(cacheKey, bmp, "cache") }
                return
            }
        }
        //预占槽位防重复生成: prefetchPass 可能并发跑(翻页触发+10s周期),
        //若 launch 后才注册, 两个调度方都通过 containsKey 检查 → 同页生成两次/竞态写盘
        val placeholder = genScope.launch { }
        jobs[cacheKey] = placeholder
        val jobAspect = windowAspectTag()
        val job = genScope.launch {
            var timing = false
            var t0 = 0L
            try {
                status(cacheKey, "生成提示词…")
                val prompt = buildPrompt(pageText)
                status(cacheKey, "生成图片…")
                t0 = System.currentTimeMillis()
                timing = true
                val (bytes, source) = generateImage(prompt)
                if (windowAspectTag() != jobAspect) return@launch
                if (isBlackImage(bytes)) {
                    //最终防线(渠道层已拦, 走到这说明所有渠道都黑): 不显示"失败",
                    //按暂态处理走共享图+退避重试, 不给用户添堵
                    throw IllegalStateException("生图超时(${RACE_TIMEOUT_MS / 1000}s)")
                }
                //记录本次生图耗时（滑动窗口，供动态分辨率决策+截止判据）
                recordSuccess(System.currentTimeMillis() - t0, source)
                genInfoCache[cacheKey] = "$source\n$prompt"
                val bmp = decodeBytes(bytes) ?: throw IllegalStateException("图片解码失败")
                file.writeBytes(bytes)
                memCache.put(cacheKey, bmp)
                withContext(Dispatchers.Main + NonCancellable) { onImageReady?.invoke(cacheKey, bmp, source) }
                lastFailAt.remove(cacheKey)
            } catch (e: Exception) {
                //失败也记耗时让降档拿到慢信号——但渠道全冷却的秒回失败不算生图慢, 不记录:
                //ms 级失败样本会把均值拉低, 误判"很快"反而排满任务, 恶性循环
                if (e !is kotlinx.coroutines.CancellationException && timing) {
                    val cost = System.currentTimeMillis() - t0
                    if (cost >= 5_000L) recordGenTime(cost, "失败")
                }
                if (e !is kotlinx.coroutines.CancellationException) {
                    //失败退避: 记录失败时间, 重试循环在退避期后自动补图;
                    //3分钟内连续失败退避翻倍(封顶5min): 重排风暴每轮烧满115s超时堵住快渠道,
                    //指数退避让快渠道(实测agnes 10s)腾槽先出图
                    val prev = lastFailAt[cacheKey]
                    val now = System.currentTimeMillis()
                    val backoff = if (prev != null && now - prev < 3 * 60_000L) {
                        ((lastFailBackoff[cacheKey] ?: knobBackoffSec * 1000L) * 2)
                            .coerceAtMost(5 * 60_000L)
                    } else knobBackoffSec * 1000L
                    lastFailBackoff[cacheKey] = backoff
                    lastFailAt[cacheKey] = now
                    val detail = "生图失败: ${e.message}\n页: ${pageText.take(50)}…\n渠道: " +
                        "agnes_cn=${PicGenConfig.channelAgnesCn} agnes_com=${PicGenConfig.channelAgnesCom} " +
                        "omni_win=${PicGenConfig.channelOmniWin} omni_cat=${PicGenConfig.channelOmniCat} " +
                        "pony=${PicGenConfig.channelPony} qwen=${PicGenConfig.channelQwen} " +
                        "sensenova_keys=${userKeys(PicGenConfig.sensenovaKeysCn).size + userKeys(PicGenConfig.sensenovaKeysCom).size} " +
                        "nim_keys=${userKeys(PicGenConfig.nimKeys).size}"
                    LogUtils.d(TAG, "gen fail: ${e.message}")
                    AppLog.putNotSave(detail, e)
                    withContext(Dispatchers.Main + NonCancellable) {
                        //预期内的暂态(渠道冷却/无key/超时)显示等待提示而非"失败",
                        //只有业务型失败(HTTP 4xx/黑图等)才标"失败"——避免打开书满屏 exception 观感
                        //未知错误兜底: message 为 null 的异常(如 NPE)带上异常类名,
                        //手机排障不再两眼一抹黑
                        val msg = e.message ?: "${e.javaClass.simpleName}(无错误信息)"
                        //栈顶帧进文案: 不做包名过滤(release R8 混淆后类名是 a.b.c,
                        //io.legado 过滤会永远匹配不到, 帧变空串——1.3.25 用户截图
                        //因此看不到定位信息)。取栈顶 3 帧, 完整堆栈进进化日志
                        val frames = e.stackTrace.take(3)
                            .joinToString(" <- ") {
                                //打印完整类名(1.3.28 只打简单名"g2.a:697", 同名包序混淆名冲突,
                                //靠 mapping 反查要扫 50 万行才能确认是哪个类)
                                "${it.className}.${it.methodName}:${it.lineNumber}"
                            }
                        evoLog("生图失败堆栈: ${e.message ?: e.javaClass.name}\n${e.stackTrace.take(8).joinToString("\n")}")
                        val transient = msg.contains("冷却中") || msg.contains("没有启用") ||
                            msg.contains("无可用渠道") || msg.contains("需先配置") ||
                            msg.contains("生图超时") || msg.contains("全渠道失败")
                        if (transient) {
                            onStatus?.invoke(cacheKey, "渠道暂忙，稍后自动重试…")
                        } else {
                            //版本号+栈帧进文案: 用户截图 OCR 可直接确认手机上跑的是哪个版本、
                            //异常抛在哪一行(旧版本文案无 @帧——那次排查浪费了一整轮)
                            onStatus?.invoke(
                                cacheKey,
                                "失败（点击复制）v${io.legado.app.BuildConfig.VERSION_NAME}: ${msg.take(80)}" +
                                    if (frames.isNotEmpty()) " @$frames" else ""
                            )
                        }
                        //失败页立即标 predictedMiss: 显示层会优先上本段共享通用图,
                        //而不是只显示错误——退避期后重排成功了再换真图(原逻辑失败页
                        //永远拿不到通用图, 用户看到的是一片错误)
                        predictedMiss[cacheKey] = true
                    }
                }
            } finally {
                jobs.remove(cacheKey)
                //任务结束即时补位: 不等下一轮 10s 调度, 并发槽位尽快用满
                if (PicGenConfig.windowShow && lastPages.isNotEmpty()) {
                    try { prefetchPass() } catch (e: Exception) { /* 补位失败无妨 */ }
                }
            }
        }
        jobs[cacheKey] = job
        placeholder.cancel()
    }

    /**
     * 提示词三段聚合（去重）：
     * ① 本页所在章 ±1 三章全文 → LLM 摘要词（几十个，按章缓存）
     * ② 本页文字：少于 100 汉字且少于 200 英文字符 → 本页全文分句作关键词；否则 LLM 摘要（关闭/失败→本地正则兜底）
     * ③ 已选生图风格 → 风格英文关键词组；未选则空缺
     */
    private suspend fun buildPrompt(pageText: String): String {
        val parts = ArrayList<String>()
        if (PicGenConfig.llmEnable) {
            chapterKeywords()?.let { parts.add(it) }
        }
        if (isShortPage(pageText)) {
            val frags = pageFragments(pageText).take(12)
            if (frags.isNotEmpty()) parts.add(frags.joinToString(", "))
        } else if (PicGenConfig.llmEnable) {
            parts.add(smartChat(PromptBuilder.buildSummaryPrompt(pageText)) ?: PromptBuilder.buildFallbackPrompt(pageText))
        } else {
            parts.add(PromptBuilder.buildFallbackPrompt(pageText))
        }
        PicStyleConfig.promptFor(ReadBook.book)?.let { parts.add(it) }
        var prompt = mergeKeywords(parts)
        //中文原文随行: 英文 tag 之外保留一份中文(原文)一起发往文生图, 不参与关键词去重
        if (pageText.isNotBlank()) {
            prompt = "$prompt\n${pageText.trim()}"
        }
        //单图约束：禁多格拼图/组图，只出一张完整图（对全渠道统一追加）
        return "$prompt, single image only, one complete picture, no grid, no collage, no multiple panels, no split panels, no comic panels, no text"
    }

    //① 三章摘要词缓存：章号 → 关键词串
    @Volatile
    private var chapterKwCache: Pair<Int, String>? = null
    //单飞: 原来用 Mutex 是"串行等待", 5 个并发页各等 10s = 第 5 页拖 50s 才开生图。
    //改为共享同一个 Deferred, 各调用方独立限时, 超时就用正则兜底, 后台算完仍会进缓存
    @Volatile private var chapterKwJob: Deferred<String?>? = null
    @Volatile private var chapterKwJobIdx = -1

    private suspend fun chapterKeywords(): String? {
        val book = ReadBook.book ?: return null
        val idx = ReadBook.durChapterIndex
        chapterKwCache?.takeIf { it.first == idx }?.let { return it.second.ifBlank { null } }
        val job = chapterKwJob?.takeIf { it.isActive && chapterKwJobIdx == idx }
            ?: genScope.async {
                computeChapterKeywords(book, idx)
            }.also { chapterKwJob = it; chapterKwJobIdx = idx }
        return withTimeoutOrNull(CHAT_WAIT_MS + 2_000L) { job.await() }
    }

    private suspend fun computeChapterKeywords(book: Book, idx: Int): String? {
        val chapters = withContext(Dispatchers.IO) {
            try {
                appDb.bookChapterDao.getChapterList(book.bookUrl, (idx - 1).coerceAtLeast(0), idx + 1)
            } catch (e: Exception) {
                LogUtils.d(TAG, "chapter list fail: ${e.message}")
                null
            }
        } ?: return null
        val sb = StringBuilder()
        for (ch in chapters) {
            try {
                BookHelp.getContent(book, ch)?.let { sb.append(it).append('\n') }
            } catch (e: Exception) {
                LogUtils.d(TAG, "chapter content fail: ${e.message}")
            }
        }
        if (sb.isBlank()) return null
        val kw = smartChat(PromptBuilder.buildChapterPrompt(sb.toString())) ?: ""
        chapterKwCache = idx to kw
        return kw.ifBlank { null }
    }

    /** 本页文字是否过少：少于 100 个汉字且少于 200 个其他字符 */
    private fun isShortPage(text: String): Boolean {
        val cjk = Regex("[\\u4e00-\\u9fff]").findAll(text).count()
        return cjk < 100 && text.length - cjk < 200
    }

    /** 本页全文分句作关键词：按标点切分，保留 2-40 字片段 */
    private fun pageFragments(text: String): List<String> =
        text.replace(Regex("\\s+"), " ")
            .split(Regex("[。！？；：…!?;:，、,\\n]+"))
            .map { it.trim() }
            .filter { it.length in 2..40 }
            .distinct()

    /** 多段关键词聚合：拆逗号 → trim → 忽略大小写去重 → 截 90 个 */
    private fun mergeKeywords(parts: List<String>): String {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (p in parts) {
            for (tok in p.split(Regex("[,，;；\\n]+"))) {
                val t = tok.trim()
                if (t.isEmpty()) continue
                if (seen.add(t.lowercase())) out.add(t)
            }
        }
        return out.take(90).joinToString(", ")
    }

    // ---- TAGS LLM 竞速：omni 优先 combo × 双机 + agnes/sensenova/NIM 文本模型，最先成功赢 ----
    /** 提示词 LLM 带限时+熔断: 全渠道失败后 2 分钟内不再尝试, 直接走正则兜底 */
    @Volatile
    private var chatDownUntil = 0L

    private suspend fun smartChat(prompt: String): String? {
        //用单调时钟: 模拟器/系统校时会跳 currentTimeMillis, 熔断窗会被误判已过期
        if (android.os.SystemClock.elapsedRealtime() < chatDownUntil) return null
        val r = withTimeoutOrNull(CHAT_WAIT_MS) { chatRace(prompt) }
        if (r == null) {
            chatDownUntil = android.os.SystemClock.elapsedRealtime() + CHAT_DOWN_MS
            LogUtils.d(TAG, "chat 全渠道失败, 熔断 ${CHAT_DOWN_MS / 1000}s, 提示词改用正则兜底")
        }
        return r
    }

    private suspend fun chatRace(prompt: String, raw: Boolean = false): String? {
        val tasks = ArrayList<suspend () -> String?>()
        //omni 网关（探活判定不可达的直接跳过，避免长超时等待）
        for (host in PicGenChannels.OMNI_HOSTS) {
            val chOn = if (host.name == "cat") PicGenConfig.channelOmniCat else PicGenConfig.channelOmniWin
            if (!chOn || !hostReachable(host)) continue
            for (combo in PicGenChannels.PREFERRED_CHAT_COMBOS) {
                tasks.add { chatOnce(host.base, host.token, combo, prompt, raw) }
            }
        }
        //agnes 文本模型（仅用户自定义 key；内网 win/cat 可达时不允许直连 agnes）
        if (!internalReachable) {
            for (site in PicGenChannels.AGNES_SITES) {
                val tk = userKeys(if (site.key == "agnes_cn") PicGenConfig.agnesKeysCn else PicGenConfig.agnesKeysCom)
                    .firstOrNull() ?: continue
                val models = svcModels(site.key, site.base, tk)?.chat?.takeIf { it.isNotEmpty() }
                    ?: PicGenChannels.AGNES_CHAT_MODELS
                for (m in models.take(3)) {
                    tasks.add { chatOnce(site.base, tk, m, prompt, raw) }
                }
            }
        }
        //SenseNova 文本模型：用户 key × 发现/兜底模型
        for (site in PicGenChannels.SENSENOVA_SITES) {
            val custom = if (site.key == "sensenova_cn") PicGenConfig.sensenovaKeysCn else PicGenConfig.sensenovaKeysCom
            val tk = userKeys(custom).firstOrNull() ?: continue
            val models = svcModels(site.key, site.base, tk)?.chat?.takeIf { it.isNotEmpty() }
                ?: PicGenChannels.SENSENOVA_CHAT_MODELS
            for (m in models.take(3)) {
                tasks.add { chatOnce(site.base, tk, m, prompt, raw) }
            }
        }
        //Nvidia NIM 文本模型：用户 key × 发现/兜底模型
        userKeys(PicGenConfig.nimKeys).firstOrNull()?.let { tk ->
            val base = PicGenChannels.NIM_SITE.base
            val models = svcModels(PicGenChannels.NIM_SITE.key, base, tk)?.chat?.takeIf { it.isNotEmpty() }
                ?: PicGenChannels.NIM_CHAT_MODELS
            for (m in models.take(3)) {
                tasks.add { chatOnce(base, tk, m, prompt, raw) }
            }
        }
        if (tasks.isEmpty()) return null
        //省请求(2026-12-21): 文本摘要也改顺序单发, 不再多任务并发竞速;
        //上次成功者排最前, 单发失败才轮下一个, CHAT_WAIT_MS 约束总时长
        val ordered = tasks.sortedByDescending { it.javaClass.name == lastChatWinner }
        for (t in ordered) {
            val r = withTimeoutOrNull(CHAT_WAIT_MS) { t() }
            if (r != null) {
                lastChatWinner = t.javaClass.name
                return r
            }
        }
        return null
    }

    //最近一次成功的 chat 任务类名(顺序调度粘住胜者)
    @Volatile
    private var lastChatWinner: String? = null

    private suspend fun chatOnce(
        base: String,
        token: String,
        model: String,
        prompt: String,
        raw: Boolean = false
    ): String? {
        val rkey = "chat:$base:$model"
        if (!routeAvailable(rkey)) return null
        val c = combo("chat", base, token)
        if (!comboOk(c)) return null  //该组合已下线退避,不参与摘要竞速
        val t0 = System.currentTimeMillis()
        try {
            val body = gson.toJson(
                mapOf(
                    "model" to model,
                    "messages" to listOf(mapOf("role" to "user", "content" to prompt)),
                    "max_tokens" to 800
                )
            )
            val data = withTimeoutOrNull(CHAT_TIMEOUT_MS) {
                postJsonRequest("$base/v1/chat/completions", body, token)
            } ?: throw IllegalStateException("chat 超时")
            val obj = parseJson(data) ?: throw IllegalStateException("chat 响应解析失败")
            //content 可能是数组(多模态格式)或数字, asString 直接抛异常;
            //runCatching 兜住按无输出处理(交由 fallback)
            val text = obj.safeArr("choices")?.get(0)?.let { runCatching { it.asJsonObject }.getOrNull() }
                ?.safeObj("message")?.get("content")
                ?.let { runCatching { it.takeIf { c -> !c.isJsonNull }?.asString }.getOrNull() } ?: ""
            recordSuccess(rkey)
            comboSuccess(c)
            //raw 模式返回原文(校对判词用), 否则提取 tag
            return if (raw) text else PromptBuilder.extractTags(text)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            recordFailure(rkey)
            comboSlow(c)
            return null
        } finally {
            if (System.currentTimeMillis() - t0 >= CHAT_TIMEOUT_MS) comboSlow(c)
        }
    }

    /**
     * 文本校对智能判词(换源校对用): 问 LLM 哪个写法更通顺/正确。
     * @return LLM 选中的写法原文; 判不了(渠道失败/输出不含任何候选)返回 null
     */
    suspend fun judgeWriting(sentence: String, candidates: List<String>): String? {
        if (candidates.size < 2) return null
        val prompt = "小说同一句话在不同网站用字不同。判断哪个写法正确通顺, 只输出该写法本身的文字, 不要解释。\n" +
            "句子: $sentence\n" +
            "候选: ${candidates.joinToString(" / ")}"
        val raw = withTimeoutOrNull(CHAT_WAIT_MS * 2) { chatRace(prompt, raw = true) }
            ?: return null
        return candidates.firstOrNull { raw.contains(it) }
    }

    /**
     * key 测试（key 管理对话框用）：发一次极小 chat 请求。
     * 返回 null 表示成功（含耗时描述），否则为错误信息。
     */
    suspend fun testChat(base: String, token: String, model: String): String? {
        return try {
            val body = gson.toJson(
                mapOf(
                    "model" to model,
                    "messages" to listOf(mapOf("role" to "user", "content" to "hi")),
                    //部分服务拒绝过小的 max_tokens(内容不够切出即报错/返回空 choices),16 足够且仍极便宜
                    "max_tokens" to 16
                )
            )
            val t0 = System.currentTimeMillis()
            val data = withTimeoutOrNull(CHAT_TIMEOUT_MS) {
                postJsonRequest("$base/v1/chat/completions", body, token)
            } ?: return "超时"
            val obj = parseJson(data) ?: return "响应解析失败: ${data.take(120)}"
            val choices = obj.safeArr("choices") ?: run {
                //非200响应体进进化日志: 排查模拟器与直连环境差异(实测 com 站模拟器内404而直连200)
                evoLog("testChat 404详情: $base $model → ${data.take(200)}")
                return "无choices(${data.take(60)})"
            }
            val message = choices[0]?.let { runCatching { it.asJsonObject }.getOrNull() }?.safeObj("message")
            //content/reasoning 可能是数组等多模态格式, asString 会抛异常——runCatching 兜住
            fun str(e: com.google.gson.JsonElement?): String? =
                e?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }
            val text = str(message?.get("content"))
            //DeepSeek 等推理型模型把内容放在 reasoning_content，HTTP 200 即视为服务可用
            //商汤 sensenova 用 reasoning 字段(不是 reasoning_content), 同样算有输出
            if (text.isNullOrEmpty()) {
                val reasoning = str(message?.get("reasoning_content")) ?: str(message?.get("reasoning"))
                if (!reasoning.isNullOrEmpty()) {
                    "✓ ${System.currentTimeMillis() - t0}ms(推理模型)"
                } else {
                    "空响应"
                }
            } else {
                "✓ ${System.currentTimeMillis() - t0}ms"
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            //非200异常(HTTP 404等)消息进进化日志, 排查环境差异
            evoLog("testChat 异常: $base $model → ${e.message}")
            e.message ?: e.javaClass.simpleName
        }
    }

    /** 用 message 端点探测一个模型是否能产出图像: 请求里带 image 输出偏好,
     *  响应里出现图片 URL / b64 即返回"可用"标注; 失败返回 null。
     *  用于 /v1/images/generations 不支持的 u 系列等模型(商汤实测不支持) */
    private suspend fun probeImageChat(base: String, token: String, model: String): String? {
        val body = gson.toJson(
            mapOf(
                "model" to model,
                "messages" to listOf(mapOf("role" to "user", "content" to "a simple red apple")),
                "max_tokens" to 256,
                "modalities" to listOf("text", "image")
            )
        )
        val data = withTimeoutOrNull(IMG_TIMEOUT_MS) {
            postJsonRequest("$base/v1/chat/completions", body, token)
        } ?: return null
        val obj = parseJson(data) ?: return null
        val s = data.lowercase()
        if (s.contains("b64_json") || s.contains("image_url") || s.contains("/images/") ||
            s.contains("data:image") || s.contains("\"url\"") && s.contains("image")
        ) {
            return "message端点出图"
        }
        return null
    }

    /** message 端点出图(与 probeImageChat 同请求): 成功返回解码字节与"模型@站点"标注 */
    private suspend fun imageViaChat(base: String, token: String, model: String, prompt: String): Pair<ByteArray, String>? {
        if (!imageModelGate(base, model)) return null
        val body = gson.toJson(
            mapOf(
                "model" to model,
                "messages" to listOf(mapOf("role" to "user", "content" to prompt.take(PROMPT_MAX))),
                "max_tokens" to 256,
                "modalities" to listOf("text", "image")
            )
        )
        val data = withTimeoutOrNull(IMG_TIMEOUT_MS) {
            postJsonRequest("$base/v1/chat/completions", body, token)
        } ?: return null
        //响应里找图片: b64 或 URL
        val obj = parseJson(data) ?: return null
        val s = data
        val b64 = Regex("\"b64_json\"\\s*:\\s*\"([A-Za-z0-9+/=]{64,})\"").find(s)?.groupValues?.get(1)
        if (b64 != null) {
            val bytes = decodeB64(b64)
            if (isBlackImage(bytes)) return null  //黑图按本渠道无图处理, 不冒泡
            return bytes to "$model(message)"
        }
        val url = Regex("https?://[^\"\\s]+\\.(?:png|jpg|jpeg|webp)[^\"\\s]*").find(s)?.value
        if (url != null) {
            val bytes = try { fetchBytes(url) } catch (e: Exception) { null }
            if (bytes != null && bytes.isNotEmpty()) {
                if (isBlackImage(bytes)) return null
                return bytes to "$model(message)"
            }
        }
        val dataUrl = Regex("data:image/[^;]+;base64,([A-Za-z0-9+/=]{64,})").find(s)?.groupValues?.get(1)
        if (dataUrl != null) return decodeB64(dataUrl) to "$model(message)"
        return null
    }

    // ---- 生图：渠道顺序单发(省请求), 上次成功者优先; 本地 pony/qwen 探活后用 ----
    private suspend fun generateImage(prompt: String): Pair<ByteArray, String> {
        val families = ArrayList<Pair<String, suspend () -> Pair<ByteArray, String>?>>()
        val userAgnesKeys = userKeys(PicGenConfig.agnesKeysCn).isNotEmpty() || userKeys(PicGenConfig.agnesKeysCom).isNotEmpty()
        if (userAgnesKeys) {
            families.add("agnes" to { imageAgnes(prompt) })
        }
        //omni 族：连败禁用期内跳过, 5 分钟后由重试/探活恢复
        if ((PicGenConfig.channelOmniWin || PicGenConfig.channelOmniCat) && omniAlive()) {
            families.add("omni" to { imageOmniroute(prompt) })
        }
        //NIM 族：填了 key 即参与
        if (userKeys(PicGenConfig.nimKeys).isNotEmpty()) {
            families.add("nim" to { imageNim(prompt) })
        }
        //SenseNova 族：发现到文生图模型才参与
        if (userKeys(PicGenConfig.sensenovaKeysCn).isNotEmpty() ||
            userKeys(PicGenConfig.sensenovaKeysCom).isNotEmpty()
        ) {
            families.add("sensenova" to { imageSensenova(prompt) })
        }
        //本地族：后台探活可达才参与（本机或 tailscale win 机）
        if (PicGenConfig.channelPony) {
            ponyActiveBase?.let { base ->
                families.add("pony" to { localTxt2Img(base, PromptBuilder.buildPonyPrompt(prompt))?.let { it to "pony@local" } })
            }
        }
        if (PicGenConfig.channelQwen) {
            qwenActiveBase?.let { base ->
                families.add("qwen" to { localTxt2Img(base, prompt.take(PROMPT_MAX))?.let { it to "qwen@local" } })
            }
        }
        //hedge 调度(2026-12-21): 胜者渠道先跑 15s(健康时单请求出图, 最省);
        //没出图再错峰起其余渠道(每 15s 一个, 并发自然≤2~3, 不再全家同时打),
        //先成功者赢, 其余立即取消(1.3.11 起请求随协程取消中断, 未完成的不再烧额度)
        if (families.isEmpty()) throw IllegalStateException(
            if (internalReachable) "没有启用任何生图渠道"
            else "无可用渠道: 内网(win/cat)不可达, 请在配置窗口填写 sensenova/agnes/nim 的 key"
        )
        val t0 = System.currentTimeMillis()
        val now0 = System.currentTimeMillis()
        //粘住胜者优先, 近期失败的降级队尾(指数退避: 连续失败时长 60s→120s→240s, 成功即清零)
        val ordered = families.sortedWith(
            compareByDescending<Pair<String, *>> { it.first == lastWinnerFamily }
                .thenBy { (now0 - (familyFailAt[it.first] ?: 0L)) < familyBackoffMs(it.first) }
        )
        val errors = ArrayList<String>()
        //单渠道: 直接给满整场预算
        if (ordered.size == 1) {
            val (tag, fam) = ordered[0]
            val r = try {
                withTimeoutOrNull(RACE_TIMEOUT_MS) { fam() }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            if (r != null) return r
            bumpFamilyFail(tag)
            evoLog("生图渠道失败[$tag]: ${familyLastError[tag] ?: "无响应"}")
            throw IllegalStateException("$tag: ${familyLastError[tag] ?: "超时"}")
        }
        //阶段1: 胜者渠道先跑 12s
        val (firstTag, firstFam) = ordered[0]
        val r1 = try {
            withTimeoutOrNull(HEDGE_STEP_MS) { firstFam() }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            errors.add("$firstTag: ${e.message ?: e.javaClass.simpleName}")
            null
        }
        if (r1 != null) {
            lastWinnerFamily = firstTag
            clearFamilyFail(firstTag)
            return r1
        }
        //只超时不算渠道失败(慢≠坏), 不 bump 连败——原来 15s 无结果就记失败,
        //下次排序降级, 慢而稳的渠道被踢出胜者位形成恶性循环(手机实测就绪率0)
        errors.add("$firstTag: ${familyLastError[firstTag] ?: "12s内无结果"}")
        evoLog("生图渠道迟缓[$firstTag]: ${familyLastError[firstTag] ?: "12s内无结果"}, 错峰起其余渠道")
        //阶段2: 其余渠道错峰竞速(错峰间隔 6s, 不是 15s——手机上第 3 渠道等到 45s
        //才起跑根本赶不上 8s/页的翻页), 胜者渠道也立即重跑(阶段1只超时未失败)
        val rest = ordered.drop(1) + ordered.take(1)
        val deferreds = rest.mapIndexed { i, (tag, fam) ->
            genScope.async {
                if (i > 0) kotlinx.coroutines.delay((HEDGE_STEP_MS * 2 / 5) * i)
                //阶段1有 try, 阶段2原来没有: 任一渠道抛异常会经 raceFirst.await 冒泡杀掉整场竞速
                try {
                    fam()?.also {
                        lastWinnerFamily = tag
                        clearFamilyFail(tag)
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    errors.add("$tag: ${e.message ?: e.javaClass.simpleName}")
                    null
                }
            }
        }
        val remain = RACE_TIMEOUT_MS - (System.currentTimeMillis() - t0)
        @Suppress("UNCHECKED_CAST")
        val result = withTimeoutOrNull(remain.coerceAtLeast(1L)) {
            raceFirst(deferreds) { it != null }
        } as? Pair<ByteArray, String>
        if (result != null) return result
        throw IllegalStateException(
            if (errors.isEmpty()) "生图超时(${RACE_TIMEOUT_MS / 1000}s)"
            else "全渠道失败: ${errors.joinToString("; ").take(120)}"
        )
    }

    //hedge 起跑间隔: 胜者渠道先跑这么久, 没结果再起下一个渠道
    private const val HEDGE_STEP_MS = 12_000L

    //最近一次出图成功的渠道(顺序调度粘住胜者)
    @Volatile
    private var lastWinnerFamily: String? = null

    //渠道最近失败时间/连败次数与最近一次错误信息(诊断用)
    private val familyFailAt = ConcurrentHashMap<String, Long>()
    private val familyFailStreak = ConcurrentHashMap<String, Int>()
    private val familyLastError = ConcurrentHashMap<String, String>()

    /** 渠道失败退避: 60s × 2^连败次数, 封顶 4 分钟; 记失败时先调 bumpFamilyFail */
    private fun familyBackoffMs(tag: String): Long {
        val streak = familyFailStreak[tag] ?: 0
        if (streak == 0) return 0L
        return (60_000L shl (streak - 1).coerceAtMost(2)).coerceAtMost(240_000L)
    }

    private fun bumpFamilyFail(tag: String) {
        familyFailAt[tag] = System.currentTimeMillis()
        familyFailStreak[tag] = (familyFailStreak[tag] ?: 0) + 1
    }

    private fun clearFamilyFail(tag: String) {
        familyFailAt.remove(tag)
        familyFailStreak.remove(tag)
    }

    //轮换计数器：NIM 组合起点
    @Volatile
    private var nimRR = 0
    @Volatile
    private var snRR = 0

    /** 网络型失败(连接错误): 切网/代理不可达造成, 不代表渠道坏——不计入冷却与连败,
     *  否则切网一次就把好渠道冷却 45s/下线, 恢复后仍傻等。业务型失败(4xx/5xx/黑图)照常计 */
    private fun isNetworkError(e: Exception): Boolean {
        val msg = (e.message ?: "").lowercase()
        return e is java.net.ConnectException || e is java.net.SocketTimeoutException ||
            e is java.net.UnknownHostException || e is javax.net.ssl.SSLException ||
            msg.contains("unable to resolve") || msg.contains("econnrefused") ||
            msg.contains("etimedout") || msg.contains("econnreset") || msg.contains("超时")
    }

    /** 通用 OpenAI 兼容生图：/v1/images/generations，b64_json 或 url 或 NIM artifacts */
    private suspend fun imageOpenai(base: String, token: String, model: String, prompt: String): Pair<ByteArray, String>? {
        val rkey = "img:$base:${token.takeLast(8)}:$model"
        if (!routeAvailable(rkey)) return null
        val c = combo("openai", base, token)
        if (!comboOk(c)) return null  //该组合已下线退避,直接不参与本轮竞速
        if (!imageModelGate(base, model)) {
            familyLastError[familyTagFor(base)] = "$model 限流排队超限"
            return null
        }
        val t0 = System.currentTimeMillis()
        return try {
            val body = gson.toJson(
                mapOf(
                    "model" to model,
                    "prompt" to prompt.take(PROMPT_MAX),
                    "n" to 1,
                    "size" to dynamicSizePx,
                    "response_format" to "b64_json"
                )
            )
            val data = withTimeoutOrNull(IMG_TIMEOUT_MS) {
                postJsonRequest("$base/v1/images/generations", body, token)
            }
            if (data == null) {
                //超时(>=75s 但 <90s 慢阈值)不立刻下线,交由调用方记录;直接失败冷却
                recordFailure(rkey)
                familyLastError[familyTagFor(base)] = "$model 生图超时(${IMG_TIMEOUT_MS / 1000}s)"
                return null
            }
            val item = parseImageResponse(data) ?: run {
                recordFailure(rkey)
                familyLastError[familyTagFor(base)] = "$model 响应无图(${data.take(60)})"
                return null
            }
            //黑图按渠道失败处理(不冒泡): 该模型返回全黑说明上游抽风, 记失败+错误,
            //hedge 调度轮换下一渠道重试——原来黑图直接抛异常杀掉整个任务,
            //整页失败进退避(用户实测"有时失败: 生图返回全黑图")
            if (isBlackImage(item.first)) {
                recordFailure(rkey)
                familyLastError[familyTagFor(base)] = "$model 返回全黑图"
                return null
            }
            recordSuccess(rkey)
            comboSuccess(c)
            recordComboTime(base, token, System.currentTimeMillis() - t0)
            recordModelTime(base, model, System.currentTimeMillis() - t0)
            item.first to model
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            //网络型失败(切网/代理挂)不计冷却不记连败: 渠道本身没坏, 计了会在恢复后傻等
            if (!isNetworkError(e)) {
                recordFailure(rkey)
                comboSlow(c)
            }
            val cost = System.currentTimeMillis() - t0
            //真实慢失败(超时/挂起)计入模型耗时样本, 让调度器下次跳过该模型
            if (cost >= 5_000L) recordModelTime(base, model, cost)
            familyLastError[familyTagFor(base)] = "$model ${e.message ?: e.javaClass.simpleName}"
            null
        } finally {
            //竞速中被取消/慢完成也记一笔：>SLOW_MS 连 COMBO_SLOW_MAX 次下线
            val cost = System.currentTimeMillis() - t0
            if (cost >= COMBO_SLOW_MS) comboSlow(c)
        }
    }

    //base → 渠道 tag(agnes/nim/sensenova/omni), familyLastError 的 key
    private fun familyTagFor(base: String): String = when {
        base.contains("agnes") -> "agnes"
        base.contains("sensenova") -> "sensenova"
        base.contains("nvidia") -> "nim"
        else -> base
    }

    private suspend fun imageAgnes(prompt: String): Pair<ByteArray, String>? {
        //仅用户自定义 agnes key 参与(内网可达时按 ETA 对冲入场, 见 generateImage)
        //调度: 每 key 选其实测最快模型, 按 ETA 升序取最快的 AGNES_WAVE 个并行(实测 3 并行无限制)
        val candidates = ArrayList<Quadruple<String, String, String, Long>>() //base, token, siteKey, eta
        for (site in PicGenChannels.AGNES_SITES) {
            val custom = if (site.key == "agnes_cn") PicGenConfig.agnesKeysCn else PicGenConfig.agnesKeysCom
            for (tk in userKeys(custom)) {
                val models = PicGenChannels.AGNES_IMAGE_MODELS[site.key].orEmpty()
                val model = fastestModel(site.base, models, agnesRR + candidates.size)
                val eta = avgModelTimeMs(site.base, model).let { if (it > 0) it else ETA_UNKNOWN_MS }
                candidates.add(Quadruple(site.base, tk, site.key, eta))
            }
        }
        if (candidates.isEmpty()) return null
        //省请求: 不再一波多 key 并发竞速, 只取实测最快的 1 个 key×模型单发;
        //失败由上层 generateImage 顺序轮到下一渠道, 同渠道下轮再轮换 key
        val (base, tk, siteKey, _) = candidates.minByOrNull { it.fourth }!!
        val models = PicGenChannels.AGNES_IMAGE_MODELS[siteKey].orEmpty()
        val model = fastestModel(base, models, agnesRR++)
        return imageOpenai(base, tk, model, prompt)?.let { (bytes, m) -> bytes to "${m}@${siteKey}" }
    }

    /** NIM 生图：用户 key × 发现/兜底模型，轮换取 1 个组合单发(省请求) */
    private suspend fun imageNim(prompt: String): Pair<ByteArray, String>? {
        val keys = userKeys(PicGenConfig.nimKeys)
        if (keys.isEmpty()) return null
        val base = PicGenChannels.NIM_SITE.base
        val models = svcModels(PicGenChannels.NIM_SITE.key, base, keys.first())?.image?.takeIf { it.isNotEmpty() }
            ?: PicGenChannels.NIM_IMAGE_MODELS
        val combos = ArrayList<Pair<String, String>>() //model, token
        keys.forEach { tk -> models.forEach { m -> combos.add(m to tk) } }
        if (combos.isEmpty()) return null
        val (model, tk) = combos[nimRR++ % combos.size]
        return imageOpenai(base, tk, model, prompt)?.let { (bytes, m) -> bytes to "${m}@nim" }
    }

    /** SenseNova 生图：仅在 /v1/models 发现到文生图模型时参与 */
    private suspend fun imageSensenova(prompt: String): Pair<ByteArray, String>? {
        //省请求: 全部 key×model 组成候选池, 每次轮换只单发 1 个组合(实测最快优先)
        val candidates = ArrayList<Triple<String, String, String>>() //base, key, model
        for (site in PicGenChannels.SENSENOVA_SITES) {
            val custom = if (site.key == "sensenova_cn") PicGenConfig.sensenovaKeysCn else PicGenConfig.sensenovaKeysCom
            val keys = userKeys(custom)
            if (keys.isEmpty()) continue
            val svc = svcCache[site.key]
            val models = svc?.image?.takeIf { it.isNotEmpty() } ?: continue
            val base = site.base
            keys.take(2).forEach { tk ->
                models.forEach { m -> candidates.add(Triple(base, tk, m)) }
            }
        }
        if (candidates.isEmpty()) return null
        val pool = candidates.sortedBy { avgModelTimeMs(it.first, it.second).let { e -> if (e > 0) e else ETA_UNKNOWN_MS } }
        val idx = snRR++ % pool.size
        val (base, tk, model) = pool[idx]
        //u 系列等 /v1/images/generations 不支持的模型: OpenAI 格式失败后走 message 端点
        val r = imageOpenai(base, tk, model, prompt)
            ?: imageViaChat(base, tk, model, prompt)
        return r?.let { (bytes, m) -> bytes to "${m}@sensenova" }
    }

    private suspend fun imageOmniroute(prompt: String): Pair<ByteArray, String>? {
        //省请求: 不再多 host×多模型并发竞速, 按实测 ETA 升序单发;
        //mybestvision 优先(实测最快), 失败才轮到 schnell。ETA 未知模型排最后
        val candidates = ArrayList<Triple<String, suspend () -> Pair<ByteArray, String>?, Long>>() //tag, task, eta
        for (host in PicGenChannels.OMNI_HOSTS) {
            if (host.name == "win-local") continue
            val chOn = if (host.name == "cat") PicGenConfig.channelOmniCat else PicGenConfig.channelOmniWin
            if (!chOn || !hostReachable(host) || !omniHostAlive(host.name)) continue
            val mbvOk = mbvAvailableHosts[host.name] != false  //未检测过按可用处理
            for (m in PicGenChannels.OMNI_IMAGE_MODELS) {
                if (m == "mybestvision" && !mbvOk) continue
                val eta = avgModelTimeMs(host.name, m).let { if (it > 0) it else ETA_UNKNOWN_MS }
                candidates.add(Triple("${host.name}:$m", { omniOnce(host.base, host.token, host.name, m, prompt) }, eta))
            }
        }
        if (candidates.isEmpty()) return null
        val (tag, task, _) = candidates.minByOrNull { it.third }!!
        LogUtils.d(TAG, "omni 单发: $tag")
        return task()
    }

    /** 单个 omni host×model 生图：失败记冷却，成功记 rkey+轮换 */
    private suspend fun omniOnce(
        base: String, tk: String, hostName: String, model: String, prompt: String
    ): Pair<ByteArray, String>? {
        val rkey = "omni:$hostName:$model"
        if (!routeAvailable(rkey)) return null
        //同上游归一闸：cat 的域名/IP 双候选、win 的域名/本机双候选是同一台服务器,
        //按 hostName 归一限 2 并发——否则双候选并发翻倍, 慢模型占满闸会堵死快模型
        val gate = omniUpstreamSemaphores.getOrPut(
            if (hostName == "win-local") "win" else hostName
        ) { Semaphore(2) }
        val t0 = System.currentTimeMillis()
        return try {
            val body = gson.toJson(
                mapOf(
                    "model" to model,
                    "prompt" to prompt.take(PROMPT_MAX),
                    "n" to 1,
                    "size" to dynamicSizePx,
                    "response_format" to "b64_json"
                )
            )
            if (!imageModelGate(hostName, model)) return null
            val data = gate.withPermit {
                //90s < RACE_TIMEOUT 115s: omni 卡死时给同场竞速其它族留 25s 余量
                //(1.2.85 起 omni 内部有 schnell 8s 延迟兜底, 单任务超时必须小于整场竞速)
                withTimeoutOrNull(90_000L) {
                    postJsonRequest("$base/v1/images/generations", body, tk)
                }
            } ?: throw IllegalStateException("超时")
            val item = parseImageResponse(data)
                ?: throw IllegalStateException("响应无 b64_json 也无 url")
            //黑图按失败返回 null(同 imageOpenai): 渠道层消化, 不冒泡杀整场
            if (isBlackImage(item.first)) {
                recordFailure(rkey)
                familyLastError["omni"] = "$hostName:$model 返回全黑图"
                return null
            }
            recordSuccess(rkey)
            omniHostFailStreak.remove(hostName)
            omniLastSuccessAt = System.currentTimeMillis()
            if (model == "mybestvision") mbvAvailableHosts[hostName] = true  //真实成功=上游已挂载, 立即反馈调度
            recordModelTime(hostName, model, System.currentTimeMillis() - t0)
            item.first to "${model}@${hostName}"
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            //网络型失败(切网/tailscale 重连)不计冷却不记连败: 网关没坏, 恢复后立即可用
            if (!isNetworkError(e)) recordFailure(rkey)
            //"model is not found" = 该网关没挂载此模型, 立即标记供调度剔除(不等下一轮探活)
            if (model == "mybestvision" && e.message?.contains("not found") == true) {
                mbvAvailableHosts[hostName] = false
                LogUtils.d(TAG, "omni $hostName 未挂载 mybestvision, 后续调度剔除")
            }
            if (isNetworkError(e)) {
                LogUtils.d(TAG, "omni 网络型失败(不计连败): $hostName $model ${e.message}")
                return null
            }
            val cost = System.currentTimeMillis() - t0
            if (cost >= 5_000L) recordModelTime(hostName, model, cost)
            //连败按 host 隔离计数; 单次失败耗时≥90s 记 2 次(慢性死亡的网关要等 3×250s 才禁用, 就绪率掉到 0)
            val up = if (hostName == "win-local") "win" else hostName
            val weight = if (System.currentTimeMillis() - t0 >= 90_000L) 2 else 1
            val streak = (omniHostFailStreak[up] ?: 0) + weight
            omniHostFailStreak[up] = streak
            if (streak >= OMNI_FAIL_STREAK_MAX) {
                //连败禁用: models 探活不可靠(503/慢≠生图可用), 以真实生图成败为准; 计数清零防无限涨
                omniHostFailStreak[up] = 0
                omniHostDisabledUntil[up] = System.currentTimeMillis() + OMNI_DISABLE_MS
                LogUtils.d(TAG, "omni $up 连败$streak 次, 禁用 ${OMNI_DISABLE_MS / 1000}s, 放行用户 key 渠道")
            }
            LogUtils.d(TAG, "omni fail: $hostName $model ${e.message}")
            familyLastError["omni"] = "$hostName:$model ${e.message ?: e.javaClass.simpleName}"
            null
        }
    }

    private suspend fun localTxt2Img(base: String, prompt: String): ByteArray? {
        val rkey = "local:$base"
        if (!routeAvailable(rkey)) return null
        val c = combo("local", base, "")
        if (!comboOk(c)) return null
        //本地慢死保护: 单 GPU 排队会把整场竞速拖到超时(实测 qwen 挂后 519s/594s 超时×N),
        //本地模型平均耗时>90s 且数据新鲜(5分钟内有样本)时退出竞速;
        //数据过期(服务可能已恢复)必须允许试探——否则保护挡在记录之前,
        //死样本(实测 532s×5 持久化)永不消退, qwen 被自己的历史永久禁用
        val localAvg = modelTimes.entries.firstOrNull { it.key.startsWith("local") }?.let {
            synchronized(it.value) { if (it.value.isEmpty()) 0L else it.value.sum() / it.value.size }
        } ?: 0L
        val localSampleFresh = System.currentTimeMillis() - (modelSampleAt["local|qwen-sdcpp"] ?: 0L) < 5 * 60_000L
        if (localAvg > 90_000L && localSampleFresh) return null
        val t0 = System.currentTimeMillis()
        return try {
            //OpenAI 兼容格式优先: sdcpp 系服务不认 size/response_format 而用默认超大尺寸导致超时,
            //直接发 width/height(steps 省时间)——OpenAI 兼容层通常也容忍这些字段
            val dims = dynamicSizePx.split("x")
            val width = dims.getOrNull(0)?.toIntOrNull() ?: 768
            val height = dims.getOrNull(1)?.toIntOrNull() ?: 768
            val body = gson.toJson(
                mapOf(
                    "prompt" to prompt,
                    "n" to 1,
                    "width" to width,
                    "height" to height,
                    "steps" to 20,
                    "response_format" to "b64_json"
                )
            )
            //单 GPU 串行闸: sdcpp 排队 2 个请求会双双超时(实测 110s/138s), 严格 1 并发
            val data = localSemaphore.withPermit {
                withTimeoutOrNull(RACE_TIMEOUT_MS) {
                    postJsonRequest("$base/v1/images/generations", body, null)
                }
            }
            val item = if (data != null) parseImageResponse(data) else null
            if (item != null && !isBlackImage(item.first)) {
                recordSuccess(rkey)
                comboSuccess(c)
                recordModelTime("local", "qwen-sdcpp", System.currentTimeMillis() - t0)
                return item.first
            }
            if (item != null) recordFailure(rkey)  //黑图按渠道失败, 不冒泡
            //sdapi/v1/txt2img 兜底
            val body2 = gson.toJson(
                mapOf(
                    "prompt" to prompt,
                    "width" to width,
                    "height" to height,
                    "steps" to 25,
                    "cfg_scale" to 1,
                    "sampler_name" to "euler",
                    "scheduler" to "simple",
                    "seed" to -1,
                    "batch_size" to 1
                )
            )
            val data2 = withTimeoutOrNull(RACE_TIMEOUT_MS) {
                postJsonRequest("$base/sdapi/v1/txt2img", body2, null)
            } ?: run {
                recordFailure(rkey)
                return null
            }
            val obj = parseJson(data2) ?: run {
                recordFailure(rkey)
                return null
            }
            val b64 = obj.safeArr("images")?.get(0)?.let { runCatching { it.asString }.getOrNull() }
            if (b64 != null) {
                recordSuccess(rkey)
                comboSuccess(c)
                val bytes = decodeB64(b64)
                if (isBlackImage(bytes)) {
                    recordFailure(rkey)  //黑图按渠道失败, 不冒泡
                    null
                } else bytes
            } else null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            recordFailure(rkey)
            comboSlow(c)
            //本地慢死也计耗时样本(喂慢死保护)
            val cost = System.currentTimeMillis() - t0
            if (cost >= 5_000L) recordModelTime("local", "qwen-sdcpp", cost)
            LogUtils.d(TAG, "local fail: $base ${cost}ms ${e.message}")
            null
        } finally {
            //本地专家通常 30-50s；超过慢阈值视为慢，连 COMBO_SLOW_MAX 次下线
            if (System.currentTimeMillis() - t0 >= COMBO_SLOW_MS) comboSlow(c)
        }
    }

    // ---- HTTP ----
    //每服务器并发闸：同一 host 同时最多 2 个请求（不论多少 key），防止瞬时开火触发上游风控
    private val serverSemaphores = ConcurrentHashMap<String, Semaphore>()
    private fun semaphoreFor(url: String): Semaphore {
        val host = try {
            java.net.URI(url).host ?: url
        } catch (e: Exception) {
            url
        }
        //实测 agnes .cn 3 并行 9~10s 全成功: 并发闸从 2 放宽到 3(仅 agnes, 其它站仍 2)
        return if (host.contains("agnes-ai")) serverSemaphores.getOrPut(host) { Semaphore(3) }
        else serverSemaphores.getOrPut(host) { Semaphore(2) }
    }

    //agnes 限流：.cn/.com 是两个不同服务器, 各自最多 2 并发(信号闸)且每分钟 ≤8 个请求(滑动窗口)
    private const val AGNES_RATE_PER_MIN = 8
    private val agnesRequestTimes = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private fun isAgnesHost(url: String): Boolean = try {
        (java.net.URI(url).host ?: "").contains("agnes-ai")
    } catch (e: Exception) {
        false
    }

    private suspend fun rateGate(url: String) {
        if (!isAgnesHost(url)) return
        val host = try {
            java.net.URI(url).host ?: url
        } catch (e: Exception) {
            url
        }
        val q = agnesRequestTimes.getOrPut(host) { ArrayDeque() }
        while (true) {
            val wait: Long
            synchronized(q) {
                val now = System.currentTimeMillis()
                while (q.isNotEmpty() && now - q.first() > 60_000L) q.removeFirst()
                wait = if (q.size < AGNES_RATE_PER_MIN) {
                    q.addLast(now)
                    0L
                } else {
                    60_000L - (now - q.first()) + 200L
                }
            }
            if (wait <= 0L) return
            kotlinx.coroutines.delay(wait)
        }
    }

    // 同一模型(host+model)生图限流: 短时间对同一模型发太多请求会被上游限流,
    // 导致整批无响应且白烧额度。同模型两次请求至少隔 6s(并发排队等, 不放弃);
    // 排队超 30s 放弃换渠道——1.3.16 的 10s 放弃让 5 并发预取全部瞬间自杀
    // (实测日志满屏"限流排队超限", 就绪率归零)
    private const val IMAGE_MODEL_MIN_INTERVAL_MS = 6_000L
    private const val IMAGE_MODEL_GATE_MAX_WAIT_MS = 30_000L
    private val imageModelLastAt = ConcurrentHashMap<String, Long>()
    private val imageModelGateLock = Any()

    /** true=已获准发请求; false=排队超 30s, 调用方换渠道/模型 */
    private suspend fun imageModelGate(base: String, model: String): Boolean {
        val host = try {
            java.net.URI(base).host ?: base
        } catch (e: Exception) {
            base
        }
        val key = "$host|$model"
        val deadline = System.currentTimeMillis() + IMAGE_MODEL_GATE_MAX_WAIT_MS
        while (true) {
            var wait: Long
            synchronized(imageModelGateLock) {
                val now = System.currentTimeMillis()
                val last = imageModelLastAt[key] ?: 0L
                wait = last + IMAGE_MODEL_MIN_INTERVAL_MS - now
                if (wait <= 0L) {
                    imageModelLastAt[key] = now
                }
            }
            if (wait <= 0L) return true
            if (System.currentTimeMillis() >= deadline) return false
            kotlinx.coroutines.delay(wait.coerceAtMost(deadline - System.currentTimeMillis()).coerceAtLeast(1L))
        }
    }

    /**
     * 自动生图协程(带 GenWorkMarker)的 HTTP 调用统一入口:
     * - 登记到 genCalls, 关窗 shutdownAll() 时 call.cancel() 立即打断阻塞中的请求
     * - 关窗后拒绝发起新请求(用户手动检测不带标记, 不受影响)
     */
    private suspend fun executeCall(client: okhttp3.OkHttpClient, request: Request): okhttp3.Response {
        if (currentCoroutineContext()[GenWorkMarker] == null) {
            return client.newCall(request).execute()
        }
        if (!PicGenConfig.windowShow || !currentCoroutineContext().isActive) {
            throw kotlinx.coroutines.CancellationException("图片窗口已关闭")
        }
        val call = client.newCall(request)
        genCalls.add(call)
        //协程被取消(竞速落败/翻页/关窗)时立即取消 HTTP 请求, 不能在后台跑完白烧生图额度
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            if (it != null) call.cancel()
        }
        try {
            return call.execute()
        } catch (e: java.io.IOException) {
            if (!PicGenConfig.windowShow) {
                throw kotlinx.coroutines.CancellationException("图片窗口已关闭", e)
            }
            if (!currentCoroutineContext().isActive) {
                throw kotlinx.coroutines.CancellationException("请求已取消", e)
            }
            throw e
        } finally {
            cancelHandle?.dispose()
            genCalls.remove(call)
        }
    }

    private suspend fun postJsonRequest(url: String, json: String, token: String?): String {
        val builder = Request.Builder().url(url)
        builder.postJson(json)
        if (token != null) builder.header("Authorization", "Bearer $token")
        val request = builder.build()
        rateGate(url)
        semaphoreFor(url).withPermit {
            val doCall: suspend (okhttp3.OkHttpClient) -> okhttp3.Response = { cl ->
                executeCall(
                    cl.newBuilder()
                        .callTimeout(IMG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .readTimeout(IMG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .build(),
                    request
                )
            }
            val client = clientFor(url)
            var response = doCall(client)
            //404 且响应像 "model is not found": 连接池可能复用了首建时被污染的 TLS 会话
            //(模拟器实测: 同IP同key同body, app内连续404而PC真OkHttp新进程200; GET /v1/models 却 200)
            //用全新 client(无连接池, 强制新 TLS 握手)重试一次
            if (response.code == 404) {
                val retryBody = runCatching { response.body?.string()?.take(120) }.getOrDefault("")
                response.close()
                //安全修复(1.2.99): 日志去掉 body 片段与 key 尾号(OpenAPI/上游错误体够用,
                //请求体含提示词片段, LogUtils 落盘后外部可读)
                LogUtils.d(TAG, "404重试(新连接): $url err=$retryBody")
                val fresh = client.newBuilder()
                    .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
                    .callTimeout(IMG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .readTimeout(IMG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .build()
                response = doCall(fresh)
                if (!response.isSuccessful) {
                    val errBody = try { response.body?.string()?.take(120) } catch (e: Exception) { "" }
                    LogUtils.d(TAG, "404诊断(重试后): $url err=$errBody")
                    response.close()
                    throw IllegalStateException("HTTP 404 $errBody")
                }
            }
            response.use {
                if (!it.isSuccessful) {
                    val errBody = try { it.body?.string()?.take(120) } catch (e: Exception) { "" }
                    LogUtils.d(TAG, "404诊断: $url err=$errBody")
                    throw IllegalStateException("HTTP ${it.code} $errBody")
                }
                return it.body?.string() ?: throw IllegalStateException("空响应")
            }
        }
    }

    private suspend fun fetchBytes(url: String): ByteArray {
        val request = Request.Builder().url(url).build()
        executeCall(clientFor(url), request).use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            return response.body?.bytes() ?: throw IllegalStateException("空响应")
        }
    }

    /** 解析生图响应：b64_json / url / NIM artifacts 三格式 */
    private suspend fun parseImageResponse(data: String): Pair<ByteArray, Unit>? {
        val obj = parseJson(data) ?: return null
        //防 CCE(手机实测 "失败: ClassCastException"): data 数组元素可能是字符串等
        //非对象(错误响应体/代理干扰), arr[0].asJsonObject 直接抛 ClassCastException
        //一路冒泡到 genFor 显示失败。统一 runCatching, 失败按"响应无图"处理
        val arr = obj.safeArr("data")
        if (arr != null && arr.size() > 0) {
            val item = runCatching { arr[0].asJsonObject }.getOrNull()
            val b64 = item?.get("b64_json")?.takeIf { !it.isJsonNull }
                ?.let { runCatching { it.asString }.getOrNull() }
            if (!b64.isNullOrEmpty()) {
                return decodeB64(b64) to Unit
            }
            val url = item?.get("url")?.takeIf { !it.isJsonNull }
                ?.let { runCatching { it.asString }.getOrNull() }
            if (!url.isNullOrEmpty()) {
                return fetchBytes(url) to Unit
            }
        }
        //NIM 原生格式：{"artifacts":[{"base64":"…"}]}
        val arts = obj.safeArr("artifacts")
        if (arts != null && arts.size() > 0) {
            val b64 = runCatching { arts[0].asJsonObject }.getOrNull()
                ?.get("base64")?.takeIf { !it.isJsonNull }
                ?.let { runCatching { it.asString }.getOrNull() }
            if (!b64.isNullOrEmpty()) return decodeB64(b64) to Unit
        }
        return null
    }

    // ---- 竞速工具：任一 async 成功即返回，其余 cancel ----
    private suspend fun raceFirst(
        deferred: List<Deferred<Any?>>,
        ok: (Any?) -> Boolean
    ): Any? {
        if (deferred.isEmpty()) return null
        val winner = CompletableDeferred<Any?>()
        val mainJob = genScope.launch {
            try {
                val done = ArrayList<Deferred<Any?>>()
                while (done.size < deferred.size) {
                    val pending = deferred.filter { !it.isCompleted && it !in done }
                    if (pending.isEmpty()) break
                    val (d, r) = select {
                        pending.forEach { p ->
                            p.onAwait { p to it }
                        }
                    }
                    done.add(d)
                    if (ok(r)) {
                        winner.complete(r)
                        return@launch
                    }
                }
                winner.complete(null)
            } catch (e: Exception) {
                winner.completeExceptionally(e)
            }
        }
        return try {
            winner.await()
        } finally {
            //父协程被取消(翻页/关窗超时)也走这里: 收掉所有竞速子任务, 不留在后台继续烧请求
            mainJob.cancel()
            deferred.filter { it.isActive }.forEach { it.cancel() }
        }
    }

    // ---- 冷却路由 ----
    private suspend fun routeAvailable(rkey: String): Boolean = routeMutex.withLock {
        val until = cooldownUntil[rkey] ?: 0
        until <= System.currentTimeMillis()
    }

    private suspend fun recordSuccess(rkey: String) = routeMutex.withLock {
        failCount.remove(rkey)
        cooldownUntil.remove(rkey)
    }

    private suspend fun recordFailure(rkey: String) = routeMutex.withLock {
        val fails = (failCount[rkey] ?: 0) + 1
        failCount[rkey] = fails
        if (fails >= MAX_FAIL) {
            cooldownUntil[rkey] = System.currentTimeMillis() + COOLDOWN_SEC * 1000
            failCount.remove(rkey)
        }
    }

    // ---- 工具 ----
    private fun pageKey(text: String): String {
        val digest = MessageDigest.getInstance("MD5")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 拼图背景：取缓存中与当前页"最相关"的 16 张图拼成 4x4。
     * 相关度 = |章差|*大权重 + |字符位置差|（同章、位置近者优先，跨章靠后）。
     * @param currentKey 当前页 key（"c{ch}@p{pos}"）
     * @param offset 轮换偏移：每 30s +1，改变取图起始位置实现背景更替
     */
    fun buildMosaic(currentKey: String, offset: Int): Bitmap? {
        val cur = parseKeyPos(currentKey) ?: return null
        //只拼本书的图: key 带书前缀后, 其他书的图拼进来对"相关度排序"毫无意义,
        //用户看到的是一堆不相干画面的马赛克。老 key(无前缀)退化为全库——新书第一张图
        //生成完才有带前缀的缓存, 首屏拼图允许用老缓存顶一下
        val bookPrefix = Regex("""^b[\w]+-""").find(currentKey)?.value
        val files: List<File> = cacheDir.listFiles { f -> f.extension == "png" }?.toList() ?: return null
        var own = files.filter { f ->
            bookPrefix != null && f.nameWithoutExtension.startsWith(bookPrefix)
        }
        if (own.isEmpty()) own = files
        val scored = own.mapNotNull { f ->
            val (ch, pos) = parseKeyPos(f.nameWithoutExtension) ?: return@mapNotNull null
            val d = kotlin.math.abs(ch - cur.first) * 1_000_000L + kotlin.math.abs(pos - cur.second)
            Triple(d, f, ch)
        }.sortedBy { it.first }
        if (scored.isEmpty()) return null
        val cell = 256
        val mosaic = Bitmap.createBitmap(cell * 4, cell * 4, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(mosaic)
        val paint = android.graphics.Paint().apply { isAntiAlias = true; isFilterBitmap = true }
        //直接缩放画到格子: 原来每格 centerCrop 生成中间位图再画, 16 格×每 30s 一轮纯浪费
        val dst = android.graphics.RectF()
        val src = android.graphics.Rect()
        for (i in 0 until 16) {
            val (_, f, _) = scored[(offset * 16 + i) % scored.size]
            val bmp = decodeScaled(f, cell)
            if (bmp != null) {
                val s = minOf(bmp.width, bmp.height)
                src.set((bmp.width - s) / 2, (bmp.height - s) / 2,
                    (bmp.width + s) / 2, (bmp.height + s) / 2)
                dst.set((i % 4) * cell.toFloat(), (i / 4) * cell.toFloat(),
                    (i % 4) * cell + cell.toFloat(), (i / 4) * cell + cell.toFloat())
                canvas.drawBitmap(bmp, src, dst, paint)
                bmp.recycle()
            }
        }
        return mosaic
    }

    /** 解析 "c{ch}@p{pos}" → (ch, pos) */
    private fun parseKeyPos(key: String): Pair<Int, Int>? {
        //新 key "b{hash}-c{ch}@p{pos}"(书前缀防跨书撞 key), 老 key "c{ch}@p{pos}" 也认
        val m = Regex("""^(?:b[\w]+-)?c(\d+)@p(\d+)$""").find(key) ?: return null
        return m.groupValues[1].toInt() to m.groupValues[2].toInt()
    }

    private fun decodeScaled(f: File, size: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opts)
        var sample = 1
        while (opts.outWidth / (sample * 2) >= size && opts.outHeight / (sample * 2) >= size) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(f.absolutePath, o2)
    }

    /** 居中裁剪成正方形 */
    private fun centerCrop(src: Bitmap, size: Int): Bitmap {
        val s = minOf(src.width, src.height)
        val x = (src.width - s) / 2
        val y = (src.height - s) / 2
        return Bitmap.createBitmap(src, x, y, s, s)
    }

    private fun decodeB64(b64: String): ByteArray = Base64.decode(b64, Base64.NO_WRAP)

    private fun decodeFile(f: File): Bitmap? = BitmapFactory.decodeFile(f.absolutePath)

    private fun decodeBytes(bytes: ByteArray): Bitmap? =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

    /** 全黑图检测（移植自 LayaAir Cache.ts：低采样均值） */
    private fun isBlackImage(bytes: ByteArray): Boolean {
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return false
        //一次性取整块像素再采样: getPixel 逐点走 JNI, 大图慢一个数量级
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        bmp.recycle()
        val step = (w * h / 100).coerceAtLeast(1)
        var sum = 0L
        var sampled = 0
        var i = 0
        while (i < pixels.size) {
            val px = pixels[i]
            sum += (px shr 16 and 0xFF) + (px shr 8 and 0xFF) + (px and 0xFF)
            sampled++
            i += step
        }
        val avg = if (sampled == 0) 255.0 else sum.toDouble() / sampled / 3.0
        return avg < 8.0   //均值 < 8 视为全黑
    }

    private suspend fun status(key: String, s: String) {
        withContext(Dispatchers.Main + NonCancellable) { onStatus?.invoke(key, s) }
    }

    /** UI 取图: 内存优先, 磁盘回退(回填内存)——否则重启后/内存LRU挤出后,
     * 磁盘明明有图却转圈重新生成(用户实测: 马赛克里能看到图, 窗口却空白) */
    fun cachedBitmap(cacheKey: String): Bitmap? {
        memCache.get(cacheKey)?.let { return it }
        val file = File(cacheDir, "$cacheKey.png")
        if (!file.exists()) return null
        val bmp = try {
            decodeFile(file)
        } catch (e: Exception) {
            null
        }
        if (bmp != null) {
            memCache.put(cacheKey, bmp)
            return bmp
        }
        //解码失败=损坏文件: isReady 只查 exists, 会永远跳过重生成→窗口永久空白。
        //删掉它, 下一轮 prefetchPass 视为未就绪重新生成
        try { file.delete() } catch (e: Exception) { /* 删不掉无妨 */ }
        LogUtils.d(TAG, "缓存图损坏已删: $cacheKey")
        return null
    }

    /** 生图任务表占用数量（预读放量用） */
    fun isBusy(threshold: Int): Boolean = jobs.size >= threshold

    /**
     * 横竖屏续显: 把切换前那张图认领为当前页 key。
     *
     * 和"位移容错"不同, 这里**故意**写缓存: 旋转只改了分页, 阅读位置没变,
     * 老图就是这页该有的图。不认领的话竖版整页图在横版全判 MISS 重新生成
     * (57 张图白烧), 用户看到的就是"切个方向又开始生图"。
     * 内存立即生效, 磁盘拷贝扔后台。
     */
    fun adoptCache(newKey: String, fromKey: String) {
        if (newKey == fromKey) return
        val dst = File(cacheDir, "$newKey.png")
        if (dst.exists()) return
        memCache.get(fromKey)?.let { memCache.put(newKey, it) }
        genInfoCache[fromKey]?.let { genInfoCache.putIfAbsent(newKey, it) }
        val src = File(cacheDir, "$fromKey.png")
        if (!src.exists()) return
        scope.launch {
            runCatching {
                //临时名+改名: 直接 copyTo 目标, 半截文件被 cachedBitmap 的损坏检测
                //delete 掉 → 图被误删重新生成(用户实测"退回丢图"); rename 原子生效
                val tmp = File(cacheDir, "$newKey.tmp")
                src.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(dst)) tmp.delete()
            }.onSuccess { LogUtils.d(TAG, "横竖屏续显 $fromKey → $newKey") }
        }
    }

    /**
     * 同上, 但阈值降到 0.55 且**认领写缓存**: 用户调边距/字号/行距后页边界只挪几行,
     * 相同的内容换了新 key, 若不认领, 整章几十张图全部重新生成(纯烧模型)。
     * 0.55 = "差一两行"的页面; 邻页(同段文字占比 <40%)到不了这个分。
     * 阈值比展示容错(0.90)激进: 写缓存错了会顶掉一张本该新生成的图, 但对比整章
     * 重新生成的代价, 偶尔多认领一张邻页是可接受的。
     */
    suspend fun adoptBestCachedMatch(chapterIndex: Int, pageText: String, newKey: String): String? {
        val bookPrefix = newKey.substringBefore("-c")
        val src = matchShiftedCache(chapterIndex, pageText, bookPrefix, minScore = 0.55) ?: return null
        if (src != newKey) adoptCache(newKey, src)
        return src
    }

    /**
     * 相似度匹配核心: 在同章缓存文件里找与 pageText 最像的 key。
     * @param bookPrefix 本书 key 前缀("b{hash}"), 候选必须同书——只按章号过滤会把
     * 别书同章号的图顶上来(用户实测: 新书用了旧书的图)。老 key(无前缀)不再参与。
     * @param minScore 最低 Jaccard 三元组相似度
     */
    private suspend fun matchShiftedCache(
        chapterIndex: Int,
        pageText: String,
        bookPrefix: String,
        minScore: Double = 0.90
    ): String? = withContext(Dispatchers.IO) {
        val prefix = "c$chapterIndex@p"
        val cands = cacheDir.list()?.filter { f ->
            f.endsWith(".png") && f.startsWith("$bookPrefix-") && f.contains("-$prefix")
        } ?: return@withContext null
        if (cands.isEmpty() || pageText.isBlank()) return@withContext null
        val book = ReadBook.book ?: return@withContext null
        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, chapterIndex)
            ?: return@withContext null
        val content = BookHelp.getContent(book, chapter) ?: return@withContext null
        val target = triGrams(pageText)
        if (target.isEmpty()) return@withContext null
        var bestKey: String? = null
        var bestScore = minScore
        val window = pageText.length + 80
        for (f in cands) {
            val pos = f.removeSuffix(".png").substringAfterLast("@p").toIntOrNull() ?: continue
            if (pos >= content.length) continue
            val seg = content.substring(pos, minOf(content.length, pos + window))
            val score = jaccard(target, triGrams(seg))
            if (score > bestScore) {
                bestScore = score
                bestKey = f.removeSuffix(".png")
            }
        }
        if (bestKey != null) LogUtils.d(TAG, "位移容错命中: $bestKey (${"%.2f".format(bestScore)})")
        bestKey
    }

    /**
     * 调度侧整批复用: 预取前对未就绪页逐页跑 [matchShiftedCache](0.90),
     * 命中即 adoptCache 认领——用户改边距/字号后整章页 key 全变, 这里把
     * 老图搬进新 key, 预取循环看到的就是"已就绪", 不再打模型。
     * 每轮预取都重扫: 翻页/换书后新出现的 miss 页持续被搬。
     */
    private suspend fun reuseShiftedCaches() {
        //只搬本页组里"文字够长"且未就绪的页; 认领后 isReady 命中, 下一轮 todo 自动缩小
        val todo = lastPages.filter { it.second.length >= 20 && !isReady(it.first) }
        if (todo.isEmpty()) return
        var reused = 0
        for ((key, text) in todo) {
            val chapterIndex = key.substringAfterLast("-c").substringBefore("@").toIntOrNull()
            if (chapterIndex == null) continue
            val bookPrefix = key.substringBefore("-c")
            val src = matchShiftedCache(chapterIndex, text, bookPrefix) ?: continue
            if (src != key) {
                adoptCache(key, src)
                reused++
                //认领即就绪: 撤掉该页可能在途的生图任务, 不再白打模型
                jobsMutex.withLock { jobs.remove(key) }?.cancel()
            }
        }
        if (reused > 0) {
            LogUtils.d(TAG, "排版复用: $reused/${todo.size} 张老图直接认领, 免重新生成")
        }
    }

    private fun triGrams(s: String): Set<String> {
        val t = s.filterNot { it.isWhitespace() }
        if (t.length < 3) return emptySet()
        val set = HashSet<String>(t.length)
        for (i in 0..t.length - 3) set.add(t.substring(i, i + 3))
        return set
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var inter = 0
        for (g in a) if (b.contains(g)) inter++
        return inter.toDouble() / (a.size + b.size - inter)
    }
    /** 某页生图信息："提示词\n来源(model@site)"，未记录返回 null（图片窗口诊断层用） */
    fun infoFor(cacheKey: String): String? = genInfoCache[cacheKey]

    /** Gson 解析 JSON 字符串为 JsonObject */
    private fun parseJson(data: String?): JsonObject? {
        if (data.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(data).asJsonObject
        } catch (e: Exception) {
            null
        }
    }

    //Gson 的 getAsJsonArray(name)/getAsJsonObject(name) 是 (JsonArray)members[name] 强转,
    //成员类型不符直接 ClassCastException(手机实测报错来源)。统一走安全取值
    private fun JsonObject.safeArr(name: String): JsonArray? =
        runCatching { getAsJsonArray(name) }.getOrNull()

    private fun JsonObject.safeObj(name: String): JsonObject? =
        runCatching { getAsJsonObject(name) }.getOrNull()
}
