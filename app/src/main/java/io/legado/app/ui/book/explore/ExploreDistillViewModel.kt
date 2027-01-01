package io.legado.app.ui.book.explore

import android.app.Application
import androidx.lifecycle.MutableLiveData
import io.legado.app.base.BaseViewModel
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.source.HotTop100
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapLatest
import java.util.concurrent.ConcurrentHashMap

/**
 * 蒸馏100书站: 选100优质发现站 → 栏目归一化合并 → 点栏目并行抓各站第一页 → 跨源去重。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ExploreDistillViewModel(application: Application) : BaseViewModel(application) {

    data class Kind(val title: String, val sourceCount: Int, var selected: Boolean = false)

    val kindsData = MutableLiveData<List<Kind>>()
    /** 聚合后的书目(含排序元数据) */
    val booksData = MutableLiveData<List<HotTop100.AggBook>>()
    /** 抓取状态: null=未在扫, 否则 done/total; 用户点「停止扫描」后置 FINISHED */
    val fetchState = MutableLiveData<Pair<Int, Int>?>()
    /** 已停止(展示已扫到的), 再次点栏目时重置 */
    var scanStopped = false
        private set

    companion object {
        /** 已扫完全部源的标记值 */
        const val FETCH_DONE = Int.MIN_VALUE
    }

    var sources: List<BookSource> = emptyList()
        private set

    val bookshelf: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var fetchJob: io.legado.app.help.coroutine.Coroutine<*>? = null

    init {
        execute {
            appDb.bookDao.flowAll().mapLatest { books ->
                val keys = arrayListOf<String>()
                books.filterNot { it.isNotShelf }.forEach {
                    keys.add("${it.name}-${it.author}")
                    keys.add(it.name)
                }
                keys
            }.catch {
                io.legado.app.constant.AppLog.put("蒸馏站获取书架数据失败", it)
            }.collect {
                bookshelf.clear()
                bookshelf.addAll(it)
            }
        }
    }

    fun initData() {
        if (sources.isNotEmpty()) return
        execute {
            sources = HotTop100.selectSources()
            val kinds = HotTop100.collectKinds(sources).map { Kind(it.title, it.sourceCount) }
            kindsData.postValue(kinds)
        }.onError {
            kindsData.postValue(emptyList())
        }
    }

    fun selectKind(kind: Kind) {
        fetchJob?.cancel()
        booksData.postValue(emptyList())
        scanStopped = false
        kindsData.value?.forEach { it.selected = it.title == kind.title }
        kindsData.postValue(kindsData.value)
        if (sources.isEmpty()) return
        fetchState.postValue(0 to sources.size)
        fetchJob = execute {
            HotTop100.fetchKind(kind.title, sources) { agg ->
                booksData.postValue(agg)
            }
        }
    }

    /** 用户点「停止扫描」: 取消抓取任务, 保留已聚合到的书目直接展示 */
    fun stopScan() {
        fetchJob?.cancel()
        scanStopped = true
        //进度条换成"已停止"终态: Activity 据此把进度条替换为提示行
        val last = HotTop100.progress.value
        fetchState.postValue(FETCH_DONE to (last?.done ?: 0))
    }

    fun isInBookShelf(name: String, author: String): Boolean {
        return if (author.isNotBlank()) {
            bookshelf.contains("$name-$author")
        } else {
            bookshelf.contains(name)
        }
    }

    override fun onCleared() {
        super.onCleared()
        fetchJob?.cancel()
    }
}
