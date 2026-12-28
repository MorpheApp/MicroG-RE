/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg/pull/373
 * https://github.com/MorpheApp/morphe-microg/pull/378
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

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AnimationUtils
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.NestedScrollingChild2
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.core.graphics.drawable.toDrawable

/**
 * Gives every settings page its own scroll position, although they all share one scroll view
 * (the one the collapsing app bar follows).
 *
 * A new page opens at the top with the large title expanded; going back returns a page to
 * where it was left. While the shared scroll view and the app bar move for the incoming page,
 * the outgoing one is held where it is on screen, so it does not jump during its exit animation.
 *
 * Pages scroll only through that view, so the lists of their own get no scrollbar: one was drawn
 * all the same while dragging on a list, with its thumb running down the side of the page.
 *
 * Pages slide in over one another, so each gets the page background, and the page under the
 * one sliding is dimmed with it.
 */
class PageScrollKeeper(
    private val scrollView: NestedScrollView,
    private val appBar: AppBarLayout,
    private val navHost: Fragment,
) : NavController.OnDestinationChangedListener {

    private class PageState(val scrollY: Int, val collapsed: Boolean)

    private val states = HashMap<String, PageState>()
    private var currentId: String? = null
    private var appBarOffset = 0
    private var pending: ViewTreeObserver.OnPreDrawListener? = null
    private var barWatch: ViewTreeObserver.OnPreDrawListener? = null
    private var pagesEasing: ValueAnimator? = null
    private val overScrollMode = scrollView.overScrollMode
    private val pageBackground = MaterialColors.getColor(scrollView, org.microg.gms.base.core.R.attr.colorSettingsPage)
    private val dims = ArrayList<() -> Unit>()

    init {
        appBar.addOnOffsetChangedListener { _, offset -> appBarOffset = offset }
        navHost.childFragmentManager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                hideListScrollbars(v)
                // A page slides in over the one it leaves: it has to hide it
                if (v.background == null) v.setBackgroundColor(pageBackground)
            }
        }, false)
    }

    override fun onDestinationChanged(controller: NavController, destination: NavDestination, arguments: Bundle?) {
        val entryId = controller.currentBackStackEntry?.id ?: return
        if (entryId == currentId) return
        currentId?.let {
            states[it] = PageState(scrollView.scrollY, appBarOffset < -appBar.totalScrollRange / 2)
        }
        currentId = entryId
        // Entries are unique per visit, so a page met again is one returned to by going back
        val back = states.containsKey(entryId)
        val target = states.remove(entryId) ?: PageState(0, false)
        dims.toList().forEach { it() }

        val container = navHost.view as? ViewGroup
        pending?.let { container?.viewTreeObserver?.removeOnPreDrawListener(it) }
        pending = null
        stopEasingBarResize()
        pagesEasing?.end()
        pagesEasing = null
        // Ends a scroll the outgoing page's lists still run. Their fling would otherwise carry on
        // into the incoming page through the shared scroll view, and a list taken away mid-fling
        // never tells that view it stopped: it would go on taking the list for one scrolling it,
        // and leave every drag after to it, which a page without a list of its own (Self-Check)
        // never takes up. Whatever claim is left is cleared too.
        container?.let { stopNestedScrolls(it) }
        scrollView.onStopNestedScroll(scrollView, ViewCompat.TYPE_TOUCH)
        scrollView.onStopNestedScroll(scrollView, ViewCompat.TYPE_NON_TOUCH)
        // Stops a fling of the shared scroll view itself, for the same reason. The scroll that
        // stops it is ended now: ended with its next frame, it had the app bar snap back to
        // where it was, undoing the expanding or collapsing it is about to start.
        scrollView.fling(0)
        scrollView.stopNestedScroll(ViewCompat.TYPE_NON_TOUCH)
        // Until the incoming page is laid out, the scroll view still has the outgoing one's height.
        // A drag under way meanwhile would pull its edge at that page's end, and the edge, left
        // stretched once the new page opens at its top, would take every drag after it. Pages
        // built slowly while the finger is down (Self-Check) met it. No pull until the page is in.
        scrollView.overScrollMode = View.OVER_SCROLL_NEVER
        if (container == null) {
            scrollView.overScrollMode = overScrollMode
            scrollView.scrollTo(0, target.scrollY)
            appBar.setExpanded(!target.collapsed, false)
            return
        }
        // Taken now: once its fragment is replaced, the container no longer lists the outgoing
        // page among its children, it only keeps drawing it until its exit animation is over
        val outgoing = (0 until container.childCount).map { container.getChildAt(it) }
        val before = screenY(container)
        val barBottom = appBar.bottom
        // Expanded over both pages, the app bar only moves for a title of another length.
        // Otherwise, it expands or collapses as it does when scrolled: snapped, it left a strip of
        // the page under the outgoing one, between its edge and that page, until the page slid.
        val barStaysExpanded = appBarOffset == 0 && !target.collapsed
        if (barStaysExpanded) {
            appBar.setExpanded(true, false)
            easeBarResize(appBar.height)
        } else {
            moveBarWithPage(entryId, !target.collapsed)
        }
        if (!back) outgoing.forEach { dim(it, container, 0, DIM_ALPHA) }

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            private var frames = 0
            private var held = 0f

            override fun onPreDraw(): Boolean {
                // The page's fragment is tagged with its back stack entry. Its view may be one
                // still on its way out, when going back interrupted its exit: then it is the
                // incoming page as well, not one to hold.
                val incoming = navHost.childFragmentManager.findFragmentByTag(entryId)?.view
                    ?.takeIf { it.parent === container && it.isLaidOut }
                val done = incoming != null || ++frames >= MAX_WAIT_FRAMES
                if (done) {
                    container.viewTreeObserver.removeOnPreDrawListener(this)
                    if (pending === this) pending = null
                    scrollView.overScrollMode = overScrollMode
                    // Its height now allows the scroll
                    if (incoming != null) scrollView.scrollTo(0, target.scrollY)
                    if (back && incoming != null) dim(incoming, container, DIM_ALPHA, 0)
                }
                // Whatever the scroll moved the pages by, the outgoing ones are moved back, frame
                // by frame until the incoming page is there. Not what the app bar's edge moved
                // them by: they go along with it, as they do once this is over.
                val follow = appBar.bottom - barBottom
                val shift = (before - (screenY(container) - scrollView.translationY) + follow) - held
                held += shift
                for (view in outgoing) {
                    if (view !== incoming && shift != 0f) view.translationY += shift
                }
                incoming?.translationY = 0f
                return true
            }
        }
        pending = listener
        container.viewTreeObserver.addOnPreDrawListener(listener)
    }

    /**
     * The app bar changes height for a title of another length (a second line, or one fewer) as
     * the incoming page comes in, which moved its bottom edge, and the pages under it, at once.
     * Grown, it also covered the top of the outgoing page while that faded out.
     *
     * Instead, its edge eases from where it was to where it is now, and the pages go along with
     * it. Grown, the app bar shows as much of itself as the pages leave free, so the new title is
     * in its place from the start and its second line is uncovered as they go down. (Collapsed
     * by what it grew and expanded again, the title shrank and rose, then settled: it seemed to
     * jump.) Shrunk, the pages go up to its edge.
     */
    private fun easeBarResize(barHeight: Int) {
        val behavior = (appBar.layoutParams as? CoordinatorLayout.LayoutParams)?.behavior as? AppBarLayout.Behavior ?: return
        val watch = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val grown = appBar.height - barHeight
                if (grown == 0) return true
                stopEasingBarResize()
                if (behavior.topAndBottomOffset != 0) return true
                val shown = Rect()
                val ease = { y: Float ->
                    scrollView.translationY = y
                    if (grown > 0) {
                        shown.set(0, 0, appBar.width, (appBar.height + y).roundToInt())
                        appBar.clipBounds = shown
                    }
                }
                ease(-grown.toFloat())
                // Timed as the app bar times its own expanding
                pagesEasing = ValueAnimator.ofFloat(-grown.toFloat(), 0f).apply {
                    duration = ((abs(grown).toFloat() / appBar.height + 1) * 150).toLong()
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { ease(it.animatedValue as Float) }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            appBar.clipBounds = null
                        }
                    })
                    start()
                }
                return true
            }
        }
        barWatch = watch
        appBar.viewTreeObserver.addOnPreDrawListener(watch)
        // The title comes with the page, which waits for its content for a moment at most
        appBar.postDelayed({ if (barWatch === watch) stopEasingBarResize() }, BAR_WATCH_MS)
    }

    /**
     * Expands or collapses the app bar for the incoming page as that page comes in, along with its
     * title. Not before: for a page holding its entrance until its list is in (See all), the app
     * bar moved well ahead of it, with the outgoing page's title.
     */
    private fun moveBarWithPage(entryId: String, expanded: Boolean) {
        val since = SystemClock.uptimeMillis()
        lateinit var watch: ViewTreeObserver.OnPreDrawListener
        val move = {
            stopEasingBarResize()
            appBar.setExpanded(expanded, true)
            if (!expanded) recollapseOnResize(appBar.height)
        }
        // The page's fragment is tagged with its back stack entry, and its view is kept fully
        // transparent until it is let in
        watch = ViewTreeObserver.OnPreDrawListener {
            val page = navHost.childFragmentManager.findFragmentByTag(entryId)?.view
            if (page?.parent != null && page.alpha != 0f || SystemClock.uptimeMillis() - since >= PAGE_SHOWN_MAX_MS) move()
            true
        }
        barWatch = watch
        appBar.viewTreeObserver.addOnPreDrawListener(watch)
        appBar.postDelayed({ if (barWatch === watch) move() }, PAGE_SHOWN_MAX_MS)
    }

    /**
     * Collapsing, the app bar is aimed at how far it scrolls with the outgoing page's title. One of
     * another length changes that as the incoming page comes in, and the collapsing went on to the
     * old offset: a line short of the new title, the app bar went up under the status bar, until
     * the next layout of it put it back. Collapsing again from where it is aims it at the new one.
     */
    private fun recollapseOnResize(barHeight: Int) {
        val watch = ViewTreeObserver.OnPreDrawListener {
            if (appBar.height != barHeight) {
                stopEasingBarResize()
                appBar.setExpanded(false, true)
            }
            true
        }
        barWatch = watch
        appBar.viewTreeObserver.addOnPreDrawListener(watch)
        appBar.postDelayed({ if (barWatch === watch) stopEasingBarResize() }, BAR_WATCH_MS)
    }

    private fun stopEasingBarResize() {
        barWatch?.let { appBar.viewTreeObserver.removeOnPreDrawListener(it) }
        barWatch = null
    }

    /**
     * Dims (or brightens) a page under the one sliding over it, along with the slide: the page
     * transitions, view animations, move pages but cannot darken them. Follows the page's own
     * animation, which may start late (a page held for its content) or not at all (animations
     * off), so the page is left as it is without one.
     */
    private fun dim(view: View, container: View, from: Int, to: Int) {
        val scrim = Color.BLACK.toDrawable().apply { alpha = from }
        val since = SystemClock.uptimeMillis()
        var shown = false
        lateinit var finish: () -> Unit
        val listener = ViewTreeObserver.OnPreDrawListener {
            val animation = view.animation
            if (animation == null) {
                if (shown || SystemClock.uptimeMillis() - since > DIM_WAIT_MS) finish()
            } else {
                if (!shown) {
                    view.overlay.add(scrim)
                    shown = true
                }
                scrim.setBounds(0, 0, view.width, view.height)
                val fraction = if (!animation.hasStarted()) 0f else {
                    val played = AnimationUtils.currentAnimationTimeMillis() - animation.startTime - animation.startOffset
                    (played.toFloat() / animation.duration.coerceAtLeast(1)).coerceIn(0f, 1f)
                }
                scrim.alpha = (from + (to - from) * EMPHASIZED.getInterpolation(fraction)).roundToInt()
                if (animation.hasEnded()) finish()
            }
            true
        }
        finish = {
            container.viewTreeObserver.removeOnPreDrawListener(listener)
            view.overlay.remove(scrim)
            dims.remove(finish)
        }
        dims.add(finish)
        container.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun hideListScrollbars(view: View) {
        if (view is RecyclerView) view.isVerticalScrollBarEnabled = false
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) hideListScrollbars(view.getChildAt(i))
        }
    }

    private fun stopNestedScrolls(view: View) {
        if (view is RecyclerView) view.stopScroll()
        if (view is NestedScrollingChild2) {
            view.stopNestedScroll(ViewCompat.TYPE_NON_TOUCH)
            view.stopNestedScroll(ViewCompat.TYPE_TOUCH)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) stopNestedScrolls(view.getChildAt(i))
        }
    }

    private fun screenY(view: View): Int {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return location[1]
    }

    private companion object {
        const val MAX_WAIT_FRAMES = 30
        const val BAR_WATCH_MS = 1000L
        // As long as the title waits for its page (MainSettingsActivity)
        const val PAGE_SHOWN_MAX_MS = 500L
        const val DIM_WAIT_MS = 1000L
        const val DIM_ALPHA = 77 // 30% black

        // The page transitions' own easing (settings_nav_emphasized)
        val EMPHASIZED = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}
