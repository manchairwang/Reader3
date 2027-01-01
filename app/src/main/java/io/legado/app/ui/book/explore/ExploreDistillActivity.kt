package io.legado.app.ui.book.explore

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.activity.viewModels
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.SearchBook
import io.legado.app.databinding.ActivityExploreDistillBinding
import io.legado.app.help.source.ExploreSortHelp
import io.legado.app.help.source.HotTop100
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * 蒸馏100书站: 100个优质发现站的栏目聚合页。
 * 栏目来自这100站最常用的栏目名(归一化合并), 点开栏目并行抓各站第一页,
 * 跨源去重后四维排序(评分/字数/人气/完本)+综合排序。
 */
class ExploreDistillActivity :
    VMBaseActivity<ActivityExploreDistillBinding, ExploreDistillViewModel>(),
    ExploreShowAdapter.CallBack {

    override val binding by viewBinding(ActivityExploreDistillBinding::inflate, setContentView = true)
    override val viewModel by viewModels<ExploreDistillViewModel>()

    private val adapter by lazy { ExploreShowAdapter(this, this) }

    /** 排序方式: 完本=kind 里带"完结/完本/已完结" */
    private enum class DistillSort(val label: String) {
        Comprehensive("综合"), Score("评分"), WordCount("字数"), Popular("人气")
    }

    private var sortMode = DistillSort.Comprehensive
    private var sortDescending = true
    private val allBooks = ArrayList<HotTop100.AggBook>()

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.titleBar.title = "蒸馏100书站"
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        viewModel.kindsData.observe(this) { upKindChips(it) }
        viewModel.booksData.observe(this) { upBooks(it) }
        viewModel.initData()
        observeProgress()
    }

    private fun observeProgress() {
        lifecycleScope.launch {
            HotTop100.progress.collect { p ->
                binding.titleBar.subtitle = when {
                    p == null -> null
                    else -> "聚合 ${p.done}/${p.total}"
                }
            }
        }
        //栏目汇总进度: 首开逐源解析几十秒, 没反馈就是"一片空白"
        lifecycleScope.launch {
            HotTop100.kindsProgress.collect { p ->
                binding.tvKindProgress.text = when {
                    p == null -> ""
                    else -> "正在汇总栏目 ${p.done}/${p.total}  ${p.current}"
                }
            }
        }
        //抓取进度条: 每源刷新; 取消后 HotTop100 会把 progress 清 null, 但已扫到的
        //书目留在列表里直接可看
        lifecycleScope.launch {
            HotTop100.progress.collect { p ->
                val bar = binding.llFetchBar
                if (p == null) {
                    //正常扫完: 收起进度条
                    if (!viewModel.scanStopped) {
                        bar.visibility = android.view.View.GONE
                    }
                } else {
                    binding.pbFetch.isVisible = true
                    binding.tvFetchStop.isVisible = true
                    bar.visibility = android.view.View.VISIBLE
                    binding.pbFetch.max = p.total
                    binding.pbFetch.progress = p.done
                    binding.tvFetchProgress.text = "${p.done}/${p.total}"
                }
            }
        }
        //停止扫描后的终态提示(展示已扫到的)
        viewModel.fetchState.observe(this) { st ->
            if (st != null && st.first == ExploreDistillViewModel.FETCH_DONE) {
                binding.llFetchBar.visibility = android.view.View.VISIBLE
                binding.tvFetchProgress.text = getString(
                    R.string.scan_stopped, allBooks.size
                )
                binding.pbFetch.isVisible = false
                binding.tvFetchStop.isVisible = false
            }
        }
        binding.tvFetchStop.setOnClickListener { viewModel.stopScan() }
    }

    private fun upKindChips(list: List<ExploreDistillViewModel.Kind>) {
        binding.flexKinds.removeAllViews()
        list.forEach { kind ->
            val tv = layoutInflater.inflate(R.layout.item_fillet_text, binding.flexKinds, false)
                as android.widget.TextView
            tv.text = if (kind.selected) "▶ ${kind.title}" else kind.title
            tv.setOnClickListener { viewModel.selectKind(kind) }
            binding.flexKinds.addView(tv)
            (tv.layoutParams as com.google.android.flexbox.FlexboxLayout.LayoutParams)
                .flexBasisPercent = -1f
        }
    }

    private fun upBooks(list: List<HotTop100.AggBook>) {
        allBooks.clear()
        allBooks.addAll(list)
        //不 invalidateOptionsMenu: 抓取期间每 12 站推送一次, 频繁重建菜单会吃掉
        //用户点击(表现"排序点一次就失效"); 菜单标题只在 onSortClick 里变化
        if (list.isEmpty()) {
            adapter.setItems(emptyList())
            return
        }
        //用户点过排序后, 推送仍按用户选的方式排, 排序选择不被覆盖
        adapter.setItems(sortBooks(list).map { it.book })
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        super.onCompatCreateOptionsMenu(menu)
        DistillSort.entries.forEach { s ->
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

    private fun sortTitle(s: DistillSort): String = when {
        s != sortMode -> s.label
        sortDescending -> "${s.label}▼"
        else -> "${s.label}▲"
    }

    private fun onSortClick(s: DistillSort) {
        when {
            sortMode != s -> { sortMode = s; sortDescending = true }
            sortDescending -> sortDescending = false
            //第三次点同维: 回综合默认态, 方向也要复位, 否则下一轮循环 ▼▲ 顺序错乱
            else -> { sortMode = DistillSort.Comprehensive; sortDescending = true }
        }
        invalidateOptionsMenu()
        applySort()
    }

    private fun applySort() {
        if (allBooks.isEmpty()) return
        adapter.setItems(sortBooks(allBooks).map { it.book })
    }

    /** 四维排序 + 综合排序(秩和法: 各维排名求和, 越小越前) */
    private fun sortBooks(list: List<HotTop100.AggBook>): List<HotTop100.AggBook> {
        return when (sortMode) {
            DistillSort.Score ->
                list.sortedBy { it.bestScore }.let { if (sortDescending) it.reversed() else it }
            DistillSort.WordCount ->
                list.sortedBy { it.maxWordCount }.let { if (sortDescending) it.reversed() else it }
            DistillSort.Popular ->
                list.sortedBy { it.siteCount }.let { (if (sortDescending) it.reversed() else it) }
            DistillSort.Comprehensive -> {
                if (!sortDescending) list.reversed() else {
                    //综合 = 各维逆排名(评分/字数/人气/完本)求和, 小者前
                    val scoreRank = rankMap(list) { it.bestScore }
                    val wcRank = rankMap(list) { it.maxWordCount }
                    val popRank = rankMap(list) { it.siteCount.toDouble() }
                    val doneRank = rankMap(list) { if (isFinished(it.book)) 1.0 else 0.0 }
                    list.sortedBy {
                        scoreRank[it]!! + wcRank[it]!! + popRank[it]!! + doneRank[it]!!
                    }
                }
            }
        }
    }

    private fun <T : Any> rankMap(list: List<HotTop100.AggBook>, key: (HotTop100.AggBook) -> T): Map<HotTop100.AggBook, Int> {
        //T 是 Double 或 Int, 都转成 Double 处理
        val keyed = list.map { it to when (val v = key(it)) {
            is Double -> v; is Int -> v.toDouble(); else -> 0.0
        } }
        val sortedIdx = keyed.sortedByDescending { it.second }.mapIndexed { i, p -> p.first to i }
        return sortedIdx.toMap()
    }

    private fun isFinished(book: SearchBook): Boolean =
        Regex("完结|完本|已完").containsMatchIn(book.kind ?: "")

    override fun isInBookshelf(name: String, author: String): Boolean =
        viewModel.isInBookShelf(name, author)

    override fun showBookInfo(book: Book) {
        startActivity<BookInfoActivity> {
            putExtra("name", book.name)
            putExtra("author", book.author)
            putExtra("bookUrl", book.bookUrl)
        }
    }
}
