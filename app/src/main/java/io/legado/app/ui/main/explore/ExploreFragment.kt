package io.legado.app.ui.main.explore

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.SubMenu
import android.view.View
import androidx.appcompat.widget.SearchView
import androidx.core.view.isGone
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.VMBaseFragment
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.databinding.FragmentExploreBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryColor
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.help.source.ExploreAudit
import io.legado.app.help.source.HotHitAudit
import io.legado.app.utils.toastOnUi
import io.legado.app.ui.book.explore.ExploreShowActivity
import io.legado.app.ui.book.search.SearchActivity
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.main.MainFragmentInterface
import io.legado.app.utils.applyTint
import io.legado.app.utils.flowWithLifecycleAndDatabaseChange
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.startActivity
import io.legado.app.utils.transaction
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/**
 * 发现界面
 */
class ExploreFragment() : VMBaseFragment<ExploreViewModel>(R.layout.fragment_explore),
    MainFragmentInterface,
    ExploreAdapter.CallBack {

    constructor(position: Int) : this() {
        val bundle = Bundle()
        bundle.putInt("position", position)
        arguments = bundle
    }

    override val position: Int? get() = arguments?.getInt("position")

    override val viewModel by viewModels<ExploreViewModel>()
    private val binding by viewBinding(FragmentExploreBinding::bind)
    private val adapter by lazy { ExploreAdapter(requireContext(), this) }
    private val linearLayoutManager by lazy { LinearLayoutManager(context) }
    private val searchView: SearchView by lazy {
        binding.titleBar.findViewById(R.id.search_view)
    }
    private val diffItemCallBack = ExploreDiffItemCallBack()
    private val groups = linkedSetOf<String>()
    private var exploreFlowJob: Job? = null
    private var groupsMenu: SubMenu? = null

    /**
     * 从栏目列表页返回时刷新徽章: 栏目里实测到的排序维度写进了缓存,
     * 但 RecyclerView 不会自己重绑, 不刷新就会一直显示旧的(猜测)徽章
     */
    override fun onResume() {
        super.onResume()
        if (isVisible) adapter.notifyDataSetChanged()
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        setSupportToolbar(binding.titleBar.toolbar)
        initSearchView()
        initRecyclerView()
        initGroupData()
        upExploreData()
    }

    override fun onCompatCreateOptionsMenu(menu: Menu) {
        super.onCompatCreateOptionsMenu(menu)
        menuInflater.inflate(R.menu.main_explore, menu)
        menu.add(Menu.NONE, MENU_AUDIT, Menu.NONE, "全库栏目体检")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(Menu.NONE, MENU_HOT, Menu.NONE, "热门书命中体检")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(Menu.NONE, MENU_DISTILL, Menu.NONE, "蒸馏100书站")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        groupsMenu = menu.findItem(R.id.menu_group)?.subMenu
        upGroupsMenu()
    }

    override fun onPause() {
        super.onPause()
        searchView.clearFocus()
    }

    private fun initSearchView() {
        searchView.applyTint(primaryTextColor)
        searchView.isSubmitButtonEnabled = true
        searchView.queryHint = getString(R.string.screen_find)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                return false
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                upExploreData(newText)
                return false
            }
        })
    }

    private fun initRecyclerView() {
        binding.rvFind.setEdgeEffectColor(primaryColor)
        binding.rvFind.layoutManager = linearLayoutManager
        binding.rvFind.adapter = adapter
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                super.onItemRangeInserted(positionStart, itemCount)
                if (positionStart == 0) {
                    binding.rvFind.scrollToPosition(0)
                }
            }
        })
    }

    private fun initGroupData() {
        viewLifecycleOwner.lifecycleScope.launch {
            appDb.bookSourceDao.flowExploreGroups()
                .flowWithLifecycleAndDatabaseChange(
                    viewLifecycleOwner.lifecycle,
                    Lifecycle.State.RESUMED,
                    AppDatabase.BOOK_SOURCE_TABLE_NAME
                )
                .conflate()
                .distinctUntilChanged()
                .collect {
                    groups.clear()
                    groups.addAll(it)
                    upGroupsMenu()
                    delay(500)
                }
        }
    }

    private fun upExploreData(searchKey: String? = null) {
        exploreFlowJob?.cancel()
        exploreFlowJob = viewLifecycleOwner.lifecycleScope.launch {
            when {
                searchKey.isNullOrBlank() -> {
                    appDb.bookSourceDao.flowExplore()
                }

                searchKey.startsWith("group:") -> {
                    val key = searchKey.substringAfter("group:")
                    appDb.bookSourceDao.flowGroupExplore(key)
                }

                else -> {
                    appDb.bookSourceDao.flowExplore(searchKey)
                }
            }.flowWithLifecycleAndDatabaseChange(
                viewLifecycleOwner.lifecycle,
                Lifecycle.State.RESUMED,
                AppDatabase.BOOK_SOURCE_TABLE_NAME
            ).catch {
                AppLog.put("发现界面更新数据出错", it)
            }.conflate().flowOn(IO).collect {
                binding.tvEmptyMsg.isGone = it.isNotEmpty() || searchView.query.isNotEmpty()
                adapter.setItems(it, diffItemCallBack)
                delay(500)
            }
        }
    }

    private fun upGroupsMenu() = groupsMenu?.transaction { subMenu ->
        subMenu.removeGroup(R.id.menu_group_text)
        groups.forEach {
            subMenu.add(R.id.menu_group_text, Menu.NONE, Menu.NONE, it)
        }
    }

    override val scope: CoroutineScope
        get() = viewLifecycleOwner.lifecycleScope

    override fun onCompatOptionsItemSelected(item: MenuItem) {
        super.onCompatOptionsItemSelected(item)
        if (item.itemId == MENU_AUDIT) {
            startAudit()
            return
        }
        if (item.itemId == MENU_HOT) {
            if (HotHitAudit.running) {
                toastOnUi("命中体检正在进行")
            } else {
                HotHitAudit.run()
            }
            showHotHitProgress()
            return
        }
        if (item.itemId == MENU_DISTILL) {
            startActivity<io.legado.app.ui.book.explore.ExploreDistillActivity> { }
            return
        }
        if (item.groupId == R.id.menu_group_text) {
            searchView.setQuery("group:${item.title}", true)
        }
    }

    /**
     * 全库栏目体检: 后台把每个栏目抓一遍, 空栏目隐藏、徽章换成实测。
     * 体检本身跑在应用级作用域, 关掉进度框也算在跑; 结束时弹窗告知。
     */
    private fun startAudit() {
        if (ExploreAudit.running) {
            toastOnUi("体检正在进行")
            return
        }
        ExploreAudit.run()
        showAuditProgress()
    }

    private fun showAuditProgress() {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("全库栏目体检")
            .setMessage("准备中…")
            .setNeutralButton("后台运行") { d, _ -> d.dismiss() }
            .setNegativeButton("停止") { _, _ -> ExploreAudit.cancel() }
            .create()
        dialog.show()
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ExploreAudit.progress.collect { p ->
                        if (p != null && dialog.isShowing) {
                            val msg = "${p.done}/${p.total}  空栏目 ${p.dead}  失败 ${p.failed}  ${p.current}"
                            dialog.setMessage(msg)
                            //AlertDialog 的 setMessage 在某些机型上不刷新, 直接改 TextView
                            (dialog.findViewById<android.widget.TextView>(android.R.id.message))
                                ?.text = msg
                        }
                    }
                }
                launch {
                    ExploreAudit.finish.collect { p ->
                        if (p == null) return@collect
                        ExploreAudit.finish.value = null
                        if (dialog.isShowing) dialog.dismiss()
                        adapter.notifyDataSetChanged()
                        alert(
                            "全库栏目体检" + if (p.current == "已停止") "已停止" else "完成",
                            "${p.done}/${p.total}  空栏目 ${p.dead}  失败 ${p.failed}"
                        ) { yesButton { adapter.notifyDataSetChanged() } }
                    }
                }
            }
        }
    }

    /**
     * 热门书命中体检: 用 hot100.txt(外部文件目录) 里的书名逐站搜索, 结果写 hothit.json。
     * 用来给"哪些站真能搜到热门书"打分, 不参与 UI 展示。
     */
    private fun showHotHitProgress() {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("热门书命中体检")
            .setMessage("准备中…")
            .setNeutralButton("后台运行") { d, _ -> d.dismiss() }
            .setNegativeButton("停止") { _, _ -> HotHitAudit.cancel() }
            .create()
        dialog.show()
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    HotHitAudit.progress.collect { p ->
                        if (p != null && dialog.isShowing) {
                            val msg = "${p.done}/${p.total}  有命中站点 ${p.hitSources}  ${p.current}"
                            dialog.setMessage(msg)
                            (dialog.findViewById<android.widget.TextView>(android.R.id.message))
                                ?.text = msg
                        }
                    }
                }
                launch {
                    HotHitAudit.finish.collect { p ->
                        if (p == null) return@collect
                        HotHitAudit.finish.value = null
                        if (dialog.isShowing) dialog.dismiss()
                        toastOnUi(p.current)
                    }
                }
            }
        }
    }

    private companion object {
        const val MENU_AUDIT = 0x51F1
        const val MENU_HOT = 0x51F2
        const val MENU_DISTILL = 0x51F3
    }

    override fun scrollTo(pos: Int) {
        (binding.rvFind.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, 0)
    }

    override fun openExplore(sourceUrl: String, title: String, exploreUrl: String?) {
        if (exploreUrl.isNullOrBlank()) return
        startActivity<ExploreShowActivity> {
            putExtra("exploreName", title)
            putExtra("sourceUrl", sourceUrl)
            putExtra("exploreUrl", exploreUrl)
        }
    }

    override fun editSource(sourceUrl: String) {
        startActivity<BookSourceEditActivity> {
            putExtra("sourceUrl", sourceUrl)
        }
    }

    override fun toTop(source: BookSourcePart) {
        viewModel.topSource(source)
    }

    override fun deleteSource(source: BookSourcePart) {
        alert(R.string.draw) {
            setMessage(getString(R.string.sure_del) + "\n" + source.bookSourceName)
            noButton()
            yesButton {
                viewModel.deleteSource(source)
            }
        }
    }

    override fun searchBook(bookSource: BookSourcePart) {
        startActivity<SearchActivity> {
            putExtra("searchScope", SearchScope(bookSource).toString())
        }
    }

    fun compressExplore() {
        if (!adapter.compressExplore()) {
            if (AppConfig.isEInkMode) {
                binding.rvFind.scrollToPosition(0)
            } else {
                binding.rvFind.smoothScrollToPosition(0)
            }
        }
    }

}
