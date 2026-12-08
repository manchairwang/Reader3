package io.legado.app

import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import java.io.File

/**
 * 用 app 自身解析引擎扫描所有发现页栏目:
 * 每个栏目实际拉一页, 记录解析出的书籍数。
 * 结果写到 external files dir/explore_scan.json
 */
class ExploreScanTest {

    private fun js(s: String) =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

    @Test
    fun scanAllKinds() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(ctx.getExternalFilesDir(null), "explore_scan.json")
        val sources: List<BookSource> = appDb.bookSourceDao.all
        val sem = Semaphore(10)
        val sb = StringBuilder("[\n")
        var first = true
        var done = 0

        fun appendLine(line: String) {
            synchronized(sb) {
                if (!first) sb.append(",\n")
                first = false
                sb.append(line)
            }
        }

        val jobs = ArrayList<kotlinx.coroutines.Deferred<Unit>>()
        for (src in sources) {
            val kinds = runCatching { src.exploreKinds() }.getOrElse { emptyList() }
            for (k in kinds) {
                val url = k.url?.takeIf { it.isNotBlank() } ?: continue
                jobs.add(async(Dispatchers.IO) {
                    sem.withPermit {
                        val books = withTimeoutOrNull(25_000L) {
                            runCatching { WebBook.exploreBookAwait(src, url, 1) }
                                .map { it.size }.getOrElse { -1 }
                        }
                        appendLine(
                            "{\"s\":${js(src.bookSourceName)},\"t\":${js(k.title ?: "")}," +
                                "\"u\":${js(url)},\"n\":${books ?: -2}}"
                        )
                        synchronized(sb) {
                            done++
                            if (done % 100 == 0) out.writeText("$sb\n]")
                        }
                    }
                })
            }
        }
        jobs.awaitAll()
        out.writeText("$sb\n]")
    }
}
