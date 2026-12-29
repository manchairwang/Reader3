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
        kindsData.value?.forEach { it.selected = it.title == kind.title }
        kindsData.postValue(kindsData.value)
        if (sources.isEmpty()) return
        fetchJob = execute {
            HotTop100.fetchKind(kind.title, sources) { agg ->
                booksData.postValue(agg)
            }
        }    }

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
