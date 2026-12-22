/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/MicroG-RE/pull/373
 * https://github.com/MorpheApp/MicroG-RE/pull/412
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.icu.util.ULocale
import android.os.Build
import android.text.format.DateUtils
import android.util.AttributeSet
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isEmpty
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.google.android.gms.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.listitem.ListItemLayout
import kotlinx.coroutines.launch
import org.microg.gms.ui.MorphePeople.Contribution
import org.microg.gms.ui.MorphePeople.People
import org.microg.gms.ui.MorphePeople.Person
import org.microg.tools.ui.FrostedDrawable
import java.text.FieldPosition
import java.text.NumberFormat
import java.util.Formatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/** Which of the people behind Morphe a [PeopleSheet] lists. */
enum class PeopleList { CONTRIBUTORS, SUPPORTERS }

/**
 * The contributors or the supporters of Morphe, on a full screen page laid out like the people
 * dialogs of Morphe Manager: a grid of pictures from the Morphe API, the contributors by period
 * (each opening an inline card of what they committed) and followed by the projects Morphe MicroG grew
 * out of, the supporters by how many back Morphe.
 */
object PeopleSheet {
    private const val TAG = "PeopleSheet"
    private const val DONATE_URL = "https://morphe.software/donate"
    private const val SUPPORTERS_URL = "https://opencollective.com/morpheapp"

    // Least width a person takes: their picture and enough of a name to tell them by
    private const val PERSON_CELL_WIDTH_DP = 84
    private const val MIN_COLUMNS = 3

    private const val HEADER_ICON_TILE_ALPHA = 0.2f

    /** A project credited by a link to the people who wrote it, going by its initial. */
    private class Project(val name: String, val organization: String, val url: String)

    private val currentProject = Project("Morphe MicroG", "MorpheApp", "https://github.com/MorpheApp/MicroG-RE/graphs/contributors")
    private val priorProjects = listOf(
        Project("microG", "microg", "https://github.com/microg/GmsCore/graphs/contributors"),
        Project("ReVanced", "ReVanced", "https://github.com/ReVanced/GmsCore/graphs/contributors"),
    )

    private enum class Period(
        @param:StringRes val label: Int,
        val key: String,
        val contributors: (People) -> List<Person>,
    ) {
        ALL_TIME(R.string.people_all_time, MorphePeople.PERIOD_ALL_TIME, People::contributors),
        SIX_MONTHS(R.string.people_6_months, MorphePeople.PERIOD_6_MONTHS, People::contributors6Months),
        THREE_MONTHS(R.string.people_3_months, MorphePeople.PERIOD_3_MONTHS, People::contributors3Months),
    }

    @SuppressLint("InflateParams")
    fun show(activity: FragmentActivity, list: PeopleList) {
        val context: Context = activity
        val dialog = ComponentDialog(context, R.style.ThemeOverlay_MicroG_PeoplePage)
        val view = LayoutInflater.from(dialog.context).inflate(R.layout.dialog_people, null)

        val title = view.findViewById<TextView>(R.id.people_title)
        val subtitle = view.findViewById<TextView>(R.id.people_subtitle)
        val periodButton = view.findViewById<View>(R.id.people_period)
        val loading = view.findViewById<View>(R.id.people_loading)
        val recycler = view.findViewById<RecyclerView>(R.id.people_list)

        view.findViewById<ImageView>(R.id.people_icon).setImageResource(
            if (list == PeopleList.CONTRIBUTORS) org.microg.tools.ui.R.drawable.ic_contributors else org.microg.tools.ui.R.drawable.ic_volunteer
        )
        title.setText(
            if (list == PeopleList.CONTRIBUTORS) org.microg.tools.ui.R.string.about_morphe_contributors
            else org.microg.tools.ui.R.string.about_morphe_supporters
        )
        view.findViewById<View>(R.id.people_become_supporter_glass).isVisible = list == PeopleList.SUPPORTERS
        view.findViewById<View>(R.id.people_become_supporter).setOnClickListener { openUrl(context, DONATE_URL) }
        view.findViewById<View>(R.id.people_close).setOnClickListener { dialog.dismiss() }

        val locale = AppCompatDelegate.getApplicationLocales()[0]
            ?: ConfigurationCompat.getLocales(context.resources.configuration)[0]
            ?: Locale.getDefault()
        val metrics = context.resources.displayMetrics
        fun columnsFor(widthPx: Int): Int {
            val widthDp = widthPx / metrics.density - 32
            return max(MIN_COLUMNS, (widthDp / PERSON_CELL_WIDTH_DP).toInt())
        }

        var columns = columnsFor(metrics.widthPixels)
        var people: People? = null
        var unavailable = false
        var period = Period.ALL_TIME
        var focusedName: String? = null
        var lastScrolledName: String? = null
        var currentContributions: Map<String, Contribution> = emptyMap()

        lateinit var render: () -> Unit

        val adapter = PeopleAdapter(
            onPersonClick = { person ->
                val contribution = if (list == PeopleList.CONTRIBUTORS) currentContributions[person.name] else null
                when {
                    person.name == focusedName -> {
                        focusedName = null
                        render()
                    }
                    contribution != null -> {
                        focusedName = person.name
                        render()
                    }
                    else -> person.url.takeIf { it.isNotEmpty() }?.let { openUrl(context, it) }
                }
            },
            onOpenUrl = { openUrl(context, it) },
            onOpenFromCard = { url ->
                focusedName = null
                render()
                openUrl(context, url)
            },
        )

        val layoutManager = GridLayoutManager(dialog.context, columns).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) =
                    if (adapter.currentList.getOrNull(position) is Item.PersonItem) 1 else columns
            }
        }
        recycler.layoutManager = layoutManager
        recycler.adapter = adapter
        recycler.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val newWidth = right - left
            val oldWidth = oldRight - oldLeft
            if (newWidth > 0 && newWidth != oldWidth) {
                val newColumns = columnsFor(newWidth)
                if (newColumns != columns) {
                    columns = newColumns
                    layoutManager.spanCount = columns
                    focusedName = null
                    recycler.post { render() }
                }
            }
        }

        // Back closes an open contribution card before closing the dialog
        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                focusedName = null
                render()
            }
        }
        dialog.onBackPressedDispatcher.addCallback(dialog, backCallback)

        render = {
            val loaded = people
            loading.visibility = if (loaded == null && !unavailable) View.VISIBLE else View.GONE
            val periods = loaded?.takeIf { list == PeopleList.CONTRIBUTORS }
                ?.let { p -> Period.entries.filter { it.contributors(p).isNotEmpty() } }.orEmpty()
            if (period !in periods) period = Period.ALL_TIME
            periodButton.visibility = if (periods.size > 1) View.VISIBLE else View.GONE
            periodButton.setOnClickListener { anchor ->
                PopupMenu(dialog.context, anchor).apply {
                    periods.forEachIndexed { index, option ->
                        menu.add(Menu.NONE, index, index, option.label).isChecked = option == period
                    }
                    menu.setGroupCheckable(Menu.NONE, true, true)
                    setOnMenuItemClickListener { item ->
                        val picked = periods[item.itemId]
                        if (picked != period) {
                            period = picked
                            focusedName = null
                            render()
                        }
                        true
                    }
                }.show()
            }

            val persons = when (list) {
                PeopleList.CONTRIBUTORS -> loaded?.let(period.contributors)
                PeopleList.SUPPORTERS -> loaded?.supporters
            }.orEmpty()
            currentContributions = loaded?.takeIf { list == PeopleList.CONTRIBUTORS }
                ?.contributorDetails?.get(period.key)
                .orEmpty()
            // Only while the person is still listed with something to show
            val openName = focusedName?.takeIf { name ->
                name in currentContributions && persons.any { it.name == name }
            }
            if (openName == null) {
                lastScrolledName = null
                adapter.animatedCardPerson = null
            }
            backCallback.isEnabled = openName != null

            val res = context.resources
            subtitle.text = when (list) {
                PeopleList.CONTRIBUTORS -> persons.size.takeIf { it > 0 }
                    ?.let { res.getQuantityString(R.plurals.people_contributor_count, it, it.toString()) + " · " + res.getString(period.label) }
                    ?: if (unavailable) res.getString(R.string.people_unavailable) else ""
                PeopleList.SUPPORTERS -> listOfNotNull(
                    res.getString(R.string.people_supporters_description),
                    loaded?.supportersTotal?.takeIf { it > 0 }?.toString()
                ).joinToString(" · ")
            }

            val items = mutableListOf<Item>()
            if (persons.isEmpty() && unavailable) {
                items += Item.Row(
                    key = "unavailable", title = res.getString(R.string.people_unavailable),
                    icon = R.drawable.ic_cloud_off, url = null
                )
            }
            val mirrored = recycler.layoutDirection == View.LAYOUT_DIRECTION_RTL
            var openCardPosition = -1
            if (list == PeopleList.CONTRIBUTORS) {
                val rows = persons.chunked(columns)
                rows.forEachIndexed { rowIndex, row ->
                    val focusedColumn = row.indexOfFirst { it.name == openName }
                    row.forEachIndexed { column, person ->
                        val focused = column == focusedColumn
                        items += Item.PersonItem(
                            key = "person:" + person.url,
                            person = person,
                            focused = focused,
                            faded = openName != null && !focused,
                        )
                    }
                    if (focusedColumn >= 0) {
                        val person = row[focusedColumn]
                        val middle = (focusedColumn + 0.5f) / columns
                        openCardPosition = items.size
                        items += Item.CardItem(
                            key = "card:$rowIndex:${person.name}",
                            person = person,
                            contribution = currentContributions.getValue(person.name),
                            arrowAt = if (mirrored) 1f - middle else middle,
                            locale = locale,
                        )
                    }
                }
            } else {
                persons.forEachIndexed { index, person ->
                    // Keyed by place for the supporters: two of them may link to the same page
                    items += Item.PersonItem(key = "person:$index", person = person)
                }
            }
            when (list) {
                PeopleList.CONTRIBUTORS -> if (loaded != null || unavailable) {
                    // Not ahead of the list: people arriving above would push it out of view
                    if (persons.isEmpty()) items += currentProject.toRow(0, 1)
                    items += Item.Section("prior", R.string.people_prior_development, R.drawable.ic_history)
                    priorProjects.forEachIndexed { index, project -> items += project.toRow(index, priorProjects.size) }
                }
                PeopleList.SUPPORTERS -> {
                    val unlisted = (loaded?.supportersTotal ?: 0) - persons.size
                    if (persons.isNotEmpty() && unlisted > 0) {
                        items += Item.Row(
                            key = "more", title = res.getString(R.string.people_more, unlisted.toString()),
                            icon = org.microg.tools.ui.R.drawable.ic_volunteer, url = SUPPORTERS_URL
                        )
                    }
                }
            }

            val scrollToPosition = if (openName != null && openName != lastScrolledName) {
                lastScrolledName = openName
                openCardPosition
            } else {
                -1
            }
            adapter.submitList(items) {
                if (scrollToPosition >= 0 && dialog.isShowing) {
                    scrollCardIntoViewWhenLaidOut(recycler, scrollToPosition)
                }
            }
        }

        render()
        val job = activity.lifecycleScope.launch {
            // Cached lists show at once, then the network brings them up to date where they aged
            MorphePeople.cached(context, locale)?.let { people = it; render() }
            val fresh = MorphePeople.refresh(context, locale)
            people = fresh
            unavailable = fresh == null
            render()
        }
        // A plain dialog does not survive the activity being recreated: close it with the
        // activity rather than leak its window.
        val closeWithActivity = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss()
        }
        activity.lifecycle.addObserver(closeWithActivity)
        dialog.setOnDismissListener {
            job.cancel()
            activity.lifecycle.removeObserver(closeWithActivity)
        }

        dialog.setContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog.window?.let { layOutFullScreen(it, view, recycler) }
        dialog.show()
    }

    private fun scrollCardIntoViewWhenLaidOut(recycler: RecyclerView, position: Int) {
        fun scrollNow() {
            val holder = recycler.findViewHolderForAdapterPosition(position)
            if (holder == null) {
                recycler.smoothScrollToPosition(position)
                return
            }
            val visibleBottom = recycler.height - recycler.paddingBottom
            val overflowBottom = holder.itemView.bottom - visibleBottom
            if (overflowBottom > 0) {
                val maxScroll = (holder.itemView.top - recycler.paddingTop).coerceAtLeast(0)
                val scrollBy = overflowBottom.coerceAtMost(maxScroll)
                if (scrollBy > 0) recycler.smoothScrollBy(0, scrollBy)
            } else if (holder.itemView.top < recycler.paddingTop) {
                recycler.smoothScrollBy(0, holder.itemView.top - recycler.paddingTop)
            }
        }

        if (recycler.isLayoutRequested) {
            recycler.doOnNextLayout { scrollNow() }
        } else {
            scrollNow()
        }
    }

    /**
     * Spreads the page under the system bars, as the About page under it is: the header clears
     * the status bar, the buttons the navigation bar, and the grid scrolls on under both, with
     * room at its ends to bring its first and last rows out from under them.
     */
    private fun layOutFullScreen(window: Window, view: View, recycler: RecyclerView) {
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        val night = (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }

        val header = view.findViewById<View>(R.id.people_header)
        val buttons = view.findViewById<View>(R.id.people_buttons)
        val headerTop = header.paddingTop
        val buttonsBottom = buttons.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, right = bars.right)
            header.updatePadding(top = headerTop + bars.top)
            buttons.updatePadding(bottom = buttonsBottom + bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        buttons.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) recycler.updatePadding(bottom = bottom - top)
        }

        val density = view.resources.displayMetrics.density
        val page = MaterialColors.getColor(view, org.microg.gms.base.core.R.attr.colorSettingsPage)
        FrostedDrawable.apply(view.findViewById(R.id.people_close_glass), recycler, page, page, Float.MAX_VALUE, Float.MAX_VALUE)

        val primary = MaterialColors.getColor(view, androidx.appcompat.R.attr.colorPrimary)
        view.findViewById<View>(R.id.people_icon_tile).backgroundTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, (255 * HEADER_ICON_TILE_ALPHA).roundToInt()))

        // The filled button is a tint of the theme's color over the glass, edged in more of it
        val supporterFill = ColorUtils.setAlphaComponent(primary, (255 * if (night) 0.3f else 0.25f).roundToInt())
        FrostedDrawable.apply(
            view.findViewById(R.id.people_become_supporter_glass), recycler, page,
            ColorUtils.compositeColors(supporterFill, page), Float.MAX_VALUE, Float.MAX_VALUE
        )
        view.findViewById<MaterialButton>(R.id.people_become_supporter).strokeColor =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, (255 * if (night) 0.5f else 0.4f).roundToInt()))

        val band = FrostedDrawable.applyBand(header, recycler, page)
        fun updateBand() {
            if (recycler.isEmpty()) return
            // A first row scrolled out of the grid is well past the header
            val first = recycler.layoutManager?.findViewByPosition(0)
            band.setBandRoom(if (first != null) (first.top - header.height).toFloat() else 0f)
        }
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = updateBand()
        })
        recycler.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBand() }
        header.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                val atStart = !recycler.canScrollVertically(-1)
                recycler.updatePadding(top = bottom - top + (FrostedDrawable.BAND_GAP_DP * density).roundToInt())
                // Rows already laid out would stay where they are, under the header
                if (atStart) recycler.scrollToPosition(0)
            }
        }
    }

    private fun Project.toRow(position: Int, count: Int) = Item.Row(
        key = "project:$name", title = name, subtitle = "github.com/$organization",
        initial = name.take(1).uppercase(), url = url, position = position, count = count
    )

    private fun openUrl(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open $url", e)
        }
    }

    private sealed class Item(val key: String) {
        class PersonItem(
            key: String,
            val person: Person,
            val focused: Boolean = false,
            val faded: Boolean = false,
        ) : Item(key)

        class CardItem(
            key: String,
            val person: Person,
            val contribution: Contribution,
            val arrowAt: Float,
            val locale: Locale,
        ) : Item(key)

        class Section(key: String, @param:StringRes val title: Int, @param:DrawableRes val icon: Int) : Item(key)

        class Row(
            key: String,
            val title: String,
            val subtitle: String? = null,
            val initial: String? = null,
            @param:DrawableRes val icon: Int = 0,
            val url: String?,
            val position: Int = 0,
            val count: Int = 1,
        ) : Item(key)
    }

    private class PeopleAdapter(
        private val onPersonClick: (Person) -> Unit,
        private val onOpenUrl: (String) -> Unit,
        private val onOpenFromCard: (String) -> Unit,
    ) : ListAdapter<Item, RecyclerView.ViewHolder>(object : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(oldItem: Item, newItem: Item) = oldItem.key == newItem.key

        override fun areContentsTheSame(oldItem: Item, newItem: Item) = when (oldItem) {
            is Item.PersonItem if newItem is Item.PersonItem ->
                oldItem.person == newItem.person &&
                    oldItem.focused == newItem.focused &&
                    oldItem.faded == newItem.faded

            is Item.CardItem if newItem is Item.CardItem ->
                oldItem.person == newItem.person &&
                    oldItem.contribution == newItem.contribution &&
                    oldItem.arrowAt == newItem.arrowAt &&
                    oldItem.locale == newItem.locale

            is Item.Row if newItem is Item.Row ->
                oldItem.title == newItem.title &&
                    oldItem.position == newItem.position && oldItem.count == newItem.count

            is Item.Section if newItem is Item.Section ->
                oldItem.title == newItem.title &&
                    oldItem.icon == newItem.icon

            else -> false
        }

        override fun getChangePayload(oldItem: Item, newItem: Item): Any? = when {
            oldItem is Item.PersonItem && newItem is Item.PersonItem && oldItem.person == newItem.person ->
                PAYLOAD_FOCUS

            oldItem is Item.CardItem && newItem is Item.CardItem ->
                PAYLOAD_CARD_CONTENT

            else -> null
        }
    }) {

        // People whose picture already came in, so one scrolled away and back does not pop again
        private val entered = HashSet<String>()

        // Contributor whose card last grew open, so updates or scrolling back do not replay it
        var animatedCardPerson: String? = null

        private val cardOpenInterpolator = PathInterpolator(0.2f, 0.9f, 0.3f, 1.05f)

        override fun getItemViewType(position: Int) = when (getItem(position)) {
            is Item.PersonItem -> TYPE_PERSON
            is Item.CardItem -> TYPE_CARD
            is Item.Section -> TYPE_SECTION
            is Item.Row -> TYPE_ROW
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_CARD -> CardViewHolder(inflater.inflate(R.layout.item_people_card, parent, false))
                TYPE_PERSON -> object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_people_person, parent, false)) {}
                TYPE_SECTION -> object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_people_section, parent, false)) {}
                else -> object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_people_row, parent, false)) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val view = holder.itemView
            when (val item = getItem(position)) {
                is Item.PersonItem -> bindPerson(view, item, position)
                is Item.CardItem -> bindCard(holder as CardViewHolder, item, animateOpen = true)
                is Item.Section -> {
                    view.findViewById<ImageView>(R.id.section_icon).setImageResource(item.icon)
                    view.findViewById<TextView>(R.id.section_title).setText(item.title)
                }
                is Item.Row -> bindRow(view, item)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) {
                super.onBindViewHolder(holder, position, payloads)
                return
            }
            when (val item = getItem(position)) {
                is Item.PersonItem -> if (PAYLOAD_FOCUS in payloads) {
                    bindPersonFocus(holder.itemView, item, animate = true)
                }
                is Item.CardItem -> if (PAYLOAD_CARD_CONTENT in payloads) {
                    bindCard(holder as CardViewHolder, item, animateOpen = false)
                }
                else -> super.onBindViewHolder(holder, position, payloads)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            super.onViewRecycled(holder)
            if (holder is CardViewHolder) {
                holder.cancelOpenAnimation()
                holder.avatar.dispose()
            } else if (holder.itemViewType == TYPE_PERSON) {
                holder.itemView.findViewById<View>(R.id.person_content).animate().cancel()
                holder.itemView.findViewById<View>(R.id.person_focus_ring).animate().cancel()
                holder.itemView.findViewById<View>(R.id.person_frame).animate().cancel()
                holder.itemView.findViewById<ImageView>(R.id.person_avatar).dispose()
            }
        }

        private fun bindPerson(view: View, item: Item.PersonItem, position: Int) {
            val person = item.person
            val context = view.context
            val density = context.resources.displayMetrics.density
            val ring = view.findViewById<PulsingRingView>(R.id.person_ring)
            val initial = view.findViewById<TextView>(R.id.person_initial)
            val avatar = view.findViewById<ImageView>(R.id.person_avatar)
            view.findViewById<TextView>(R.id.person_name).text = person.name
            view.contentDescription = person.name
            view.setOnClickListener { onPersonClick(person) }
            bindPersonFocus(view, item, animate = false)

            // A Mega Supporter's picture sits inside a ring, smaller by the ring and its gap
            ring.visibility = if (person.mega) View.VISIBLE else View.GONE
            ring.color = ContextCompat.getColor(context, R.color.people_mega_ring)
            val size = ((if (person.mega) 48 else 56) * density).toInt()
            for (target in listOf(initial, avatar)) {
                val params = target.layoutParams
                if (params.width != size) {
                    params.width = size
                    params.height = size
                    target.layoutParams = params
                }
            }

            loadAvatar(avatar, initial, person.name, person.avatar)

            // Each picture pops in a moment after the one before it, corner to corner across
            // the first screenful; later ones come in as they are scrolled to
            val frame = view.findViewById<View>(R.id.person_frame)
            frame.animate().cancel()
            if (entered.add(item.key)) {
                val columns = ((view.parent as? RecyclerView)?.layoutManager as? GridLayoutManager)?.spanCount ?: 1
                val row = position / columns
                val column = position % columns
                val order = if (row < STAGGERED_ROWS) row + column else column
                frame.scaleX = ENTRANCE_SCALE
                frame.scaleY = ENTRANCE_SCALE
                frame.alpha = 0f
                frame.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setStartDelay(order * STAGGER_MILLIS)
                    .setDuration(ENTRANCE_MILLIS)
                    .setInterpolator(OvershootInterpolator())
                    .start()
            } else {
                frame.scaleX = 1f
                frame.scaleY = 1f
                frame.alpha = 1f
            }
        }

        private fun bindPersonFocus(view: View, item: Item.PersonItem, animate: Boolean) {
            val targetAlpha = if (item.faded) UNFOCUSED_PERSON_ALPHA else 1f
            val focusRing = view.findViewById<View>(R.id.person_focus_ring)
            // Not the item view: its animator is the one the RecyclerView moves items with, and
            // cancelling that from a bind recycles a view that is still detached
            val content = view.findViewById<View>(R.id.person_content)
            content.animate().cancel()
            focusRing.animate().cancel()
            if (animate) {
                content.animate().alpha(targetAlpha).setDuration(FOCUS_FADE_MILLIS).start()
                if (item.focused) {
                    focusRing.isVisible = true
                    focusRing.animate().withEndAction(null).alpha(1f).setDuration(FOCUS_FADE_MILLIS).start()
                } else if (focusRing.isVisible) {
                    focusRing.animate().alpha(0f).setDuration(FOCUS_FADE_MILLIS)
                        .withEndAction { focusRing.isVisible = false }
                        .start()
                }
            } else {
                content.alpha = targetAlpha
                focusRing.alpha = if (item.focused) 1f else 0f
                focusRing.isVisible = item.focused
            }
        }

        private fun bindCard(holder: CardViewHolder, item: Item.CardItem, animateOpen: Boolean) {
            val context = holder.itemView.context
            val density = context.resources.displayMetrics.density
            holder.cancelOpenAnimation()
            holder.cardDrawable.arrowAt = item.arrowAt
            ViewCompat.setAccessibilityPaneTitle(holder.cardRoot, item.person.name)

            loadAvatar(holder.avatar, holder.initial, item.person.name, item.person.avatar)
            holder.name.text = item.person.name

            val range = monthRange(context, item.contribution, item.locale)
            holder.range.text = range
            holder.range.visibility = if (range == null) View.GONE else View.VISIBLE

            val formattedCommits = NumberFormat.getIntegerInstance(item.locale).format(item.contribution.commits)
            holder.commits.text = context.resources.getQuantityString(
                R.plurals.contributor_commits,
                item.contribution.commits,
                formattedCommits,
            )
            ViewCompat.replaceAccessibilityAction(
                holder.commits,
                AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                context.getString(R.string.contributor_commits_search),
                null,
            )
            holder.commits.setOnClickListener {
                onOpenFromCard(item.contribution.commitSearchUrl(item.person.name))
            }

            val summaryLines = item.contribution.summary
            if (summaryLines.isEmpty()) {
                holder.summary.visibility = View.GONE
                holder.summary.removeAllViews()
            } else {
                holder.summary.visibility = View.VISIBLE
                holder.summary.removeAllViews()
                val inflater = LayoutInflater.from(context)
                val dotSize = (SUMMARY_DOT_DP * density).toInt()
                val spacing = (SUMMARY_SPACING_DP * density).toInt()
                summaryLines.forEachIndexed { index, line ->
                    val row = inflater.inflate(R.layout.item_people_card_summary, holder.summary, false)
                    if (index > 0) {
                        (row.layoutParams as ViewGroup.MarginLayoutParams).topMargin = spacing
                    }
                    val textView = row.findViewById<TextView>(R.id.summary_text)
                    textView.text = line
                    val dot = row.findViewById<View>(R.id.summary_dot)
                    val dotTop = ((textView.lineHeight - dotSize) / 2).coerceAtLeast(0)
                    (dot.layoutParams as ViewGroup.MarginLayoutParams).topMargin = dotTop
                    holder.summary.addView(row)
                }
            }

            holder.profile.setOnClickListener {
                item.person.url.takeIf { it.isNotEmpty() }?.let(onOpenFromCard)
            }

            val shouldAnimate = animateOpen && animatedCardPerson != item.person.name
            if (shouldAnimate) {
                animatedCardPerson = item.person.name
                holder.scheduleOpenAnimation(cardOpenInterpolator)
            } else {
                holder.cardRoot.scaleX = 1f
                holder.cardRoot.scaleY = 1f
            }
        }

        private fun loadAvatar(avatar: ImageView, initial: TextView, name: String, avatarUrl: String?) {
            initial.text = name.take(1).uppercase()
            initial.visibility = View.VISIBLE
            avatar.dispose()
            avatar.setImageDrawable(null)
            if (avatarUrl != null) {
                avatar.load(avatarUrl) {
                    crossfade(true)
                    // Gone once the picture is there, so it does not show through a clear one
                    listener(onSuccess = { _, _ -> initial.visibility = View.INVISIBLE })
                }
            }
        }

        private fun bindRow(view: View, item: Item.Row) {
            view.findViewById<ListItemLayout>(R.id.people_row_layout).updateAppearance(item.position, item.count)
            val initial = view.findViewById<TextView>(R.id.row_initial)
            val icon = view.findViewById<ImageView>(R.id.row_icon)
            if (item.initial != null) {
                initial.visibility = View.VISIBLE
                initial.text = item.initial
                icon.visibility = View.GONE
            } else {
                initial.visibility = View.GONE
                icon.visibility = View.VISIBLE
                icon.setImageResource(item.icon)
            }
            view.findViewById<TextView>(R.id.row_title).text = item.title
            view.findViewById<TextView>(R.id.row_subtitle).apply {
                text = item.subtitle
                visibility = if (item.subtitle == null) View.GONE else View.VISIBLE
            }
            // Rows that leave for the browser say so
            view.findViewById<View>(R.id.row_open).visibility = if (item.url != null) View.VISIBLE else View.GONE
            val card = view.findViewById<View>(R.id.people_row_card)
            card.isClickable = item.url != null
            card.setOnClickListener(item.url?.let { url -> View.OnClickListener { onOpenUrl(url) } })
        }

        private class CardViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val cardRoot: View = view.findViewById(R.id.card_root)
            val initial: TextView = view.findViewById(R.id.card_initial)
            val avatar: ImageView = view.findViewById(R.id.card_avatar)
            val name: TextView = view.findViewById(R.id.card_name)
            val range: TextView = view.findViewById(R.id.card_range)
            val commits: TextView = view.findViewById(R.id.card_commits)
            val summary: LinearLayout = view.findViewById(R.id.card_summary)
            val profile: View = view.findViewById(R.id.card_profile)
            val cardDrawable: ContributionCardDrawable

            private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null

            init {
                val density = view.resources.displayMetrics.density
                val surfaceColor = MaterialColors.getColor(
                    cardRoot,
                    org.microg.gms.base.core.R.attr.colorSettingsCard,
                )
                val outlineColor = MaterialColors.getColor(
                    cardRoot,
                    com.google.android.material.R.attr.colorOutlineVariant,
                )
                val primaryColor = MaterialColors.getColor(
                    cardRoot,
                    androidx.appcompat.R.attr.colorPrimary,
                )
                val highlightColor = MaterialColors.getColor(
                    cardRoot,
                    androidx.appcompat.R.attr.colorControlHighlight,
                )

                cardDrawable = ContributionCardDrawable(surfaceColor, outlineColor, density)
                cardRoot.background = cardDrawable

                val pillFill = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PILL_CORNER_DP * density
                    setColor(ColorUtils.setAlphaComponent(primaryColor, (255 * ACCENT_STEP_ALPHA).roundToInt()))
                }
                val pillMask = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PILL_CORNER_DP * density
                    setColor(Color.WHITE)
                }
                commits.background = RippleDrawable(ColorStateList.valueOf(highlightColor), pillFill, pillMask)

                val corner = CARD_CORNER_DP * density
                val footerMask = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, corner, corner, corner, corner)
                    setColor(Color.WHITE)
                }
                profile.background = RippleDrawable(ColorStateList.valueOf(highlightColor), null, footerMask)

                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) = cancelOpenAnimation()
                })
            }

            fun scheduleOpenAnimation(interpolator: PathInterpolator) {
                cardRoot.scaleX = CARD_OPEN_SCALE
                cardRoot.scaleY = CARD_OPEN_SCALE
                val listener = object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (cardRoot.width == 0 || itemView.alpha <= 0f) {
                            if (cardRoot.width > 0) {
                                cardRoot.pivotX = cardDrawable.arrowX(cardRoot.width.toFloat())
                                cardRoot.pivotY = 0f
                            }
                            return true
                        }
                        removePreDraw()
                        cardRoot.pivotX = cardDrawable.arrowX(cardRoot.width.toFloat())
                        cardRoot.pivotY = 0f
                        cardRoot.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(CARD_OPEN_MILLIS)
                            .setInterpolator(interpolator)
                            .start()
                        return true
                    }

                    private fun removePreDraw() {
                        if (preDrawListener === this) {
                            itemView.viewTreeObserver.removeOnPreDrawListener(this)
                            preDrawListener = null
                        }
                    }
                }
                preDrawListener = listener
                itemView.viewTreeObserver.addOnPreDrawListener(listener)
            }

            fun cancelOpenAnimation() {
                preDrawListener?.let {
                    if (itemView.viewTreeObserver.isAlive) {
                        itemView.viewTreeObserver.removeOnPreDrawListener(it)
                    }
                    preDrawListener = null
                }
                cardRoot.animate().cancel()
                cardRoot.scaleX = 1f
                cardRoot.scaleY = 1f
            }
        }

        companion object {
            const val TYPE_PERSON = 0
            const val TYPE_CARD = 1
            const val TYPE_SECTION = 2
            const val TYPE_ROW = 3

            val PAYLOAD_FOCUS = Any()
            val PAYLOAD_CARD_CONTENT = Any()

            const val STAGGER_MILLIS = 30L
            const val STAGGERED_ROWS = 8
            const val ENTRANCE_MILLIS = 300L
            const val ENTRANCE_SCALE = 0.6f

            const val UNFOCUSED_PERSON_ALPHA = 0.35f
            const val FOCUS_FADE_MILLIS = 200L

            const val CARD_CORNER_DP = 20f
            const val PILL_CORNER_DP = 999f
            const val ACCENT_STEP_ALPHA = 0.18f
            const val SUMMARY_DOT_DP = 6f
            const val SUMMARY_SPACING_DP = 8f
            const val CARD_OPEN_MILLIS = 200L
            const val CARD_OPEN_SCALE = 0.9f
        }
    }

    /**
     * Months of the first and the latest commit of [contribution], such as "Mar – Nov 2026" in
     * [locale], or null if the API does not say.
     */
    private fun monthRange(context: Context, contribution: Contribution, locale: Locale): String? {
        val first = contribution.firstMillis ?: return null
        val latest = contribution.latestMillis ?: return null
        val start = minOf(first, latest)
        val end = maxOf(first, latest)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            DateIntervalFormat.getInstance("yMMM", ULocale.forLocale(locale))
                .format(DateInterval(start, end), StringBuffer(), FieldPosition(0))
                .toString()
        } else {
            DateUtils.formatDateRange(
                context,
                Formatter(StringBuilder(), locale),
                start,
                end,
                DateUtils.FORMAT_SHOW_DATE or
                    DateUtils.FORMAT_NO_MONTH_DAY or
                    DateUtils.FORMAT_ABBREV_MONTH or
                    DateUtils.FORMAT_SHOW_YEAR,
            ).toString()
        }
    }
}

/**
 * Fills the contribution card with a surface fill and hairline border, its arrow sticking up out
 * of the top edge at [arrowAt] of its width. Keeps the outline convex over the body alone so
 * shadows render on every Android version back to API 21.
 */
private class ContributionCardDrawable(
    fillColor: Int,
    strokeColor: Int,
    density: Float,
) : Drawable() {
    private val cornerPx = 20f * density
    private val arrowWidthPx = 16f * density
    private val arrowHeightPx = 8f * density
    private val arrowSideInsetPx = 22f * density
    private val strokeWidthPx = 1f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
        color = strokeColor
    }
    private val path = Path()

    var arrowAt: Float = 0.5f
        set(value) {
            if (field != value) {
                field = value
                rebuildPath()
                invalidateSelf()
            }
        }

    fun arrowX(width: Float): Float = if (width > arrowSideInsetPx * 2f) {
        (arrowAt * width).coerceIn(arrowSideInsetPx, width - arrowSideInsetPx)
    } else {
        width / 2f
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildPath()
    }

    private fun rebuildPath() {
        path.reset()
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= arrowHeightPx) return

        val inset = strokeWidthPx / 2f
        val top = arrowHeightPx + inset
        val corner = (cornerPx - inset).coerceAtLeast(0f)
        val body = Path().apply {
            addRoundRect(
                RectF(b.left + inset, b.top + top, b.right - inset, b.bottom - inset),
                corner,
                corner,
                Path.Direction.CW,
            )
        }

        val halfArrow = arrowWidthPx / 2f
        val ax = b.left + arrowX(w)
        // Base of the arrow reaches slightly into the body so the two join without a seam
        val overlap = inset + 1f
        val arrow = Path().apply {
            moveTo(ax - halfArrow, b.top + top + overlap)
            lineTo(ax, b.top + inset)
            lineTo(ax + halfArrow, b.top + top + overlap)
            close()
        }
        path.op(body, arrow, Path.Op.UNION)
    }

    override fun draw(canvas: Canvas) {
        if (path.isEmpty) return
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    override fun getOutline(outline: Outline) {
        val b = bounds
        if (b.isEmpty) return
        // Cast by the body alone, keeping the outline convex as older Android versions require
        outline.setRoundRect(b.left, (b.top + arrowHeightPx).toInt(), b.right, b.bottom, cornerPx)
        outline.alpha = 1f
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * A ring around a round picture, with softer ones forever widening out of it and fading, so a
 * Mega Supporter draws the eye without a label saying why (as in Morphe Manager).
 */
class PulsingRingView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val ringWidth = 2 * density
    private val spread = 8 * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringWidth
    }
    private var pulse = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2400
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            pulse = it.animatedValue as Float
            invalidate()
        }
    }

    var color: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // The ring is as wide as a plain picture (56dp); the waves spread out from it
        val radius = (56 * density - ringWidth) / 2
        paint.color = color
        repeat(WAVES) { wave ->
            val progress = (pulse + wave.toFloat() / WAVES) % 1f
            paint.alpha = (255 * 0.8f * (1f - progress)).toInt()
            canvas.drawCircle(cx, cy, radius + spread * progress, paint)
        }
        paint.alpha = 255
        canvas.drawCircle(cx, cy, radius, paint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimation()
    }

    private fun updateAnimation() {
        if (isAttachedToWindow && isShown) {
            if (!animator.isStarted) animator.start()
        } else {
            animator.cancel()
        }
    }

    private companion object {
        const val WAVES = 2
    }
}
