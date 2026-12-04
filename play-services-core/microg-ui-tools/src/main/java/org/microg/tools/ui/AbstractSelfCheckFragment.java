/*
 * Copyright (C) 2013-2017 microG Project Team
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

package org.microg.tools.ui;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import androidx.core.text.HtmlCompat;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Animation;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import androidx.fragment.app.Fragment;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.color.MaterialColors;

import org.microg.tools.selfcheck.SelfCheckGroup;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;
import static android.view.View.INVISIBLE;
import static org.microg.tools.selfcheck.SelfCheckGroup.Result.Advisory;
import static org.microg.tools.selfcheck.SelfCheckGroup.Result.Negative;
import static org.microg.tools.selfcheck.SelfCheckGroup.Result.Neutral;
import static org.microg.tools.selfcheck.SelfCheckGroup.Result.Positive;

public abstract class AbstractSelfCheckFragment extends Fragment {
    private ViewGroup root;
    private ImageView statusShape;
    private MaterialCardView statusCard;
    private boolean hasFailures = false;
    private int checkRun = 0;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static final String TAG = "SelfCheck";
    private static final long FADE_IN_MS = 200;
    private static final long SLIDE_WAIT_MAX_MS = 1000;
    // As long as the title and the app bar wait for an incoming page
    private static final long MAX_ENTER_DELAY_MS = 500;
    private long enterHeldUntil = 0;
    private volatile int rowWidth = 0;

    protected ActivityResultLauncher<Intent> resolutionLauncher;
    protected ActivityResultLauncher<String[]> permissionsLauncher;

    public static class ChipInfo {
        public String label;
        public Drawable icon;
        public View.OnClickListener onClick;

        public ChipInfo(String label, Drawable icon, View.OnClickListener onClick) {
            this.label = label;
            this.icon = icon;
            this.onClick = onClick;
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        resolutionLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r -> reset(LayoutInflater.from(getContext())));
        permissionsLauncher = registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> reset(LayoutInflater.from(getContext())));

    }

    public void launchIntent(Intent intent) {
        resolutionLauncher.launch(intent);
    }

    @Nullable
    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View scrollRoot = inflater.inflate(R.layout.self_check, container, false);
        root = scrollRoot.findViewById(R.id.self_check_root);
        statusShape = scrollRoot.findViewById(R.id.self_check_status_shape);
        statusCard = scrollRoot.findViewById(R.id.self_check_status_card);
        // For the rows built in the background, which leave the page itself alone
        root.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                rowWidth = v.getWidth() - v.getPaddingLeft() - v.getPaddingRight());

        // Comes in once its results are on it, as the "See all" pages do with their lists, rather
        // than on an empty card that they then filled. Checked slowly, it comes in on time anyway,
        // and they follow.
        enterHeldUntil = SystemClock.uptimeMillis() + MAX_ENTER_DELAY_MS;
        postponeEnterTransition(MAX_ENTER_DELAY_MS, TimeUnit.MILLISECONDS);
        reset(inflater);
        return scrollRoot;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        // Let go of the views, which results still being checked are then dropped for as well
        root = null;
        statusShape = null;
        statusCard = null;
    }

    protected abstract void prepareSelfCheckList(List<SelfCheckGroup> checks);

    protected void reset(LayoutInflater inflater) {
        if (root == null) return;

        // The checks scan the installed packages, which held the main thread for about a third
        // of a second before the page could slide in. They run in the background instead, a
        // thread per group, and the results are shown together once they are all in.
        final int run = ++checkRun;
        final ViewGroup target = root;
        final Context context = getContext();
        final List<SelfCheckGroup> selfCheckGroupList = new ArrayList<>();
        prepareSelfCheckList(selfCheckGroupList);
        final List<GroupResultCollector> collectors = new ArrayList<>();
        for (int i = 0; i < selfCheckGroupList.size(); i++) {
            collectors.add(new GroupResultCollector());
        }
        new Thread(() -> runChecks(run, target, context, inflater, selfCheckGroupList, collectors), "SelfCheck").start();
    }

    /**
     * Runs the checks, a thread per group, and builds each group's rows as soon as its checks are
     * in: built on the main thread, they held it for about a tenth of a second. The rows are not
     * on screen yet, and a view may be built on any thread until it is (as AsyncLayoutInflater
     * does); the main thread only takes them once they are done. With an inflater of their own,
     * not the page's one the main thread may be using meanwhile: every view in them is named in
     * full, so it needs none of the page's view factories. Should building them here fail, the
     * main thread builds them instead.
     */
    @WorkerThread
    @SuppressLint("WrongThread")
    private void runChecks(int run, ViewGroup target, Context context, LayoutInflater inflater, List<SelfCheckGroup> groups, List<GroupResultCollector> collectors) {
        // Each group reports when its checks are in, so the groups are built in the order they are
        // done: the quick ones while the slowest is still checking, not all of them after it
        BlockingQueue<Integer> checked = new LinkedBlockingQueue<>();
        for (int i = 0; i < groups.size(); i++) {
            int index = i;
            SelfCheckGroup group = groups.get(i);
            GroupResultCollector collector = collectors.get(i);
            new Thread(() -> {
                group.doChecks(context, collector);
                checked.add(index);
            }).start();
        }
        // Placing a row in its group (first, middle, last) starts its card's state animator, and
        // animators need a looper: this thread has one while it builds the rows. Each group's
        // animators are ended as it is built, and the looper is quit after, leaving nothing behind.
        Looper.prepare();
        LayoutInflater rowInflater = new RowInflater(context);
        View[] groupViews = new View[groups.size()];
        boolean failed = false;
        try {
            for (int n = 0; n < groups.size(); n++) {
                int i;
                try {
                    i = checked.take();
                } catch (InterruptedException e) {
                    failed = true;
                    break;
                }
                if (failed) continue;
                try {
                    groupViews[i] = buildGroup(rowInflater, context, target, groups.get(i), collectors.get(i), rowWidth);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Building the results in the background failed", e);
                    failed = true;
                }
            }
        } finally {
            Looper looper = Looper.myLooper();
            if (looper != null) looper.quit();
        }
        List<View> built = failed ? null : Arrays.asList(groupViews);
        long since = SystemClock.uptimeMillis();
        mainHandler.post(() -> showResultsWhenFit(run, target, inflater, groups, collectors, built, since));
    }

    private View buildGroup(LayoutInflater rowInflater, Context context, ViewGroup parent, SelfCheckGroup group, GroupResultCollector collector, int width) {
        View groupView = rowInflater.inflate(R.layout.self_check_group, parent, false);
        ((TextView) groupView.findViewById(android.R.id.title)).setText(group.getGroupName(context));

        collector.viewGroup = groupView.findViewById(R.id.group_content);
        collector.rowInflater = rowInflater;
        for (Runnable entry : collector.entries) {
            entry.run();
        }
        // The rows start out as they are, not animating to it
        groupView.jumpDrawablesToCurrentState();
        // Measured and laid out at the page's width too, as the page will (scrolling): the main
        // thread's layout then finds it done, where measuring it alone kept it marked for a new one
        if (width > 0) {
            groupView.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            groupView.layout(0, 0, groupView.getMeasuredWidth(), groupView.getMeasuredHeight());
        }
        return groupView;
    }

    /**
     * Before the page comes in, its results are shown at once and let it in. Once it has come in
     * without them, they wait for its slide to end (or not to start: animations off): adding them
     * lays them out, which stopped the page short of its place for a moment.
     */
    private void showResultsWhenFit(int run, ViewGroup target, LayoutInflater inflater, List<SelfCheckGroup> groups, List<GroupResultCollector> collectors, List<View> groupViews, long since) {
        if (SystemClock.uptimeMillis() < enterHeldUntil) {
            showResults(run, target, inflater, groups, collectors, groupViews, false);
            target.post(this::startPostponedEnterTransition);
            return;
        }
        View page = getView();
        Animation slide = page != null ? page.getAnimation() : null;
        if (slide != null && !slide.hasEnded() && SystemClock.uptimeMillis() - since < SLIDE_WAIT_MAX_MS) {
            page.postOnAnimation(() -> showResultsWhenFit(run, target, inflater, groups, collectors, groupViews, since));
            return;
        }
        showResults(run, target, inflater, groups, collectors, groupViews, true);
    }

    private void showResults(int run, ViewGroup target, LayoutInflater inflater, List<SelfCheckGroup> groups, List<GroupResultCollector> collectors, List<View> groupViews, boolean mayFade) {
        // Dropped when a newer check started, or the page is gone
        if (run != checkRun || target != root || getContext() == null) return;
        // The first results to come after the page fade in over the neutral, empty card it came in with
        boolean fadeIn = mayFade && statusShape != null && statusShape.getDrawable() == null;

        hasFailures = false;
        for (GroupResultCollector collector : collectors) {
            hasFailures |= collector.failures;
        }
        if (groupViews == null) {
            groupViews = new ArrayList<>();
            for (int i = 0; i < groups.size(); i++) {
                groupViews.add(buildGroup(inflater, getContext(), root, groups.get(i), collectors.get(i), 0));
            }
        }
        root.removeAllViews();
        for (View groupView : groupViews) {
            root.addView(groupView);
        }
        updateStatusHeader(fadeIn);
        if (fadeIn) {
            root.setAlpha(0f);
            root.animate().alpha(1f).setDuration(FADE_IN_MS);
        }
    }

    private void updateStatusHeader(boolean fadeIn) {
        if (statusShape == null || statusCard == null) return;

        statusShape.setImageResource(hasFailures ? R.drawable.ic_negative : R.drawable.ic_positive);

        int cardColorAttr = hasFailures ? R.attr.colorErrorContainer : R.attr.colorPrimaryContainer;

        int cardColor = MaterialColors.getColor(statusCard, cardColorAttr);
        if (fadeIn) {
            ValueAnimator color = ValueAnimator.ofArgb(statusCard.getCardBackgroundColor().getDefaultColor(), cardColor);
            color.addUpdateListener(animation -> statusCard.setCardBackgroundColor((int) animation.getAnimatedValue()));
            color.setDuration(FADE_IN_MS).start();
            statusShape.setAlpha(0f);
            statusShape.animate().alpha(1f).setDuration(FADE_IN_MS);
        } else {
            statusCard.setCardBackgroundColor(cardColor);
        }
    }

    /** A plain inflater, without the view factories of the page's own. */
    private static class RowInflater extends LayoutInflater {
        RowInflater(Context context) {
            super(context);
        }

        @Override
        public LayoutInflater cloneInContext(Context newContext) {
            return new RowInflater(newContext);
        }
    }

    // Filled in the background, where its rows are then built
    private class GroupResultCollector implements SelfCheckGroup.ResultCollector {
        private ViewGroup viewGroup;
        private LayoutInflater rowInflater;
        private final List<Runnable> entries = new ArrayList<>();
        private boolean failures = false;

        @Override
        public void addResult(String name, SelfCheckGroup.Result result, String resolution) {
            addResult(name, result, resolution, true, null, null);
        }

        @Override
        public void addResult(String name, SelfCheckGroup.Result result, String resolution, SelfCheckGroup.CheckResolver resolver) {
            addResult(name, result, resolution, true, null, resolver);
        }

        @Override
        public void addResult(String name, SelfCheckGroup.Result result, String resolution, boolean showIcon, List<ChipInfo> chips, SelfCheckGroup.CheckResolver resolver) {
            if (getActivity() == null || getContext() == null) return;

            if (result == Negative && showIcon) {
                failures = true;
            }

            entries.add(() -> {
                View entry = rowInflater.inflate(R.layout.self_check_entry, viewGroup, false);

                TextView nameView = entry.findViewById(R.id.self_check_name);
                TextView resView = entry.findViewById(R.id.self_check_resolution);
                ImageView resultIcon = entry.findViewById(R.id.self_check_result_icon);
                ChipGroup chipGroup = entry.findViewById(R.id.self_check_chip_group);

                nameView.setText(name);

                if (showIcon) {
                    resultIcon.setVisibility(VISIBLE);
                    if (result == Positive) {
                        resultIcon.setImageResource(R.drawable.ic_positive);
                    } else if (result == Negative || result == Advisory) {
                        resultIcon.setImageResource(R.drawable.ic_negative);
                    } else if (result == Neutral) {
                        resultIcon.setImageResource(R.drawable.ic_neutral);
                    } else {
                        resultIcon.setVisibility(INVISIBLE);
                    }
                } else {
                    resultIcon.setVisibility(GONE);
                }

                // Hide the resolution text when there's nothing to resolve (e.g. Neutral check
                // with no work profile on the device) so the row doesn't claim "touch here"
                // while being non-clickable.
                if (result == Positive || (result == Neutral && resolver == null)) {
                    resView.setVisibility(GONE);
                } else {
                    resView.setVisibility(VISIBLE);
                    resView.setText(HtmlCompat.fromHtml(resolution, HtmlCompat.FROM_HTML_MODE_COMPACT));
                    if (resolver != null) {
                        entry.setClickable(true);
                        entry.setOnClickListener(v -> resolver.tryResolve(AbstractSelfCheckFragment.this));
                    }
                }

                if (chips != null && !chips.isEmpty()) {
                    chipGroup.setVisibility(VISIBLE);
                    chipGroup.removeAllViews();
                    for (ChipInfo info : chips) {
                        Chip chip = (Chip) rowInflater.inflate(R.layout.self_check_chip, chipGroup, false);
                        chip.setText(info.label);
                        if (info.icon != null) {
                            chip.setChipIcon(info.icon);
                            chip.setChipIconVisible(true);
                        }
                        if (info.onClick != null) {
                            chip.setOnClickListener(info.onClick);
                        }
                        chipGroup.addView(chip);
                    }
                }

                viewGroup.addView(entry);
                updateSegmentedStyle();
            });
        }

        private void updateSegmentedStyle() {
            for (int i = 0; i < viewGroup.getChildCount(); i++) {
                View child = viewGroup.getChildAt(i);
                if (child instanceof com.google.android.material.listitem.ListItemLayout) {
                    ((com.google.android.material.listitem.ListItemLayout) child).updateAppearance(i, viewGroup.getChildCount());
                }
            }
        }
    }
}