package io.legado.app.help.picgen

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.utils.LogUtils
import splitties.init.appCtx
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 生图策略自进化引擎(独立于 PicGenManager, 通过反射/公开接口最小侵入接入):
 *
 * 核心: 策略 = 一组可调参数(旋钮); 每 3 分钟一轮:
 *   1. 评估: 上一轮探针策略的就绪率 vs 应用前——好则保留入库, 差则回滚
 *   2. 决策: 当前诊断+统计 → 策略库中找历史最优; 没有则本地爬山变异
 *   3. 应用: 新策略作为探针生效, 下一轮评估
 * 策略库持久化(picgen_strategy.json), 重启后历史最优直接复用——
 * 系统"记得"什么参数组合在自己环境里效果最好。
 */
object StrategyEvolver {

    private const val TAG = "StrategyEvolver"
    private val gson = Gson()

    /** 策略: 全部可调旋钮(与 PicGenManager.knob* 对应) */
    data class Strategy(
        val maxConcurrent: Int = 5,      //1..5 并发任务上限
        val horizonPad: Int = 6,          //2..10 视界=步长+pad
        val fill: Int = 1,                 //0/1 空闲容量填充
        val backoffSec: Int = 60           //20..120 失败退避
    ) {
        fun key(): String = "$maxConcurrent|$horizonPad|$fill|$backoffSec"
    }

    /** 策略评估记录 */
    data class Record(
        val strategy: Strategy,
        var bestRate: Int,        //该策略历史最高就绪率
        var visits: Int,          //被选用次数
        var lastTriedAt: Long     //最后试用时间(避免短期重复)
    )

    private val strategyFile: File by lazy {
        File(appCtx.filesDir, "picgen_strategy.json")
    }

    /** 策略库: key -> 记录(持久化, 最近 20 条按 bestRate 降序) */
    private val store = ConcurrentHashMap<String, Record>()
    private var loaded = false

    /** 当前生效策略 + 应用前就绪率(A/B 基线) */
    private var current: Strategy = Strategy()
    private var baselineRate: Int = -1
    private var evaluating = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            if (!strategyFile.exists()) return
            val arr = JsonParser.parseString(strategyFile.readText()).asJsonArray
            for (el in arr) {
                val o = el.asJsonObject
                val s = Strategy(
                    o.get("maxConcurrent")?.asInt ?: 5,
                    o.get("horizonPad")?.asInt ?: 6,
                    o.get("fill")?.asInt ?: 1,
                    o.get("backoffSec")?.asInt ?: 60
                )
                store[s.key()] = Record(s, o.get("bestRate")?.asInt ?: 0, o.get("visits")?.asInt ?: 0,
                    o.get("lastTriedAt")?.asLong ?: 0L)
            }
            LogUtils.d(TAG, "策略库加载: ${store.size} 条")
        } catch (e: Exception) {
            LogUtils.d(TAG, "策略库加载失败: ${e.message}")
        }
    }

    private fun save() {
        try {
            val arr = JsonArray()
            store.values.sortedByDescending { it.bestRate }.take(20).forEach { r ->
                val o = JsonObject()
                o.addProperty("maxConcurrent", r.strategy.maxConcurrent)
                o.addProperty("horizonPad", r.strategy.horizonPad)
                o.addProperty("fill", r.strategy.fill)
                o.addProperty("backoffSec", r.strategy.backoffSec)
                o.addProperty("bestRate", r.bestRate)
                o.addProperty("visits", r.visits)
                o.addProperty("lastTriedAt", r.lastTriedAt)
                arr.add(o)
            }
            strategyFile.writeText(gson.toJson(arr))
        } catch (e: Exception) {
            LogUtils.d(TAG, "策略库保存失败: ${e.message}")
        }
    }

    /**
     * 进化一轮(由 PicGenManager 进化循环每 3 分钟调用, 替代原 LLM 直接调参):
     * @param currentRate 本轮就绪率(0-100), -1=无样本
     * @param diagnosis 诊断信号文本(喂决策参考+日志)
     * @return 需要应用的新策略(带范围钳制), null=维持现状
     */
    fun evolve(currentRate: Int, diagnosis: String): Strategy? {
        ensureLoaded()
        val now = System.currentTimeMillis()

        // 1. 评估上一轮探针
        if (evaluating && currentRate in 0..100) {
            evaluating = false
            val rec = store.getOrPut(current.key()) { Record(current, 0, 0, 0) }
            rec.visits++
            rec.lastTriedAt = now
            if (currentRate > rec.bestRate) {
                rec.bestRate = currentRate
                LogUtils.d(TAG, "策略刷新最优: ${current.key()} → ${currentRate}%")
            }
            save()
            if (baselineRate in 0..100 && currentRate < baselineRate - 10) {
                // 探针显著变差: 本轮不选它, 下轮换(不立即回滚——就绪率窗口有滞后,
                // 变差也可能是渠道抖动; 策略库的 bestRate 已记录真实水平)
                LogUtils.d(TAG, "探针变差 ${baselineRate}%→$currentRate%: ${current.key()} 降权")
            } else {
                LogUtils.d(TAG, "探针有效 ${baselineRate}%→$currentRate%: ${current.key()} 保留")
            }
        }

        // 2. 样本不足: 不进化
        if (currentRate < 0) return null

        // 3. 决策: 探索 vs 利用
        //   概率随已探索策略数衰减: 库少多探索, 库足多利用最优
        val explored = store.size
        val exploreProb = (0.35 - explored * 0.02).coerceAtLeast(0.1)
        val next: Strategy = if (store.isNotEmpty() && Math.random() > exploreProb) {
            // 利用: 从 top3 历史最优里按 bestRate 加权挑一个近期未试的
            val candidates = store.values
                .sortedByDescending { it.bestRate }
                .take(3)
                .filter { now - it.lastTriedAt > 6 * 60_000L }  //6min 内试过的跳过
            if (candidates.isEmpty()) {
                mutate(current)
            } else {
                // bestRate 加权随机(避免死磕单一策略)
                val total = candidates.sumOf { (it.bestRate + 5).toDouble() }
                var r = Math.random() * total
                var picked = candidates[0]
                for (c in candidates) {
                    r -= (c.bestRate + 5)
                    if (r <= 0) { picked = c; break }
                }
                picked.strategy
            }
        } else {
            // 探索: 当前策略小步变异
            mutate(current)
        }

        // 4. 应用并登记为探针
        if (next.key() == current.key() && !evaluating) {
            // 变异没产生新东西: 维持
            return null
        }
        baselineRate = currentRate
        current = next
        evaluating = true
        LogUtils.d(TAG, "进化: 应用策略 ${next.key()} (就绪率${currentRate}%, 诊断[$diagnosis])")
        return next
    }

    /** 小步变异: 每个旋钮独立 1/2 概率 +/-1 步(带范围钳制) */
    private fun mutate(s: Strategy): Strategy {
        fun step(v: Int, min: Int, max: Int): Int {
            val d = listOf(-1, 0, 1).random()
            return (v + d).coerceIn(min, max)
        }
        return Strategy(
            step(s.maxConcurrent, 1, 5),
            step(s.horizonPad, 2, 10),
            if (Math.random() < 0.2) (1 - s.fill) else s.fill,  //fill 20% 概率翻转
            step(s.backoffSec, 20, 120)
        )
    }

    /** 当前策略(诊断/日志用) */
    fun currentStrategy(): Strategy = current
}
