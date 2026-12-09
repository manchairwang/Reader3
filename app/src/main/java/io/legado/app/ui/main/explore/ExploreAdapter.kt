package io.legado.app.ui.main.explore

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.view.children
import com.google.android.flexbox.FlexboxLayout
import io.legado.app.R
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.databinding.ItemFilletTextBinding
import io.legado.app.databinding.ItemFindBookBinding
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.source.clearExploreKindsCache
import io.legado.app.help.source.exploreKinds
import io.legado.app.data.appDb
import io.legado.app.lib.theme.accentColor
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.widget.dialog.TextDialog
import io.legado.app.utils.activity
import io.legado.app.utils.dpToPx
import io.legado.app.utils.gone
import io.legado.app.utils.removeLastElement
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.visible
import kotlinx.coroutines.CoroutineScope
import splitties.views.onLongClick

class ExploreAdapter(context: Context, val callBack: CallBack) :
    RecyclerAdapter<BookSourcePart, ItemFindBookBinding>(context) {

    private val recycler = arrayListOf<View>()
    private var exIndex = -1
    private var scrollTo = -1

    override fun getViewBinding(parent: ViewGroup): ItemFindBookBinding {
        return ItemFindBookBinding.inflate(inflater, parent, false)
    }

    override fun convert(
        holder: ItemViewHolder,
        binding: ItemFindBookBinding,
        item: BookSourcePart,
        payloads: MutableList<Any>
    ) {
        binding.run {
            if (holder.layoutPosition == itemCount - 1) {
                root.setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            } else {
                root.setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 0)
            }
            if (payloads.isEmpty()) {
                tvName.text = item.bookSourceName
                //排序能力标注: 一字一圈。实测过的站点实心, 没进过栏目只能按规则猜的做淡化,
                //免得出现"标了评但没有评分按钮"这种空口承诺
                val badge = io.legado.app.help.source.ExploreSortHelp.siteBadge(item)
                upSortBadges(llSortBadges, tvSortBadge1, tvSortBadge2, tvSortBadge3,
                    badge.chars, badge.confirmed)
            }
            if (exIndex == holder.layoutPosition) {
                ivStatus.setImageResource(R.drawable.ic_arrow_down)
                rotateLoading.loadingColor = context.accentColor
                rotateLoading.visible()
                if (scrollTo >= 0) {
                    callBack.scrollTo(scrollTo)
                }
                Coroutine.async(callBack.scope) {
                    item.exploreKinds()
                }.onSuccess { kindList ->
                    upKindList(flexbox, item.bookSourceUrl, kindList)
                }.onFinally {
                    rotateLoading.gone()
                    if (scrollTo >= 0) {
                        callBack.scrollTo(scrollTo)
                        scrollTo = -1
                    }
                }
            } else kotlin.runCatching {
                ivStatus.setImageResource(R.drawable.ic_arrow_right)
                rotateLoading.gone()
                recyclerFlexbox(flexbox)
                flexbox.gone()
            }
        }
    }

    /** 排序能力徽章: 每个字一个独立圆圈, 依次填入 字/评/新 中可用的那几个 */
    private fun upSortBadges(
        container: android.view.ViewGroup,
        b1: TextView, b2: TextView, b3: TextView,
        chars: String,
        confirmed: Boolean
    ) {
        if (chars.isEmpty()) {
            container.gone()
            return
        }
        val badges = arrayOf(b1, b2, b3)
        //规则猜的还没实测: 整组淡化到 45%, 视觉上区分"确定"和"可能"
        container.alpha = if (confirmed) 1f else 0.45f
        for (i in badges.indices) {
            val c = chars.getOrNull(i)
            if (c == null) {
                badges[i].gone()
            } else {
                badges[i].text = c.toString()
                badges[i].visible()
            }
        }
        container.visible()
    }

    /** 栏目标题加圆圈字标注: "字评" -> ⭕字 ⭕评 标题 */
    private fun decorateKindTitle(title: String, chars: String): CharSequence {
        if (chars.isEmpty()) return title
        val sb = android.text.SpannableStringBuilder()
        val size = 13.dpToPx()
        val gap = 2.dpToPx()
        chars.forEach { c ->
            val start = sb.length
            sb.append(c)
            sb.setSpan(
                io.legado.app.ui.widget.text.CircleBadgeSpan(
                    c.toString(), BADGE_FILL, BADGE_STROKE, 0, size, gap
                ),
                start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        sb.append(' ').append(title)
        return sb
    }

    private fun upKindList(flexbox: FlexboxLayout, sourceUrl: String, kinds: List<ExploreKind>) {
        if (kinds.isNotEmpty()) kotlin.runCatching {
            recyclerFlexbox(flexbox)
            flexbox.visible()
            //栏目标签标注这个栏目自己的排序能力: 进过就用实测, 没进过按规则猜(淡化)
            val part = appDb.bookSourceDao.getBookSource(sourceUrl)?.let { src ->
                io.legado.app.data.entities.BookSourcePart(
                    bookSourceUrl = src.bookSourceUrl,
                    bookSourceName = src.bookSourceName
                )
            }
            //隐藏进过但一本都抓不到的栏目; 若全被判死则照旧全部显示(否则卡片变空, 无从恢复)
            val indexed = kinds.withIndex().toList()
            val alive = indexed.filter { (index, kind) ->
                !io.legado.app.help.source.ExploreSortHelp.isDead(kind.url) &&
                    !io.legado.app.help.source.ExploreSortHelp.importedDead(
                        part, io.legado.app.help.source.ExploreSortHelp.kindKey(kind.title, index)
                    )
            }
            val shown = alive.ifEmpty { indexed }
            shown.forEach { (index, kind) ->
                val tv = getFlexboxChild(flexbox)
                flexbox.addView(tv)
                val kindBadge = io.legado.app.help.source.ExploreSortHelp.kindBadge(
                    part, io.legado.app.help.source.ExploreSortHelp.kindKey(kind.title, index), kind.url
                )
                tv.text = decorateKindTitle(kind.title, kindBadge.chars)
                kind.style().apply(tv)
                //栏目名要能看全: 书源自带的 flexBasisPercent(常见 0.2/0.25) 把 chip 压到 1/5 屏宽,
                //1080x2340 手机上可用宽度≈44dp, 4 字名变"武侠小…", 2 字名加上排序圈后直接空白。
                //丢掉宽度约束让 chip 按文字自适应, 塞不下由 flexWrap 换行
                (tv.layoutParams as com.google.android.flexbox.FlexboxLayout.LayoutParams)
                    .flexBasisPercent = -1f
                if (kind.url.isNullOrBlank()) {
                    tv.setOnClickListener(null)
                } else {
                    tv.setOnClickListener {
                        if (kind.title.startsWith("ERROR:")) {
                            it.activity?.showDialogFragment(TextDialog("ERROR", kind.url))
                        } else {
                            callBack.openExplore(sourceUrl, kind.title, kind.url)
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun getFlexboxChild(flexbox: FlexboxLayout): TextView {
        return if (recycler.isEmpty()) {
            ItemFilletTextBinding.inflate(inflater, flexbox, false).root
        } else {
            recycler.removeLastElement() as TextView
        }
    }

    @Synchronized
    private fun recyclerFlexbox(flexbox: FlexboxLayout) {
        recycler.addAll(flexbox.children)
        flexbox.removeAllViews()
    }

    override fun registerListener(holder: ItemViewHolder, binding: ItemFindBookBinding) {
        binding.apply {
            llTitle.setOnClickListener {
                val position = holder.layoutPosition
                val oldEx = exIndex
                exIndex = if (exIndex == position) -1 else position
                notifyItemChanged(oldEx, false)
                if (exIndex != -1) {
                    scrollTo = position
                    callBack.scrollTo(position)
                    notifyItemChanged(position, false)
                }
            }
            llTitle.onLongClick {
                showMenu(llTitle, holder.layoutPosition)
            }
        }
    }

    fun compressExplore(): Boolean {
        return if (exIndex < 0) {
            false
        } else {
            val oldExIndex = exIndex
            exIndex = -1
            notifyItemChanged(oldExIndex)
            true
        }
    }

    private fun showMenu(view: View, position: Int): Boolean {
        val source = getItem(position) ?: return true
        val popupMenu = PopupMenu(context, view)
        popupMenu.inflate(R.menu.explore_item)
        popupMenu.menu.findItem(R.id.menu_login).isVisible = source.hasLoginUrl
        popupMenu.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.menu_edit -> callBack.editSource(source.bookSourceUrl)
                R.id.menu_top -> callBack.toTop(source)
                R.id.menu_search -> callBack.searchBook(source)
                R.id.menu_login -> context.startActivity<SourceLoginActivity> {
                    putExtra("type", "bookSource")
                    putExtra("key", source.bookSourceUrl)
                }

                R.id.menu_refresh -> Coroutine.async(callBack.scope) {
                    source.clearExploreKindsCache()
                }.onSuccess {
                    notifyItemChanged(position)
                }

                R.id.menu_del -> callBack.deleteSource(source)
            }
            true
        }
        popupMenu.show()
        return true
    }

    interface CallBack {
        val scope: CoroutineScope
        fun scrollTo(pos: Int)
        fun openExplore(sourceUrl: String, title: String, exploreUrl: String?)
        fun editSource(sourceUrl: String)
        fun toTop(source: BookSourcePart)
        fun deleteSource(source: BookSourcePart)
        fun searchBook(bookSource: BookSourcePart)
    }

    companion object {
        //徽章配色: 半透明绿底+绿描边(与 bg_sort_badge.xml 一致)
        private val BADGE_FILL = 0x334CAF50
        private val BADGE_STROKE = 0x804CAF50.toInt()
    }
}
