/*
 * Copyright (C) 2026 Morphe.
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

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.NestedScrollingChild2
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout

/**
 * Gives every settings page its own scroll position, although they all share one scroll view
 * (the one the collapsing app bar follows).
 *
 * A new page opens at the top with the large title expanded; going back returns a page to
 * where it was left. While the shared scroll view and the app bar move for the incoming page,
 * the outgoing one is held where it is on screen, so it does not jump during its exit animation.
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
    private val overScrollMode = scrollView.overScrollMode

    init {
        appBar.addOnOffsetChangedListener { _, offset -> appBarOffset = offset }
    }

    override fun onDestinationChanged(controller: NavController, destination: NavDestination, arguments: Bundle?) {
        val entryId = controller.currentBackStackEntry?.id ?: return
        if (entryId == currentId) return
        currentId?.let {
            states[it] = PageState(scrollView.scrollY, appBarOffset < -appBar.totalScrollRange / 2)
        }
        currentId = entryId
        // Entries are unique per visit, so a page met again is one returned to by going back
        val target = states.remove(entryId) ?: PageState(0, false)

        val container = navHost.view as? ViewGroup
        pending?.let { container?.viewTreeObserver?.removeOnPreDrawListener(it) }
        pending = null
        // Ends a scroll the outgoing page's lists still run. Their fling would otherwise carry on
        // into the incoming page through the shared scroll view, and a list taken away mid-fling
        // never tells that view it stopped: it would go on taking the list for one scrolling it,
        // and leave every drag after to it, which a page without a list of its own (Self-Check)
        // never takes up. Whatever claim is left is cleared too.
        container?.let { stopNestedScrolls(it) }
        scrollView.onStopNestedScroll(scrollView, ViewCompat.TYPE_TOUCH)
        scrollView.onStopNestedScroll(scrollView, ViewCompat.TYPE_NON_TOUCH)
        // Stops a fling of the shared scroll view itself, for the same reason
        scrollView.fling(0)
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
        appBar.setExpanded(!target.collapsed, false)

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
                }
                // Whatever the scroll and the app bar moved the pages by, the outgoing ones are
                // moved back, frame by frame until the incoming page is there
                val shift = (before - screenY(container)) - held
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
    }
}
