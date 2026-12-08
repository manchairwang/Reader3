package io.legado.app.ui.book.explore

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.view.Menu
import android.view.MenuItem
import androidx.activity.viewModels
import androidx.core.os.bundleOf
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.SearchBook
import io.legado.app.databinding.ActivityExploreShowBinding
import io.legado.app.databinding.ViewLoadMoreBinding
import io.legado.app.help.source.exploreKinds
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.widget.recycler.LoadMoreView
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding

/**
 * 发现列表
 */
class ExploreShowActivity : VMBaseActivity<ActivityExploreShowBinding, ExploreShowViewModel>(),
    ExploreShowAdapter.CallBack {
    override val binding by viewBinding(ActivityExploreShowBinding::inflate)
    override val viewModel by viewModels<ExploreShowViewModel>()

    private val adapter by lazy { ExploreShowAdapter(this, this) }
    private val loadMoreView by lazy { LoadMoreView(this) }

    /** 发现页排序方式 */
    private enum class ExploreSort(val label: String) {
        Default("默认"),   //站点原始顺序
        Score("评分"),    //kind 里的评分数字降序
        WordCount("字数"), //wordCount/字数标签数字降序
        //不再提供"最新": SearchBook.time 是解析时刻而非书籍真实时间, 排序结果毫无意义

    }

    private var exploreSort = ExploreSort.Default
    private var scanning = false

    private companion object {
        const val MENU_SCAN = 0x51F0
    }
    private var sortDescending = true
    private val allBooks = ArrayList<SearchBook>()

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        super.onCompatCreateOptionsMenu(menu)
        //本站栏目一个个点进去试太麻烦: 一键扫描, 空栏目全部隐藏
        menu.add(Menu.NONE, MENU_SCAN, Menu.NONE, "扫描无效栏目")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        //每种排序一个标题栏按钮: 按1次倒序▼, 按2次正序▲, 按3次取消。
        //当前列表没有该维度的数据就不显示这个按钮(点不动的按钮不如不显示)
        availableSorts().forEach { s ->
            menu.add(Menu.NONE, s.ordinal, Menu.NONE, sortTitle(s)).apply {
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                setOnMenuItemClickListener {
                    onSortClick(s)
                    true
                }
            }
        }
        return true
    }

    /** 当前列表实际可用的排序维度: 至少两本书给出了该字段才算可用 */
    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_SCAN) {
            scanEmptyKinds()
            return true
        }
        return super.onCompatOptionsItemSelected(item)
    }

    private fun availableSorts(): List<ExploreSort> {
        //唯一实现在 ExploreSortHelp.dimsOf, 徽章与按钮共用, 别再在这里写一套
        val dims = io.legado.app.help.source.ExploreSortHelp.dimsOf(allBooks)
        val sorts = arrayListOf(ExploreSort.Default)
        if (dims.contains('字')) sorts.add(ExploreSort.WordCount)
        if (dims.contains('评')) sorts.add(ExploreSort.Score)
        return sorts
    }

    /**
     * 把本栏目实测可用的排序维度回写给发现页徽章。
     * 徽章原来只按书源规则瞎猜(如 kind 非空就标"评"), 与列表真实数据无关,
     * 会出现"标了评但没有评分按钮"。实测数据才是唯一可靠依据。
     */
    private fun recordSortChars() {
        //按栏目记(精确), 同时累加到站点并集(发现页折叠行用): 同站不同栏目差别很大
        val exploreUrl = intent.getStringExtra("exploreUrl") ?: return
        val sourceUrl = intent.getStringExtra("sourceUrl").orEmpty()
        val chars = io.legado.app.help.source.ExploreSortHelp.dimsOf(allBooks)
        io.legado.app.help.source.ExploreSortHelp.recordObserved(sourceUrl, exploreUrl, chars)
        //标题表由全库体检按 标题#序号 回写; 这里只知道标题不知道序号, 只记 url 键
        //一本都没抓到就记这个栏目为死栏目, 发现页不再显示
        io.legado.app.help.source.ExploreSortHelp.recordKindResult(
            sourceUrl, exploreUrl, allBooks.isNotEmpty()
        )
    }

    /** 逐个栏目抓第一页, 空栏目记为死栏目(发现页不再显示) */
    private fun scanEmptyKinds() {
        if (scanning) return
        val source = viewModel.bookSource ?: return
        scanning = true
        toastOnUi("开始扫描栏目")
        lifecycleScope.launch {
            val kinds = runCatching { source.exploreKinds() }.getOrDefault(emptyList())
                .filter { !it.url.isNullOrBlank() }
            var empty = 0
            kinds.forEachIndexed { index, kind ->
                val books = withContext(Dispatchers.IO) {
                    runCatching {
                        withTimeoutOrNull(15_000L) {
                            io.legado.app.model.webBook.WebBook
                                .exploreBookAwait(source, kind.url!!, 1)
                        }
                    }.getOrNull()
                }
                //抓取失败/超时不算空, 免得把能用的栏目误判成死栏目
                if (books != null) {
                    io.legado.app.help.source.ExploreSortHelp
                        .recordKindResult(source.bookSourceUrl, kind.url!!, books.isNotEmpty())
                    if (books.isEmpty()) empty++
                }
            }
            toastOnUi("扫描完成, 空栏目 $empty / ${kinds.size}")
            scanning = false
        }
    }

    private fun sortTitle(s: ExploreSort): String = when {
        s != exploreSort || s == ExploreSort.Default -> s.label
        sortDescending -> "${s.label}▼"
        else -> "${s.label}▲"
    }

    private fun onSortClick(s: ExploreSort) {
        when {
            s == ExploreSort.Default -> exploreSort = ExploreSort.Default
            exploreSort != s -> {
                exploreSort = s
                sortDescending = true
            }
            sortDescending -> sortDescending = false
            else -> exploreSort = ExploreSort.Default
        }
        invalidateOptionsMenu()
        applySort()
    }

    /** 对已加载的图书列表按当前方式排序刷新 */
    private fun applySort() {
        val books = allBooks.toList()
        if (books.isEmpty()) return
        adapter.setItems(sortBooks(books))
    }

    private fun sortBooks(books: List<SearchBook>): List<SearchBook> {
        return when (exploreSort) {
            ExploreSort.Score -> books.sortedBy { io.legado.app.help.source.ExploreSortHelp.scoreOf(it) }
                .let { if (sortDescending) it.reversed() else it }
            ExploreSort.WordCount -> books.sortedBy { io.legado.app.help.source.ExploreSortHelp.wordCountOf(it) }
                .let { if (sortDescending) it.reversed() else it }
            ExploreSort.Default -> books
        }
    }

    //评分/字数的解析统一在 ExploreSortHelp, 这里不再留第二份实现

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.titleBar.title = intent.getStringExtra("exploreName")
        initRecyclerView()
        viewModel.booksData.observe(this) { upData(it) }
        viewModel.initData(intent)
        viewModel.errorLiveData.observe(this) {
            loadMoreView.error(it)
        }
        viewModel.upAdapterLiveData.observe(this) {
            adapter.notifyItemRangeChanged(0, adapter.itemCount, bundleOf(it to null))
        }
    }

    private fun initRecyclerView() {
        binding.recyclerView.addItemDecoration(VerticalDivider(this))
        binding.recyclerView.adapter = adapter
        binding.recyclerView.applyNavigationBarPadding()
        adapter.addFooterView {
            ViewLoadMoreBinding.bind(loadMoreView)
        }
        loadMoreView.startLoad()
        loadMoreView.setOnClickListener {
            if (!loadMoreView.isLoading) {
                scrollToBottom(true)
            }
        }
        binding.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                if (!recyclerView.canScrollVertically(1)) {
                    scrollToBottom()
                }
            }
        })
    }

    private fun scrollToBottom(forceLoad: Boolean = false) {
        if ((loadMoreView.hasMore && !loadMoreView.isLoading) || forceLoad) {
            loadMoreView.hasMore()
            viewModel.explore()
        }
    }

    private fun upData(books: List<SearchBook>) {
        loadMoreView.stopLoad()
        allBooks.clear()
        allBooks.addAll(books)
        recordSortChars()
        //当前排序维度没有数据了(换栏目/站点规则没映射)就退回默认, 免得按钮消失但排序还生效
        if (exploreSort != ExploreSort.Default && exploreSort !in availableSorts()) {
            exploreSort = ExploreSort.Default
            sortDescending = true
        }
        val sorted = sortBooks(books)
        //数据到齐后才知道哪些维度可用: 重算按钮集合(不可用的不显示)
        invalidateOptionsMenu()
        if (books.isEmpty() && adapter.isEmpty()) {
            loadMoreView.noMore(getString(R.string.empty))
        } else if (adapter.getActualItemCount() == sorted.size) {
            loadMoreView.noMore()
        } else {
            adapter.setItems(sorted)
        }
    }

    override fun isInBookshelf(name: String, author: String): Boolean {
        return viewModel.isInBookShelf(name, author)
    }

    override fun showBookInfo(book: Book) {
        startActivity<BookInfoActivity> {
            putExtra("name", book.name)
            putExtra("author", book.author)
            putExtra("bookUrl", book.bookUrl)
        }
    }
}
