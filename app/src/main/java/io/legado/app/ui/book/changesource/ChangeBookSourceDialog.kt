package io.legado.app.ui.book.changesource

import android.graphics.Color
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.databinding.DialogBookChangeSourceBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.picgen.PicGenManager
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.elevation
import io.legado.app.lib.theme.getPrimaryTextColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.StartActivityContract
import io.legado.app.utils.applyTint
import io.legado.app.utils.dpToPx
import io.legado.app.utils.getCompatDrawable
import io.legado.app.utils.observeEvent
import io.legado.app.utils.setLayout
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.transaction
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 换源界面
 */
class ChangeBookSourceDialog() : BaseDialogFragment(R.layout.dialog_book_change_source),
    Toolbar.OnMenuItemClickListener,
    ChangeBookSourceAdapter.CallBack {

    constructor(name: String, author: String) : this() {
        arguments = Bundle().apply {
            putString("name", name)
            putString("author", author)
        }
    }

    private val binding by viewBinding(DialogBookChangeSourceBinding::bind)
    private val groups = linkedSetOf<String>()
    private val callBack: CallBack? get() = activity as? CallBack
    private val viewModel: ChangeBookSourceViewModel by viewModels()
    private val waitDialog by lazy { WaitDialog(requireContext()) }
    private val adapter by lazy { ChangeBookSourceAdapter(requireContext(), viewModel, this) }
    private val editSourceResult =
        registerForActivityResult(StartActivityContract(BookSourceEditActivity::class.java)) {
            val origin = it.data?.getStringExtra("origin") ?: return@registerForActivityResult
            viewModel.startSearch(origin)
        }
    private val searchFinishCallback: (isEmpty: Boolean) -> Unit = {
        if (it) {
            val searchGroup = AppConfig.searchGroup
            if (searchGroup.isNotEmpty()) {
                lifecycleScope.launch {
                    context?.alert("搜索结果为空") {
                        setMessage("${searchGroup}分组搜索结果为空,是否切换到全部分组")
                        cancelButton()
                        okButton {
                            AppConfig.searchGroup = ""
                            upGroupMenuName()
                            viewModel.startSearch()
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        setLayout(1f, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        viewModel.initData(arguments, callBack?.oldBook, activity is ReadBookActivity)
        showTitle()
        initMenu()
        initRecyclerView()
        initNavigationView()
        initSearchView()
        initBottomBar()
        initLiveData()
        viewModel.searchFinishCallback = searchFinishCallback
    }

    override fun onDestroy() {
        super.onDestroy()
        viewModel.searchFinishCallback = null
        //换源成功 dismiss 本 Fragment 后, 残留的校对弹窗点击会走 Fragment 方法而崩溃;
        //Fragment 销毁即关掉校对弹窗
        closeVariantDialog()
        aiPickJob?.cancel()
    }

    private fun showTitle() {
        binding.toolBar.title = viewModel.name
        binding.toolBar.subtitle = viewModel.author
        binding.toolBar.navigationIcon =
            getCompatDrawable(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        binding.toolBar.elevation = requireContext().elevation
    }

    private fun initMenu() {
        binding.toolBar.inflateMenu(R.menu.change_source)
        binding.toolBar.menu.applyTint(requireContext())
        binding.toolBar.setOnMenuItemClickListener(this)
        binding.toolBar.menu.findItem(R.id.menu_check_author)
            ?.isChecked = AppConfig.changeSourceCheckAuthor
        binding.toolBar.menu.findItem(R.id.menu_load_info)
            ?.isChecked = AppConfig.changeSourceLoadInfo
        binding.toolBar.menu.findItem(R.id.menu_load_toc)
            ?.isChecked = AppConfig.changeSourceLoadToc
        binding.toolBar.menu.findItem(R.id.menu_load_word_count)
            ?.isChecked = AppConfig.changeSourceLoadWordCount
        upSortMenuChecked()
    }

    /** 排序方式菜单勾选状态 */
    private fun upSortMenuChecked() {
        when (AppConfig.changeSourceSortMode) {
            1 -> binding.toolBar.menu.findItem(R.id.menu_sort_speed)?.isChecked = true
            2 -> binding.toolBar.menu.findItem(R.id.menu_sort_word_count)?.isChecked = true
            else -> binding.toolBar.menu.findItem(R.id.menu_sort_quality)?.isChecked = true
        }
    }

    private fun initRecyclerView() {
        binding.recyclerView.addItemDecoration(VerticalDivider(requireContext()))
        binding.recyclerView.adapter = adapter
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                if (positionStart == 0) {
                    binding.recyclerView.scrollToPosition(0)
                }
            }

            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) {
                if (toPosition == 0) {
                    binding.recyclerView.scrollToPosition(0)
                }
            }
        })
    }

    private fun initSearchView() {
        val searchView = binding.toolBar.menu.findItem(R.id.menu_screen).actionView as SearchView
        searchView.setOnCloseListener {
            showTitle()
            false
        }
        searchView.setOnSearchClickListener {
            binding.toolBar.title = ""
            binding.toolBar.subtitle = ""
            binding.toolBar.navigationIcon = null
        }
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                return false
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                viewModel.screen(newText)
                return false
            }

        })
    }

    private fun initNavigationView() {
        binding.toolBar.navigationIcon =
            getCompatDrawable(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        binding.toolBar.setNavigationContentDescription(
            androidx.appcompat.R.string.abc_action_bar_up_description
        )
        binding.toolBar.setNavigationOnClickListener {
            dismissAllowingStateLoss()
        }
        kotlin.runCatching {
            val mNavButtonViewField = Toolbar::class.java.getDeclaredField("mNavButtonView")
            mNavButtonViewField.isAccessible = true
            val navigationView = mNavButtonViewField.get(binding.toolBar) as ImageButton
            val isLight = ColorUtils.isColorLight(primaryColor)
            val textColor = requireContext().getPrimaryTextColor(isLight)
            navigationView.setColorFilter(textColor)
        }
    }

    private fun initBottomBar() {
        binding.tvDur.text = callBack?.oldBook?.originName
        binding.tvDur.setOnClickListener {
            scrollToDurSource()
        }
        binding.ivTop.setOnClickListener {
            binding.recyclerView.scrollToPosition(0)
        }
        binding.ivBottom.setOnClickListener {
            binding.recyclerView.scrollToPosition(adapter.itemCount - 1)
        }
    }

    private fun initLiveData() {
        viewModel.searchStateData.observe(viewLifecycleOwner) {
            binding.refreshProgressBar.isAutoLoading = it
            if (it) {
                startStopMenuItem?.let { item ->
                    item.setIcon(R.drawable.ic_stop_black_24dp)
                    item.setTitle(R.string.stop)
                }
            } else {
                startStopMenuItem?.let { item ->
                    item.setIcon(R.drawable.ic_refresh_black_24dp)
                    item.setTitle(R.string.refresh)
                }
            }
            binding.toolBar.menu.applyTint(requireContext())
        }
        lifecycleScope.launch {
            lifecycle.currentStateFlow.first { it.isAtLeast(STARTED) }
            viewModel.searchDataFlow.conflate().collect {
                adapter.setItems(it)
                delay(1000)
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(STARTED) {
                viewModel.changeSourceProgress
                    .drop(1)
                    .collect { (count, name) ->
                        binding.tvDur.text =
                            getString(
                                R.string.change_source_progress,
                                adapter.itemCount,
                                count,
                                viewModel.totalSourceCount,
                                name
                            )
                        delay(500)
                    }
            }
        }

        lifecycleScope.launch {
            appDb.bookSourceDao.flowEnabledGroups().conflate().collect {
                groups.clear()
                groups.addAll(it)
                upGroupMenu()
            }
        }
    }

    private val startStopMenuItem: MenuItem?
        get() = binding.toolBar.menu.findItem(R.id.menu_start_stop)

    override fun onMenuItemClick(item: MenuItem?): Boolean {
        when (item?.itemId) {
            R.id.menu_check_author -> {
                AppConfig.changeSourceCheckAuthor = !item.isChecked
                item.isChecked = !item.isChecked
                viewModel.refresh()
            }

            R.id.menu_load_info -> {
                AppConfig.changeSourceLoadInfo = !item.isChecked
                item.isChecked = !item.isChecked
            }

            R.id.menu_load_toc -> {
                AppConfig.changeSourceLoadToc = !item.isChecked
                item.isChecked = !item.isChecked
            }

            R.id.menu_load_word_count -> {
                AppConfig.changeSourceLoadWordCount = !item.isChecked
                item.isChecked = !item.isChecked
                viewModel.onLoadWordCountChecked(item.isChecked)
            }

            R.id.menu_min_word_count -> showWordCountLimitDialog()
            R.id.menu_max_word_count -> showWordCountLimitDialog(false)
            R.id.menu_sort_quality, R.id.menu_sort_speed, R.id.menu_sort_word_count -> {
                val mode = when (item.itemId) {
                    R.id.menu_sort_speed -> 1
                    R.id.menu_sort_word_count -> 2
                    else -> 0
                }
                if (AppConfig.changeSourceSortMode != mode) {
                    AppConfig.changeSourceSortMode = mode
                    upSortMenuChecked()
                    //只重排显示, 不重新搜索
                    viewModel.onMinWordCountChanged()
                }
            }

            R.id.menu_start_stop -> viewModel.startOrStopSearch()
            R.id.menu_source_manage -> startActivity<BookSourceActivity>()
            R.id.menu_close -> dismissAllowingStateLoss()
            R.id.menu_refresh_list -> viewModel.startRefreshList()
            R.id.menu_proofread -> startProofread()
            else -> if (item?.groupId == R.id.source_group && !item.isChecked) {
                item.isChecked = true
                if (item.title.toString() == getString(R.string.all_source)) {
                    AppConfig.searchGroup = ""
                } else {
                    AppConfig.searchGroup = item.title.toString()
                }
                upGroupMenuName()
                lifecycleScope.launch(IO) {
                    viewModel.stopSearch()
                    if (viewModel.refresh()) {
                        viewModel.startSearch()
                    }
                }
            }
        }
        return false
    }

    /**
     * 校对源文本: 逐个差异弹窗选正确用字, 正确源加分, 其余减分
     */
    private var proofreading = false

    private fun startProofread() {
        if (proofreading) return  //防菜单连点重入: AI 预判/取正文跑两遍
        proofreading = true
        viewModel.stopSearch()
        waitDialog.setText("校对准备中…")
        waitDialog.show()
        var coroutine: Coroutine<Unit>? = null
        coroutine = viewModel.proofreadText(
            { done, total, name ->
                waitDialog.setText("正在比对源文本 $done/$total\n$name")
            },
            { variants, failMsg ->
                waitDialog.dismiss()
                proofreading = false
                if (!isAdded) return@proofreadText  //Fragment 已销毁(如换源完成)
                if (failMsg.isNotEmpty()) {
                    context?.toastOnUi(failMsg)
                }
                if (variants.isEmpty()) {
                    context?.toastOnUi("各源正文一致, 没有差异")
                } else {
                    //写法组合完全相同的差异只问一次(如多处都是"涩/伞"二选一), 选择记分后同组全部生效
                    val deduped = variants.distinctBy { v -> v.writings.joinToString("|") { it.text } }
                    if (deduped.size < variants.size) {
                        context?.toastOnUi(
                            "已合并 ${variants.size - deduped.size} 处重复差异, 共${deduped.size}组待确认"
                        )
                    }
                    val allOrigins = deduped.first().writings.flatMap { it.origins }.distinct()
                    val originNames = viewModel.originNames()
                    //AI 预判: 后台逐处问 LLM 哪个写法通顺, 每出一个结果刷新当前弹窗
                    //注意 ConcurrentHashMap 不接受 null 值——判不了的处不放入即可
                    val aiPicks = java.util.concurrent.ConcurrentHashMap<Int, String>()
                    aiPickJob?.cancel()  //上一轮没跑完的预判作废
                    aiPickJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        deduped.forEachIndexed { i, v ->
                            val cands = v.writings.map { it.text }.filter { it.isNotEmpty() }
                            val pick = PicGenManager.judgeWriting(
                                v.pre + cands.joinToString(" / ") + v.post, cands
                            )
                            if (pick != null) {
                                aiPicks[i] = pick
                                //AI 结果到达: 主线程整题重渲染(AI 行从"判词中"变结果)
                                withContext(Dispatchers.Main) {
                                    if (aiPickJob?.isActive == true && isAdded) {
                                        refreshAiRow()
                                    }
                                }
                            }
                        }
                    }
                    showVariantsDialog(
                        deduped, deduped.indices.toList(), allOrigins, 0,
                        allOrigins.toMutableSet(), aiPicks, originNames
                    )
                }
            }, { msg ->
                waitDialog.dismiss()
                proofreading = false
                //用户在等待框点取消: 不弹错误提示
                if (isAdded && coroutine?.isCancelled != true) context?.toastOnUi(msg)
            })
        //等待期可取消, 不硬等几十秒
        waitDialog.setOnCancelListener {
            coroutine?.cancel()
            proofreading = false
        }
    }

    // ===== 校对弹窗: 全程只复用一个 AlertDialog, 每题换内容 =====
    // (逐题关旧框弹新框在部分 ROM 上关不掉, 会层层堆叠; 单弹窗换内容彻底避免)
    private var variantDialog: androidx.appcompat.app.AlertDialog? = null
    private var variantContainer: android.widget.LinearLayout? = null
    private var variantFinishAction: (() -> Unit)? = null
    private var variantConfirmedCount = 0
    private var aiPickJob: kotlinx.coroutines.Job? = null
    //当前题的 AI 行(判词中占位/结果), AI 结果到达时改文本即可, 不重建弹窗
    private var aiRowView: android.widget.TextView? = null
    //当前题的重渲染入口: AI 结果到达时整题重渲染(AI 行变结果行), picked/remaining 状态保持
    private var reRenderCurrent: (() -> Unit)? = null

    /** 关闭校对弹窗(置空标记后 dismiss, onDismiss 不再当用户取消处理) */
    private fun closeVariantDialog() {
        val d = variantDialog
        variantDialog = null
        variantContainer = null
        variantFinishAction = null
        aiRowView = null
        reRenderCurrent = null
        d?.dismiss()
    }

    /** AI 预判结果到达: 整题重渲染, 占位行变可点结果行(picked/remaining 状态不变) */
    private fun refreshAiRow() {
        reRenderCurrent?.invoke()
    }

    /**
     * 自适应出题: 每次从剩余差异里挑最能均分候选源的一题(最坏分组最小),
     * 以最少题数锁定唯一源。单弹窗复用: 每题只换标题与内容
     */
    private fun showVariantsDialog(
        variants: List<ChangeBookSourceViewModel.TextVariant>,
        remaining: List<Int>,
        allOrigins: List<String>,
        confirmedCount: Int,
        picked: MutableSet<String>,
        aiPicks: java.util.concurrent.ConcurrentHashMap<Int, String>? = null,
        originNames: Map<String, String> = emptyMap()
    ) {
        if (!isAdded) return
        val ctx = context ?: return
        variantConfirmedCount = confirmedCount
        //收尾: 推荐最佳源直接换源, 换源链路自己会关所有窗口并回阅读页
        val finishAll = {
            if (confirmedCount > 0 && picked.isNotEmpty()) {
                val best = viewModel.bestOrigin(picked)!!
                val searchBook = viewModel.findSearchBook(best)
                    ?: SearchBook(
                        bookUrl = "", origin = best,
                        name = viewModel.name, author = viewModel.author
                    )
                val name = originNames[best] ?: best
                ctx.toastOnUi("确认完毕, 推荐源「$name」, 正在换源…")
                closeVariantDialog()
                changeTo(searchBook)
            } else {
                closeVariantDialog()
                ctx.toastOnUi("全部确认完毕, 已按文本质量调整源排序")
            }
        }
        //早停: 已确认写法只剩一个源全部吻合——直接换源到该站, 保持当前阅读进度
        if (picked.size <= 1) {
            val winner = picked.firstOrNull()
            if (winner == null) {
                closeVariantDialog()
                ctx.toastOnUi("没有源与已选写法吻合, 校对结束")
                return
            }
            val name = originNames[winner] ?: winner
            //列表里找不到(分组过滤等)就按书名作者兜底构造, 保证一定能换
            val searchBook = viewModel.findSearchBook(winner)
                ?: SearchBook(
                    bookUrl = "", origin = winner,
                    name = viewModel.name, author = viewModel.author
                )
            ctx.toastOnUi("已锁定源「$name」, 正在换源…")
            closeVariantDialog()
            changeTo(searchBook)
            return
        }
        //自适应选题: 主序最坏分组最小(候选源被切得最匀, 次数最少锁定); 并列时差异短(错别字规模)的先出
        val chosen = remaining.minWithOrNull(
            compareBy(
                { i ->
                    val sizes = variants[i].writings
                        .map { w -> w.origins.count { it in picked } }
                        .filter { it > 0 }
                    if (sizes.size <= 1) Int.MAX_VALUE else sizes.max()
                },
                { i ->
                    variants[i].writings.maxOfOrNull { it.text.length } ?: 0
                },
                { i -> -variants[i].writings.count { w -> w.origins.any { it in picked } } }
            )
        )
        val chosenSizes = chosen?.let { i ->
            variants[i].writings.map { w -> w.origins.count { it in picked } }.filter { it > 0 }
        }
        if (chosen == null || chosenSizes == null || chosenSizes.size <= 1) {
            //剩下的题都区分不开候选源: 直接按已确认收尾
            finishAll()
            return
        }
        val index = chosen
        val nextRemaining = remaining.filter { it != index }
        //当前题重渲染入口(AI 结果到达时整题重挂, 状态不变)
        reRenderCurrent = {
            showVariantsDialog(variants, remaining, allOrigins, confirmedCount, picked, aiPicks, originNames)
        }
        val variant = variants[index]
        val colors = listOf(
            "#D32F2F", "#1565C0", "#2E7D32", "#E65100", "#6A1B9A", "#00838F"
        )
        fun color(i: Int) = Color.parseColor(colors[i % colors.size])

        val nextAfterConfirm = {
            showVariantsDialog(variants, nextRemaining, allOrigins, confirmedCount + 1, picked, aiPicks, originNames)
        }
        //本题内容: 一句话 + 彩色可点写法(点词即选) + 写法后标站点数
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val span = SpannableStringBuilder()
        span.append(variant.pre)
        //墨水屏看不见颜色: 每个写法前加序号标记(①②③), 点序号也选
        val numMarks = listOf("①", "②", "③", "④", "⑤", "⑥")
        variant.writings.forEachIndexed { wi, w ->
            if (wi > 0) span.append("  ")
            val mark = numMarks[wi % numMarks.size]
            val markStart = span.length
            span.append(mark)
            val wOrigins = w.origins
            span.setSpan(
                object : android.text.style.ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (!isAdded) return
                        viewModel.adjustQuality(allOrigins, wOrigins)
                        picked.retainAll(wOrigins.toSet())
                        nextAfterConfirm()
                    }

                    override fun updateDrawState(ds: android.text.TextPaint) {
                        ds.color = color(wi)
                        ds.isUnderlineText = false
                        ds.isFakeBoldText = true
                    }
                }, markStart, span.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val start = span.length
            span.append(if (w.text.isEmpty()) "(缺失)" else w.text)
            span.setSpan(
                object : android.text.style.ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (!isAdded) return
                        viewModel.adjustQuality(allOrigins, wOrigins)
                        //收缩: 与已选写法全部吻合的源才留下
                        picked.retainAll(wOrigins.toSet())
                        nextAfterConfirm()
                    }

                    override fun updateDrawState(ds: android.text.TextPaint) {
                        ds.color = color(wi)
                        ds.isUnderlineText = false
                    }
                }, start, span.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val cntStart = span.length
            span.append("(${w.origins.size}站)")
            span.setSpan(
                ForegroundColorSpan(color(wi)), cntStart, span.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        span.append(variant.post)
        val sentenceView = android.widget.TextView(ctx).apply {
            setText(span)
            textSize = 17f
            maxLines = 6
            movementMethod = android.text.method.LinkMovementMethod()
            setPadding(0, 0, 0, dp(8))
        }
        val nextSkip = {
            showVariantsDialog(variants, nextRemaining, allOrigins, confirmedCount, picked, aiPicks, originNames)
        }

        val title = "第${index + 1}/${variants.size}处(已确认${confirmedCount}处) 点击正确用字"
        if (variantDialog?.isShowing == true && variantContainer != null) {
            //复用同一弹窗: 换标题清空容器重挂句子, 不关不重建——彻底没有堆叠可能
            val container = variantContainer!!
            container.removeAllViews()
            container.addView(
                sentenceView,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            variantDialog!!.setTitle(title)
        } else {
            closeVariantDialog()
            val container = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(4))
            }
            container.addView(
                sentenceView,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            variantContainer = container
            variantDialog = ctx.alert(title) {
                customView { container }
                neutralButton("完成") {
                    if (!isAdded) return@neutralButton
                    variantFinishAction?.invoke()
                }
                //用户手动关闭(点外部/返回) = 按已确认的终止
                onDismiss {
                    val wasActive = variantDialog != null
                    variantDialog = null
                    variantContainer = null
                    variantFinishAction = null
                    aiRowView = null
                    reRenderCurrent = null
                    if (wasActive && isAdded && variantConfirmedCount > 0) {
                        ctx.toastOnUi("已按${variantConfirmedCount}处确认结果调整源排序")
                    }
                }
            }
        }
        //每题都更新收尾动作(捕获最新的已确认数与候选源)
        variantFinishAction = finishAll
        //行选项(返回 TextView 供 AI 占位行捕获)
        fun actionRow(label: String, onClick: () -> Unit): android.widget.TextView {
            val row = android.widget.TextView(ctx).apply {
                text = label
                textSize = 15f
                setPadding(dp(12), dp(14), dp(12), dp(14))
                background = getCompatDrawable(android.R.drawable.list_selector_background)
                setOnClickListener {
                    if (!isAdded) return@setOnClickListener
                    onClick()
                }
            }
            variantContainer?.addView(
                row,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            return row
        }
        //AI 预判行: 恒显示——判词中显示占位, 结果到达由 refreshAiRow 改文本
        val aiPick = aiPicks?.get(index)
        if (aiPick != null) {
            val pickOrigins = variant.writings.firstOrNull { it.text == aiPick }?.origins
            if (pickOrigins != null) {
                actionRow("AI 判断「$aiPick」更通顺, 接受") {
                    viewModel.adjustQuality(allOrigins, pickOrigins)
                    picked.retainAll(pickOrigins.toSet())
                    nextAfterConfirm()
                }
            }
        } else {
            aiRowView = actionRow("AI 结合前后文判词中…(不可点)") {}
        }
        actionRow("跳过这一处, 看下一处") { nextSkip() }
        actionRow("这段不是正文(广告/声明), 忽略本处") { nextSkip() }
        actionRow("停止选择, 换到已确认吻合的最佳源") {
            val best = viewModel.bestOrigin(picked)
            if (best == null || confirmedCount == 0) {
                ctx.toastOnUi(
                    if (confirmedCount > 0) "已按${confirmedCount}处确认结果调整源排序"
                    else "尚无确认, 排序未变"
                )
                return@actionRow
            }
            //与早停同款: 列表找不到就兜底构造
            val searchBook = viewModel.findSearchBook(best)
                ?: SearchBook(
                    bookUrl = "", origin = best,
                    name = viewModel.name, author = viewModel.author
                )
            val name = originNames[best] ?: best
            ctx.toastOnUi("推荐源「$name」, 正在换源…")
            closeVariantDialog()
            changeTo(searchBook)
        }
    }

    /**
     * 字数上下限设置对话框(isMin=true 下限, false 上限)
     */
    private fun showWordCountLimitDialog(isMin: Boolean = true) {
        val cur = if (isMin) {
            AppConfig.changeSourceMinWordCount
        } else {
            AppConfig.changeSourceMaxWordCount
        }
        val editText = android.widget.EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "0"
            setText(cur.takeIf { it > 0 }?.toString() ?: "")
        }
        context?.alert(
            if (isMin) R.string.min_word_count_setting else R.string.max_word_count_setting
        ) {
            setMessage(
                if (isMin) {
                    "屏蔽当前章字数低于该值的书源, 未取到字数的也屏蔽(0为关闭)\n只过滤显示, 不会重新搜索"
                } else {
                    "屏蔽当前章字数高于该值的书源(灌水/整页广告, 0为关闭)\n只过滤显示, 不会重新搜索"
                }
            )
            customView { editText }
            cancelButton()
            okButton {
                editText.text.toString().toIntOrNull()?.let {
                    if (isMin) {
                        AppConfig.changeSourceMinWordCount = it.coerceIn(0, 1000000)
                    } else {
                        AppConfig.changeSourceMaxWordCount = it.coerceIn(0, 1000000)
                    }
                }
                viewModel.onMinWordCountChanged()
            }
        }
    }

    private fun scrollToDurSource() {
        adapter.getItems().forEachIndexed { index, searchBook ->
            if (searchBook.bookUrl == oldBookUrl) {
                (binding.recyclerView.layoutManager as LinearLayoutManager)
                    .scrollToPositionWithOffset(index, 60.dpToPx())
                return
            }
        }
    }

    override fun changeTo(searchBook: SearchBook) {
        val oldBookType = callBack?.oldBook?.type ?: 0
        if (searchBook.sameBookTypeLocal(oldBookType)) {
            changeSource(searchBook) {
                dismissAllowingStateLoss()
            }
        } else {
            alert(
                titleResource = R.string.book_type_different,
                messageResource = R.string.soure_change_source
            ) {
                okButton {
                    changeSource(searchBook) {
                        dismissAllowingStateLoss()
                    }
                }
                cancelButton()
            }
        }
    }

    override val oldBookUrl: String?
        get() = callBack?.oldBook?.bookUrl

    override fun topSource(searchBook: SearchBook) {
        viewModel.topSource(searchBook)
    }

    override fun bottomSource(searchBook: SearchBook) {
        viewModel.bottomSource(searchBook)
    }

    override fun editSource(searchBook: SearchBook) {
        editSourceResult.launch {
            putExtra("sourceUrl", searchBook.origin)
        }
    }

    override fun disableSource(searchBook: SearchBook) {
        viewModel.disableSource(searchBook)
    }

    override fun deleteSource(searchBook: SearchBook) {
        viewModel.del(searchBook)
        if (oldBookUrl == searchBook.bookUrl) {
            viewModel.autoChangeSource(callBack?.oldBook?.type) { book, toc, source ->
                callBack?.changeTo(source, book, toc)
            }
        }
    }

    override fun setBookScore(searchBook: SearchBook, score: Int) {
        viewModel.setBookScore(searchBook, score)
    }

    override fun getBookScore(searchBook: SearchBook): Int {
        return viewModel.getBookScore(searchBook)
    }

    private fun changeSource(searchBook: SearchBook, onSuccess: (() -> Unit)? = null) {
        waitDialog.setText(R.string.load_toc)
        waitDialog.show()
        val book = viewModel.bookMap[searchBook.primaryStr()] ?: searchBook.toBook()
        val coroutine = viewModel.getToc(book, { toc, source ->
            waitDialog.dismiss()
            callBack?.changeTo(source, book, toc)
            onSuccess?.invoke()
        }, {
            waitDialog.dismiss()
            AppLog.put("换源获取目录出错\n$it", it, true)
        })
        waitDialog.setOnCancelListener {
            coroutine.cancel()
        }
    }

    /**
     * 更新分组菜单
     */
    private fun upGroupMenu() {
        binding.toolBar.menu.findItem(R.id.menu_group)?.run {
            subMenu?.transaction { menu ->
                val selectedGroup = AppConfig.searchGroup
                menu.removeGroup(R.id.source_group)
                val allItem = menu.add(R.id.source_group, Menu.NONE, Menu.NONE, R.string.all_source)
                var hasSelectedGroup = false
                groups.forEach { group ->
                    menu.add(R.id.source_group, Menu.NONE, Menu.NONE, group)?.let {
                        if (group == selectedGroup) {
                            it.isChecked = true
                            hasSelectedGroup = true
                        }
                    }
                }
                menu.setGroupCheckable(R.id.source_group, true, true)
                if (hasSelectedGroup) {
                    title = getString(R.string.group) + "(" + AppConfig.searchGroup + ")"
                } else {
                    allItem.isChecked = true
                    title = getString(R.string.group)
                }
            }
        }
    }

    /**
     * 更新分组菜单名
     */
    private fun upGroupMenuName() {
        val menuGroup = binding.toolBar.menu.findItem(R.id.menu_group)
        val searchGroup = AppConfig.searchGroup
        if (searchGroup.isEmpty()) {
            menuGroup?.title = getString(R.string.group)
        } else {
            menuGroup?.title = getString(R.string.group) + "($searchGroup)"
        }
    }

    override fun observeLiveBus() {
        observeEvent<String>(EventBus.SOURCE_CHANGED) {
            adapter.notifyItemRangeChanged(
                0,
                adapter.itemCount,
                bundleOf(Pair("upCurSource", oldBookUrl))
            )
        }
    }

    interface CallBack {
        val oldBook: Book?
        fun changeTo(source: BookSource, book: Book, toc: List<BookChapter>)
    }

}