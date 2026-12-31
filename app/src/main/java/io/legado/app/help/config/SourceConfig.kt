package io.legado.app.help.config

import android.content.Context.MODE_PRIVATE
import androidx.core.content.edit
import splitties.init.appCtx

object SourceConfig {
    private val sp = appCtx.getSharedPreferences("SourceConfig", MODE_PRIVATE)
    fun setBookScore(origin: String, name: String, author: String, score: Int) {
        sp.edit {
            val preScore = getBookScore(origin, name, author)
            var newScore = score
            if (preScore != 0) {
                newScore = score - preScore
            }

            putInt(origin, getSourceScore(origin) + newScore)

            putInt("${origin}_${name}_${author}", score)
        }
    }

    fun getBookScore(origin: String, name: String, author: String): Int {
        return sp.getInt("${origin}_${name}_${author}", 0)
    }

    fun getSourceScore(origin: String): Int {
        return sp.getInt(origin, 0)
    }

    /**
     * 文本质量分：换源时用户校对选出的正确/错误用字累计
     */
    fun qualityScore(origin: String): Int {
        return sp.getInt("q_$origin", 0)
    }

    fun setQualityScore(origin: String, score: Int) {
        sp.edit { putInt("q_$origin", score) }
    }

    fun setSourceScore(origin: String, score: Int) {
        sp.edit { putInt(origin, score) }
    }

    fun qualityAdjust(origins: List<String>, correctOrigins: Set<String>) {
        sp.edit {
            origins.forEach { origin ->
                val delta = if (origin in correctOrigins) 2 else -1
                putInt("q_$origin", (qualityScore(origin) + delta).coerceAtLeast(-50))
            }
        }
    }


    fun removeSource(origin: String) {
        sp.all.keys.filter {
            it.startsWith(origin)
        }.let {
            sp.edit {
                it.forEach {
                    remove(it)
                }
            }
        }
    }


}