package io.legado.app.ui.book.changesource

import android.app.Application
import android.os.Bundle
import androidx.annotation.CallSuper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SearchBook
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.SearchScoreStore
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.primaryStr
import io.legado.app.help.book.releaseHtmlData
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.SourceConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.internString
import io.legado.app.utils.mapParallel
import io.legado.app.utils.mapParallelSafe
import io.legado.app.utils.onEachIndexed
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.min
import org.apache.commons.text.diff.CommandVisitor
import org.apache.commons.text.diff.EditScript
import org.apache.commons.text.diff.StringsComparator

@Suppress("MemberVisibilityCanBePrivate")
open class ChangeBookSourceViewModel(application: Application) : BaseViewModel(application) {
    companion object {
        //换源搜索并发数: 纯 IO 等网络, 高并发无内存代价; 上游默认 16 但被 MAX_THREAD=9 压制
        private const val SEARCH_CONCURRENCY = 24
        //单源搜索超时: 慢源快速丢弃, 不拖全场进度
        private const val SEARCH_TIMEOUT_MS = 30_000L
    }

    private val threadCount = AppConfig.threadCount
    private var searchPool: ExecutorCoroutineDispatcher? = null
    val searchStateData = MutableLiveData<Boolean>()
    var searchFinishCallback: ((isEmpty: Boolean) -> Unit)? = null
    var name: String = ""
    var author: String = ""
    private var fromReadBookActivity = false
    private var oldBook: Book? = null
    private var screenKey: String = ""
    private var bookSourceParts = arrayListOf<BookSourcePart>()
    val totalSourceCount: Int
        get() = bookSourceParts.size
    private var searchBookList = arrayListOf<SearchBook>()
    private val searchBooks = Collections.synchronizedList(arrayListOf<SearchBook>())
    private val tocMap = ConcurrentHashMap<String, List<BookChapter>>()
    // primaryStr -> 已加载目录的章节总数, 过滤缺当前章的源用(超过 30000 章上限 tocMap 不缓存, 这里仍记)
    private val tocChapterCountMap = ConcurrentHashMap<String, Int>()
    private val _changeSourceProgress = MutableStateFlow(0 to "")
    val changeSourceProgress = _changeSourceProgress.asStateFlow()
    private var tocMapChapterCount = 0
    private val contentProcessor by lazy {
        ContentProcessor.get(oldBook!!)
    }
    private var searchCallback: SourceCallback? = null
    private val chapterNumRegex = "^\\[(\\d+)]".toRegex()
    private val comparatorBase by lazy {
        compareByDescending<SearchBook> { getBookScore(it) }
            .thenByDescending { SourceConfig.qualityScore(it.origin) }
            .thenByDescending { SourceConfig.getSourceScore(it.origin) }
    }
    private val defaultComparator by lazy {
        comparatorBase.thenBy { it.originOrder }
    }
    private val wordCountComparator by lazy {
        //当前章字数多的排前面, 没取到字数(-1)的排后面; 同字数再按评分书源排序
        compareByDescending<SearchBook> { it.chapterWordCount }
            .thenByDescending { getBookScore(it) }
            .thenByDescending { SourceConfig.qualityScore(it.origin) }
            .thenByDescending { SourceConfig.getSourceScore(it.origin) }
            .thenBy { it.originOrder }
    }
    //响应快的排前面(-1 没测到的排最后), 同速再按质量排
    private val respondTimeComparator by lazy {
        compareByDescending<SearchBook> { it.respondTime > 0 }
            .thenBy { it.respondTime }
            .thenByDescending { SourceConfig.qualityScore(it.origin) }
            .thenBy { it.originOrder }
    }

    /** 按用户选择的排序方式取比较器(0质量 1网速 2字数) */
    private fun currentComparator(): Comparator<SearchBook> {
        return when (AppConfig.changeSourceSortMode) {
            1 -> respondTimeComparator
            2 -> wordCountComparator
            else -> defaultComparator
        }
    }
    private var task: Job? = null
    val bookMap = ConcurrentHashMap<String, Book>()
    val searchDataFlow = callbackFlow {

        searchCallback = object : SourceCallback {

            override fun searchSuccess(searchBook: SearchBook) {
                searchBook.releaseHtmlData()
                // 同一书源内同名同作者的多个结果去重，保留章节更多的一条
                val dup = searchBooks.firstOrNull {
                    it.origin == searchBook.origin && it.bookUrl != searchBook.bookUrl
                        && it.name == searchBook.name && it.author == searchBook.author
                }
                if (dup != null) {
                    if (chapterScore(searchBook) > chapterScore(dup)) {
                        searchBooks.remove(dup)
                        appDb.searchBookDao.delete(dup)
                    } else {
                        return
                    }
                }
                appDb.searchBookDao.insert(searchBook)
                when {
                    screenKey.isEmpty() -> searchBooks.add(searchBook)
                    searchBook.name.contains(screenKey) -> searchBooks.add(searchBook)
                    else -> return
                }
                trySend(arrayOf(searchBooks))
            }

            override fun upAdapter() {
                trySend(arrayOf(searchBooks))
            }

        }

        getDbSearchBooks().let {
            searchBooks.clear()
            searchBooks.addAll(it)
            trySend(arrayOf(searchBooks))
        }

        if (searchBooks.isEmpty()) {
            startSearch()
        }

        awaitClose {
            searchCallback = null
        }
    }.map {
        kotlin.runCatching {
            //排序方式: 0质量降序 1网速(响应快在前) 2字数降序; 字数模式需已加载字数
            val comparator = currentComparator()
            //屏蔽字数过少/过多的源: 只过滤显示, 不重新搜索
            val minWordCount = AppConfig.changeSourceMinWordCount
            val maxWordCount = AppConfig.changeSourceMaxWordCount
            //只留有当前阅读章节的源: 读书进度必须能无缝接上, 缺当前章的源没有意义
            val minChapterCount = minChapterCountForFilter()
            val showBooks = searchBooks.filter {
                ((minWordCount <= 0 || it.chapterWordCount >= minWordCount) &&
                    (maxWordCount <= 0 || it.chapterWordCount in 0 until maxWordCount)) &&
                    //章节数未知的源(详情页模式/旧数据)不隐藏, 已知且缺当前章的隐藏
                    (filterChapterCount(it).let { c -> c < 0 || c >= minChapterCount })
            }
            showBooks.sortedWith(comparator)
            showBooks.sortedWith(comparator)
        }.onFailure {
            AppLog.put("换源排序出错\n${it.localizedMessage}", it)
        }.getOrDefault(searchBooks)
    }.flowOn(IO)

    /**
     * 过滤阈值: 目标源目录章节数须达到的书内进度章号+1。
     * 读书页打开且有当前章标题时启用; 无进度信息(书架/详情进入)返回 0 不过滤
     */
    private fun minChapterCountForFilter(): Int {
        val book = oldBook
        if (book == null || !fromReadBookActivity) return 0
        if (book.durChapterTitle.isNullOrBlank()) return 0
        //单章换源模式按传入的 chapterIndex 判断
        val index = if (this is ChangeChapterSourceViewModel && this.chapterTitle.isNotBlank()) {
            this.chapterIndex
        } else {
            book.durChapterIndex
        }
        return if (index < 0) 0 else index + 1
    }

    /** 源目录章节数: 优先实时缓存, 其次持久化字段, 都没有返回 -1(不过滤时当作不足) */
    private fun filterChapterCount(searchBook: SearchBook): Int {
        tocChapterCountMap[searchBook.primaryStr()]?.let { return it }
        return searchBook.tocChapterCount
    }

    override fun onCleared() {
        super.onCleared()
        searchPool?.close()
    }

    @CallSuper
    open fun initData(arguments: Bundle?, book: Book?, fromReadBookActivity: Boolean) {
        arguments?.let { bundle ->
            bundle.getString("name")?.let {
                name = it
            }
            bundle.getString("author")?.let {
                author = it.replace(AppPattern.authorRegex, "")
            }
            this.fromReadBookActivity = fromReadBookActivity
            oldBook = book
        }
    }

    private fun initSearchPool() {
        //换源搜索是纯 IO 等网络, 不受全局 MAX_THREAD=9 限制: 24 路并发, 慢源 30s 丢弃
        searchPool = Executors.newFixedThreadPool(SEARCH_CONCURRENCY).asCoroutineDispatcher()
    }

    fun refresh(): Boolean {
        getDbSearchBooks().let {
            searchBooks.clear()
            searchBooks.addAll(it)
            searchCallback?.upAdapter()
        }
        return searchBooks.isEmpty()
    }

    /**
     * 搜索书籍
     */
    fun startSearch() {
        execute {
            stopSearch()
            if (searchBooks.isNotEmpty()) {
                appDb.searchBookDao.delete(*searchBooks.toTypedArray())
                searchBooks.clear()
            }
            searchCallback?.upAdapter()
            bookSourceParts.clear()
            tocMap.clear()
            tocChapterCountMap.clear()
            bookMap.clear()
            tocMapChapterCount = 0
            _changeSourceProgress.value = 0 to ""
            val searchGroup = AppConfig.searchGroup
            if (searchGroup.isBlank()) {
                bookSourceParts.addAll(appDb.bookSourceDao.allEnabledPart)
            } else {
                val sources = appDb.bookSourceDao.getEnabledPartByGroup(searchGroup)
                if (sources.isEmpty()) {
                    AppConfig.searchGroup = ""
                    bookSourceParts.addAll(appDb.bookSourceDao.allEnabledPart)
                } else {
                    bookSourceParts.addAll(sources)
                }
            }
            //发起顺序按综合优先级: 质量分(校对累计) > top100 检测分 > 响应快慢
            bookSourceParts.sortByDescending {
                val q = SourceConfig.qualityScore(it.bookSourceUrl)
                when {
                    q != 0 -> q * 1000L
                    else -> SearchScoreStore.score(it.bookSourceUrl) * 10 -
                        (it.respondTime / 1000)
                }
            }
            initSearchPool()
            search()
        }
    }

    fun startSearch(origin: String) {
        execute {
            stopSearch()
            bookSourceParts.clear()
            tocMap.clear()
            tocChapterCountMap.clear()
            bookMap.clear()
            tocMapChapterCount = 0
            bookSourceParts.add(appDb.bookSourceDao.getBookSourcePart(origin)!!)
            searchBooks.removeIf { it.origin == origin }
            initSearchPool()
            search()
        }
    }

    private fun search() {
        task = viewModelScope.launch(searchPool!!) {
            flow {
                for (bs in bookSourceParts) {
                    bs.getBookSource()?.let {
                        emit(it)
                    }
                }
            }.onStart {
                searchStateData.postValue(true)
            }.mapParallel(SEARCH_CONCURRENCY) {
                try {
                    withTimeout(SEARCH_TIMEOUT_MS) {
                        search(it)
                    }
                } catch (_: Throwable) {
                    currentCoroutineContext().ensureActive()
                }
                it
            }.onEachIndexed { index, value ->
                _changeSourceProgress.update { _ ->
                    index + 1 to value.bookSourceName
                }
            }.onCompletion {
                ensureActive()
                searchStateData.postValue(false)
                searchFinishCallback?.invoke(searchBooks.isEmpty())
            }.catch {
                AppLog.put("换源搜索出错\n${it.localizedMessage}", it)
            }.collect()
        }
    }

    private suspend fun search(source: BookSource) {
        val checkAuthor = AppConfig.changeSourceCheckAuthor
        val loadInfo = AppConfig.changeSourceLoadInfo
        val loadToc = AppConfig.changeSourceLoadToc
        val loadWordCount = AppConfig.changeSourceLoadWordCount
        val resultBooks = WebBook.searchBookAwait(
            source, name,
            filter = { fName, fAuthor ->
                fName == name && (!checkAuthor || fAuthor.contains(author))
            })
        resultBooks.forEach { searchBook ->
            when {
                loadInfo || loadToc || loadWordCount -> {
                    loadBookInfo(source, searchBook.toBook())
                }

                else -> {
                    searchCallback?.searchSuccess(searchBook)
                }
            }
        }
    }

    private suspend fun loadBookInfo(source: BookSource, book: Book) {
        if (book.tocUrl.isEmpty()) {
            WebBook.getBookInfoAwait(source, book)
        }
        if (AppConfig.changeSourceLoadToc || AppConfig.changeSourceLoadWordCount) {
            loadBookToc(source, book)
        } else {
            //从详情页里获取最新章节
            val searchBook = book.toSearchBook()
            searchCallback?.searchSuccess(searchBook)
        }
    }

    private suspend fun loadBookToc(source: BookSource, book: Book) {
        val chapters = WebBook.getChapterListAwait(source, book).getOrThrow()
        for (chapter in chapters) {
            chapter.internString()
        }
        if (tocMapChapterCount < 30000) {
            tocMapChapterCount += chapters.size
            tocMap[book.primaryStr()] = chapters
        }
        bookMap[book.primaryStr()] = book
        book.releaseHtmlData()
        tocChapterCountMap[book.primaryStr()] = chapters.size
        if (AppConfig.changeSourceLoadWordCount) {
            loadBookWordCount(source, book, chapters)
        } else {
            val searchBook = book.toSearchBook()
            searchCallback?.searchSuccess(searchBook)
        }
    }

    private suspend fun loadBookWordCount(
        source: BookSource,
        book: Book,
        chapters: List<BookChapter>
    ) = coroutineScope {
        val chapterIndex = if (fromReadBookActivity) {
            BookHelp.getDurChapter(oldBook!!, chapters)
        } else {
            chapters.lastIndex
        }
        val bookChapter = chapters[chapterIndex]
        var title = bookChapter.title.trim()
        if (title.length > 20) {
            title = title.substring(0, 20) + "…"
        }
        val startTime = System.currentTimeMillis()
        val pair = try {
            val nextChapterUrl = chapters.getOrNull(chapterIndex + 1)?.url
            var content = WebBook.getContentAwait(source, book, bookChapter, nextChapterUrl, false)
            content = contentProcessor.getContent(oldBook!!, bookChapter, content, false).toString()
            val len = content.length
            len to "[${chapterIndex + 1}] ${title}\n字数：${len}"
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            -1 to "[${chapterIndex + 1}] ${title}\n获取字数失败：${t.localizedMessage}"
        }
        val endTime = System.currentTimeMillis()
        val searchBook = book.toSearchBook().apply {
            chapterWordCountText = pair.second
            chapterWordCount = pair.first
            respondTime = (endTime - startTime).toInt()
            tocChapterCount = chapters.size
        }
        searchCallback?.searchSuccess(searchBook)
    }

    fun onLoadWordCountChecked(isChecked: Boolean) {
        if (isChecked) {
            startRefreshList(true)
        }
    }

    /**
     * 屏蔽字数阈值变化: 只重新过滤显示, 不重新搜索
     */
    fun onMinWordCountChanged() {
        searchCallback?.upAdapter()
    }

    /**
     * 刷新列表
     */
    fun startRefreshList(onlyRefreshNoWordCountBook: Boolean = false) {
        execute {
            stopSearch()
            searchBookList.clear()
            if (onlyRefreshNoWordCountBook) {
                searchBooks.filterTo(searchBookList) {
                    it.chapterWordCountText == null
                }
                searchBooks.removeIf { it.chapterWordCountText == null }
            } else {
                searchBookList.addAll(searchBooks)
                searchBooks.clear()
            }
            //质量分高的源先刷新
            searchBookList.sortByDescending { SourceConfig.qualityScore(it.origin) }
            searchCallback?.upAdapter()
            initSearchPool()
            refreshList()
        }
    }

    private fun refreshList() {
        task = viewModelScope.launch(searchPool!!) {
            flow {
                for (searchBook in searchBookList) {
                    emit(searchBook)
                }
            }.onStart {
                searchStateData.postValue(true)
            }.mapParallelSafe(SEARCH_CONCURRENCY) {
                val source = appDb.bookSourceDao.getBookSource(it.origin)!!
                withTimeout(SEARCH_TIMEOUT_MS) {
                    loadBookInfo(source, it.toBook())
                }
            }.onCompletion {
                searchStateData.postValue(false)
            }.catch {
                AppLog.put("换源刷新列表出错\n${it.localizedMessage}", it)
            }.collect()
        }
    }

    private fun chapterScore(searchBook: SearchBook): Int {
        tocMap[searchBook.primaryStr()]?.let { return it.size + 1 }
        return if (searchBook.chapterWordCount > 0) 1 else 0
    }

    private fun dedupeBySource(list: List<SearchBook>): List<SearchBook> {
        val result = arrayListOf<SearchBook>()
        for (sb in list) {
            val idx = result.indexOfFirst {
                it.origin == sb.origin && it.name == sb.name && it.author == sb.author
            }
            if (idx < 0) {
                result.add(sb)
            } else if (chapterScore(sb) > chapterScore(result[idx])) {
                result[idx] = sb
            }
        }
        return result
    }

    private fun getDbSearchBooks(): List<SearchBook> {
        return dedupeBySource(if (screenKey.isEmpty()) {
            if (AppConfig.changeSourceCheckAuthor) {
                appDb.searchBookDao.changeSourceByGroup(
                    name, author, AppConfig.searchGroup
                )
            } else {
                appDb.searchBookDao.changeSourceByGroup(
                    name, "", AppConfig.searchGroup
                )
            }
        } else {
            if (AppConfig.changeSourceCheckAuthor) {
                appDb.searchBookDao.changeSourceSearch(
                    name, author, screenKey, AppConfig.searchGroup
                )
            } else {
                appDb.searchBookDao.changeSourceSearch(
                    name, "", screenKey, AppConfig.searchGroup
                )
            }
        })
    }

    /**
     * 筛选
     */
    fun screen(key: String?) {
        screenKey = key?.trim() ?: ""
        execute {
            getDbSearchBooks().let {
                searchBooks.clear()
                searchBooks.addAll(it)
                searchCallback?.upAdapter()
            }
        }
    }

    fun startOrStopSearch() {
        if (task == null || !task!!.isActive) {
            startSearch()
        } else {
            stopSearch()
        }
    }

    fun stopSearch() {
        task?.cancel()
        searchPool?.close()
        searchStateData.postValue(false)
    }

    fun getToc(
        book: Book,
        onSuccess: (toc: List<BookChapter>, source: BookSource) -> Unit,
        onError: (e: Throwable) -> Unit
    ): Coroutine<Pair<List<BookChapter>, BookSource>> {
        return execute {
            val toc = tocMap[book.primaryStr()]
            if (toc != null) {
                val source = appDb.bookSourceDao.getBookSource(book.origin)
                return@execute Pair(toc, source!!)
            }
            val result = getToc(book).getOrThrow()
            tocMap[book.primaryStr()] = result.first
            tocChapterCountMap[book.primaryStr()] = result.first.size
            return@execute result
        }.onSuccess {
            onSuccess.invoke(it.first, it.second)
        }.onError {
            onError.invoke(it)
        }
    }

    suspend fun getToc(book: Book): Result<Pair<List<BookChapter>, BookSource>> {
        return kotlin.runCatching {
            val source = appDb.bookSourceDao.getBookSource(book.origin)
                ?: throw NoStackTraceException("书源不存在")
            if (book.tocUrl.isEmpty()) {
                WebBook.getBookInfoAwait(source, book)
            }
            val toc = WebBook.getChapterListAwait(source, book).getOrThrow()
            Pair(toc, source)
        }
    }

    fun disableSource(searchBook: SearchBook) {
        execute {
            appDb.bookSourceDao.getBookSource(searchBook.origin)?.let { source ->
                source.enabled = false
                appDb.bookSourceDao.update(source)
            }
            searchBooks.remove(searchBook)
            searchCallback?.upAdapter()
        }
    }

    fun topSource(searchBook: SearchBook) {
        execute {
            appDb.bookSourceDao.getBookSource(searchBook.origin)?.let { source ->
                val minOrder = appDb.bookSourceDao.minOrder - 1
                source.customOrder = minOrder
                searchBook.originOrder = source.customOrder
                appDb.bookSourceDao.update(source)
                updateSource(searchBook)
            }
            searchCallback?.upAdapter()
        }
    }

    fun bottomSource(searchBook: SearchBook) {
        execute {
            appDb.bookSourceDao.getBookSource(searchBook.origin)?.let { source ->
                val maxOrder = appDb.bookSourceDao.maxOrder + 1
                source.customOrder = maxOrder
                searchBook.originOrder = source.customOrder
                appDb.bookSourceDao.update(source)
                updateSource(searchBook)
            }
            searchCallback?.upAdapter()
        }
    }

    fun updateSource(searchBook: SearchBook) {
        appDb.searchBookDao.update(searchBook)
    }

    fun del(searchBook: SearchBook) {
        execute {
            SourceHelp.deleteBookSource(searchBook.origin)
            appDb.searchBookDao.delete(searchBook)
        }
        searchBooks.remove(searchBook)
        searchCallback?.upAdapter()
    }

    fun autoChangeSource(
        bookType: Int?,
        onSuccess: (book: Book, toc: List<BookChapter>, source: BookSource) -> Unit
    ) {
        execute {
            searchBooks.forEach {
                if (it.type == bookType) {
                    val book = it.toBook()
                    val result = getToc(book).getOrNull()
                    if (result != null) {
                        return@execute Triple(book, result.first, result.second)
                    }
                }
            }
            throw NoStackTraceException("没有有效源")
        }.onSuccess {
            onSuccess.invoke(it.first, it.second, it.third)
        }.onError {
            context.toastOnUi("自动换源失败\n${it.localizedMessage}")
        }
    }

    fun setBookScore(searchBook: SearchBook, score: Int) {
        execute {
            SourceConfig.setBookScore(searchBook.origin, searchBook.name, searchBook.author, score)
            searchCallback?.upAdapter()
        }
    }

    fun getBookScore(searchBook: SearchBook): Int {
        return SourceConfig.getBookScore(searchBook.origin, searchBook.name, searchBook.author)
    }

    /** origin -> 源显示名(校对早停提示用) */
    fun originNames(): Map<String, String> {
        return searchBooks.associate { it.origin to it.originName.ifBlank { it.origin } }
    }

    /** 按 origin 找换源列表里的候选书(校对锁定后自动换源用) */
    fun findSearchBook(origin: String): SearchBook? {
        return searchBooks.firstOrNull { it.origin == origin }
    }

    /** picked 候选里质量分最高的源(校对"停止选择"推荐用); 空返回 null */
    fun bestOrigin(picked: Collection<String>): String? {
        return picked.maxByOrNull { SourceConfig.qualityScore(it) }
    }

    // ===== 校对源文本: 各源同章正文比对, 用户选正确用字, 给源质量分 =====
    private val jaccardIgnore = "\\s".toRegex()

    /**
     * 一处文本差异: 前后文 + 各写法及持该写法的源列表
     */
    data class VariantWriting(
        val text: String,
        val origins: List<String>,
        val originNames: List<String>
    )

    data class TextVariant(val pre: String, val post: String, val writings: List<VariantWriting>)

    /**
     * 拉取候选源当前章正文, 与当前源正文比对, 提取错别字规模差异
     */
    fun proofreadText(
        onProgress: (done: Int, total: Int, name: String) -> Unit,
        onReady: (variants: List<TextVariant>, failMsg: String) -> Unit,
        onError: (msg: String) -> Unit
    ) = execute {
        val book = oldBook
        if (book == null) {
            onError("请从阅读页打开换源后再校对")
            return@execute
        }
        val refChapter = appDb.bookChapterDao.getChapter(book.bookUrl, book.durChapterIndex)
        if (refChapter == null) {
            onError("未找到当前章节")
            return@execute
        }
        //基准正文: 优先本地缓存, 没有则联网取当前源
        var refContent = BookHelp.getContent(book, refChapter)
        if (refContent == null) {
            val source = appDb.bookSourceDao.getBookSource(book.origin)
            if (source == null) {
                onError("当前书源不存在")
                return@execute
            }
            val nextUrl =
                appDb.bookChapterDao.getChapter(book.bookUrl, book.durChapterIndex + 1)?.url
            refContent = withTimeout(30000L) {
                WebBook.getContentAwait(source, book, refChapter, nextUrl, false)
            }
        }
        refContent = contentProcessor.getContent(book, refChapter, refContent, false).toString()
        //候选源: 全部文本源都参与比对(排序好的先抓; 不再限前 8 个)
        //被字数阈值屏蔽的源不参与(用户已判定其正文不合格, 比对无意义)
        val minWordCount = AppConfig.changeSourceMinWordCount
        val candidates = searchBooks
            .filter {
                it.origin != book.origin && it.type == BookType.text &&
                    (minWordCount <= 0 || it.chapterWordCount >= minWordCount)
            }
            .sortedWith(defaultComparator)
        if (candidates.isEmpty()) {
            onError("没有可比对的候选源")
            return@execute
        }
        val nameByOrigin = HashMap<String, String>()
        nameByOrigin[book.origin] = book.originName
        val runsBySource = LinkedHashMap<String, List<Triple<Int, String, String>>>()
        val failedSources = ArrayList<String>()
        //并发抓候选源正文(信号量 8, 单源 20s 超时), 完成一个回调一个进度; 失败重试一次
        val semaphore = Semaphore(8)
        val done = java.util.concurrent.atomic.AtomicInteger()
        val total = candidates.size
        suspend fun fetchOne(searchBook: SearchBook): String {
            val candBook = bookMap[searchBook.primaryStr()] ?: searchBook.toBook()
            val (toc, source) = getToc(candBook).getOrThrow()
            val idx = BookHelp.getDurChapter(book, toc)
            val chapter = toc[idx]
            val nextUrl = toc.getOrNull(idx + 1)?.url
            val content = WebBook.getContentAwait(source, candBook, chapter, nextUrl, false)
                ?: throw NoStackTraceException("正文为空")
            return contentProcessor.getContent(book, chapter, content, false).toString()
        }
        coroutineScope {
            candidates.map { searchBook ->
                launch {
                    semaphore.withPermit {
                        try {
                            val content = try {
                                withTimeout(20000L) { fetchOne(searchBook) }
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                //网络抖动重试一次(立即重试, 不再等 20s)
                                AppLog.put(
                                    "校对取源重试 ${searchBook.originName}\n${t.localizedMessage}"
                                )
                                withTimeout(20000L) { fetchOne(searchBook) }
                            }
                            synchronized(runsBySource) {
                                runsBySource[searchBook.origin] =
                                    diffRuns(refContent, content)
                            }
                            nameByOrigin[searchBook.origin] =
                                searchBook.originName.ifBlank { searchBook.origin }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            AppLog.put("校对取源失败 ${searchBook.originName}\n${t.localizedMessage}")
                            synchronized(failedSources) { failedSources.add(searchBook.originName) }
                        }
                        val d = done.incrementAndGet()
                        withContext(Dispatchers.Main) {
                            onProgress(d, total, searchBook.originName)
                        }
                    }
                }
            }.joinAll()
        }
        if (runsBySource.isEmpty()) {
            onError("候选源正文均获取失败")
            return@execute
        }
        val variants = mergeVariants(refContent, book.origin, runsBySource, nameByOrigin, 15)
        val failMsg = if (failedSources.isEmpty()) "" else
            "(${failedSources.size}个源获取失败: ${failedSources.take(3).joinToString("、")}" +
                if (failedSources.size > 3) "等)" else ")"
        withContext(Dispatchers.Main) { onReady(variants, failMsg) }
    }.onError {
        onError(it.localizedMessage ?: "校对出错")
    }

    /**
     * diff 两段文本, 返回差异段 (基准侧起始位置, 基准侧文本, 对照侧文本)
     */
    private fun diffRuns(ref: String, other: String): List<Triple<Int, String, String>> {
        val runs = ArrayList<Triple<Int, String, String>>()
        var refPos = 0
        var runStart = -1
        val refText = StringBuilder()
        val otherText = StringBuilder()

        fun flush() {
            if (runStart >= 0) {
                runs.add(Triple(runStart, refText.toString(), otherText.toString()))
                runStart = -1
                refText.setLength(0)
                otherText.setLength(0)
            }
        }

        val visitor = object : CommandVisitor<Char> {
            override fun visitKeepCommand(obj: Char) {
                flush()
                refPos++
            }

            override fun visitDeleteCommand(obj: Char) {
                if (runStart < 0) runStart = refPos
                refText.append(obj)
                refPos++
            }

            override fun visitInsertCommand(obj: Char) {
                if (runStart < 0) runStart = refPos
                otherText.append(obj)
            }
        }

        val script: EditScript<Char> = StringsComparator(ref, other).script
        script.visit(visitor)
        flush()
        return runs
    }

    /**
     * 各源差异段按基准位置聚类(±2 内合并), 过滤出错别字规模差异, 组装成选择题
     */
    private fun mergeVariants(
        ref: String,
        refOrigin: String,
        runsBySource: Map<String, List<Triple<Int, String, String>>>,
        nameByOrigin: Map<String, String>,
        maxVariants: Int
    ): List<TextVariant> {
        val starts = runsBySource.values.flatten().map { it.first }.distinct().sorted()
        val clusters = ArrayList<MutableList<Int>>()
        for (s in starts) {
            val last = clusters.lastOrNull()
            if (last != null && s - last.last() <= 2) last.add(s) else clusters.add(arrayListOf(s))
        }
        val result = ArrayList<TextVariant>()
        for (cluster in clusters) {
            val runList = runsBySource.values.flatten().filter { it.first in cluster }
            //只看错别字规模的差异(两侧共 8 字内), 大段改写/广告不算
            if (runList.none { it.second.length + it.third.length <= 8 }) continue
            val start = cluster.first()
            val refLen = runList.maxOf { it.second.length }.coerceAtLeast(1)
            val refText = ref.substring(start, (start + refLen).coerceAtMost(ref.length))
            val writingByOrigin = LinkedHashMap<String, String>()
            writingByOrigin[refOrigin] = refText
            for ((origin, runs) in runsBySource) {
                writingByOrigin[origin] = runs.firstOrNull { it.first in cluster }?.third
                    ?: refText
            }
            val groups = LinkedHashMap<String, MutableList<String>>()
            writingByOrigin.forEach { (origin, text) ->
                groups.getOrPut(text) { arrayListOf() }.add(origin)
            }
            if (groups.size < 2) continue
            val sentence = sentenceContext(ref, start, refLen)
            //前段=句首到差异前, 后段=差异后到句尾, 供着色拼接
            val markStart = sentence.indexOf("【")
            val markEnd = sentence.lastIndexOf("】")
            result.add(
                TextVariant(
                    sentence.substring(0, markStart),
                    sentence.substring(markEnd + 1),
                    groups.map { (text, origins) ->
                        VariantWriting(text, origins, origins.map { nameByOrigin[it] ?: it })
                    }
                )
            )
            if (result.size >= maxVariants) break
        }
        return result
    }

    /**
     * 差异词所在的整句, 差异处用【】标出, 句子过长向两侧截断
     */
    private fun sentenceContext(ref: String, start: Int, len: Int): String {
        val end = (start + len).coerceAtMost(ref.length)
        var s = start
        while (s > 0 && start - s < 30 && ref[s - 1] !in "。！？!?\n") s--
        while (s < start && ref[s].isWhitespace()) s++
        var e = end
        while (e < ref.length && e - end < 30 && ref[e] !in "。！？!?\n") e++
        if (e < ref.length && ref[e] in "。！？!?\n") e++
        return ref.substring(s, start) + "【" + ref.substring(start, end) + "】" +
            ref.substring(end, e)
    }

    /**
     * 校对评分: 正确写法的源 +2, 其余参与源 -1
     */
    fun adjustQuality(allOrigins: List<String>, correctOrigins: List<String>) {
        execute {
            SourceConfig.qualityAdjust(allOrigins, correctOrigins.toSet())
        }
    }

    private fun getChapterNum(wordCountText: String?): Int {
        wordCountText ?: return -1
        return chapterNumRegex.find(wordCountText)?.groupValues?.get(1)?.toIntOrNull() ?: -1
    }

    interface SourceCallback {

        fun searchSuccess(searchBook: SearchBook)

        fun upAdapter()

    }

}