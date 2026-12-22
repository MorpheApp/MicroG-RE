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

package org.microg.tools.ui;

import android.content.pm.ActivityInfo;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;

/**
 * Frosted background of a menu, dialog, sheet or snackbar. These are made by the platform or the
 * Material library, most in a window of their own, so the theme gives them this as a drawable
 * resource and it finds what is behind it by itself: whatever the app has on screen under it.
 *
 * <p>Over another app there is nothing of ours to blur, and the panel is as solid as without glass.
 * Only for resources of API 31 and later, where the platform can blur.
 */
@Keep
public final class FrostedPanelDrawable extends FrostedDrawable {
    private PanelState state;
    private boolean following;

    /** For the resource inflater. */
    public FrostedPanelDrawable() {
        super(new ScreenBackdrop());
    }

    private FrostedPanelDrawable(PanelState state) {
        this();
        setState(state);
    }

    private void setState(PanelState state) {
        this.state = state;
        setGlass(state.density, state.fill, state.fill, state.tintAlpha, state.topRadius, state.bottomRadius);
    }

    @Override
    public void inflate(@NonNull Resources r, @NonNull XmlPullParser parser, @NonNull AttributeSet attrs,
                        @Nullable Resources.Theme theme) throws XmlPullParserException, IOException {
        super.inflate(r, parser, attrs, theme);
        // Resources are inflated without a theme, which is applied to them after
        TypedArray a = r.obtainAttributes(attrs, R.styleable.FrostedPanelDrawable);
        try {
            PanelState inflated = new PanelState();
            inflated.density = r.getDisplayMetrics().density;
            TypedValue color = a.peekValue(R.styleable.FrostedPanelDrawable_android_color);
            if (color != null && color.type == TypedValue.TYPE_ATTRIBUTE) {
                inflated.fillAttr = color.data;
            } else {
                inflated.fill = a.getColor(R.styleable.FrostedPanelDrawable_android_color, 0);
            }
            inflated.tintAlpha = a.getFloat(R.styleable.FrostedPanelDrawable_frostedTintAlpha, TINT_ALPHA);
            inflated.topRadius = a.getDimension(R.styleable.FrostedPanelDrawable_android_radius, 0);
            inflated.bottomRadius = a.getDimension(R.styleable.FrostedPanelDrawable_frostedBottomRadius, inflated.topRadius);
            inflated.verticalPadding = a.getDimensionPixelSize(R.styleable.FrostedPanelDrawable_android_padding, 0);
            setState(inflated);
        } finally {
            a.recycle();
        }
        if (theme != null) applyTheme(theme);
    }

    @Override
    public boolean canApplyTheme() {
        return state.canApplyTheme();
    }

    @Override
    public void applyTheme(@NonNull Resources.Theme theme) {
        super.applyTheme(theme);
        TypedValue color = new TypedValue();
        if (state.fillAttr == 0 || !theme.resolveAttribute(state.fillAttr, color, true)) return;
        // In the state it has: one this is wrapped in (an inset) makes copies from that
        state.fill = color.resourceId != 0
                ? ResourcesCompat.getColor(theme.getResources(), color.resourceId, theme) : color.data;
        setState(state);
    }

    /** Asked for before a theme is applied, which must not reach the others made from the resource. */
    @NonNull
    @Override
    public Drawable mutate() {
        setState(new PanelState(state));
        return super.mutate();
    }

    @Override
    public ConstantState getConstantState() {
        state.changingConfigurations = getChangingConfigurations();
        return state;
    }

    @Override
    public int getChangingConfigurations() {
        // The colors of the theme are other ones in dark mode
        return super.getChangingConfigurations() | ActivityInfo.CONFIG_UI_MODE;
    }

    @Override
    public boolean getPadding(@NonNull Rect padding) {
        padding.set(0, state.verticalPadding, 0, state.verticalPadding);
        return state.verticalPadding != 0;
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        View host = getHost();
        if (!following && host != null) {
            following = true;
            followBackdrop(host);
        }
        super.draw(canvas);
    }

    /** What the resource says, shared by the drawables made from it. */
    private static final class PanelState extends ConstantState {
        private float density;
        private int fillAttr;
        private int fill;
        private float tintAlpha;
        private float topRadius;
        private float bottomRadius;
        private int verticalPadding;
        private int changingConfigurations;

        PanelState() {
        }

        PanelState(PanelState other) {
            density = other.density;
            fillAttr = other.fillAttr;
            fill = other.fill;
            tintAlpha = other.tintAlpha;
            topRadius = other.topRadius;
            bottomRadius = other.bottomRadius;
            verticalPadding = other.verticalPadding;
        }

        @NonNull
        @Override
        public Drawable newDrawable() {
            return new FrostedPanelDrawable(this);
        }

        @Override
        public boolean canApplyTheme() {
            return fillAttr != 0;
        }

        @Override
        public int getChangingConfigurations() {
            return changingConfigurations;
        }
    }

    /** Everything the app has on screen under the host. */
    private static final class ScreenBackdrop implements Backdrop {
        @Override
        public void draw(View host, int[] hostAt, Canvas canvas) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                View ownWindow = host.getRootView();
                // Listed in the order they were opened. Those of activities left behind are hidden.
                for (View window : WindowInspector.getGlobalWindowViews()) {
                    if (window == ownWindow) break;
                    if (window.isShown()) drawInPlace(window, hostAt, canvas);
                }
            }
            drawEarlier(host, hostAt, canvas);
        }

        /** Draws what the window of {@code view} draws before it: its ancestors and the views they hold under it. */
        private static void drawEarlier(View view, int[] hostAt, Canvas canvas) {
            if (!(view.getParent() instanceof ViewGroup)) return;
            ViewGroup parent = (ViewGroup) view.getParent();
            drawEarlier(parent, hostAt, canvas);
            Drawable background = parent.getBackground();
            if (background != null) {
                int[] parentAt = new int[2];
                parent.getLocationOnScreen(parentAt);
                int save = canvas.save();
                canvas.translate(parentAt[0] - hostAt[0], parentAt[1] - hostAt[1]);
                background.draw(canvas);
                canvas.restoreToCount(save);
            }
            for (int i = 0; i < parent.indexOfChild(view); i++) {
                View sibling = parent.getChildAt(i);
                if (sibling.getVisibility() == View.VISIBLE) drawInPlace(sibling, hostAt, canvas);
            }
        }

        /** The windows under a panel are at rest while it is up, so only its own one can change. */
        @Override
        public boolean isDirty(View host) {
            for (View view = host; view.getParent() instanceof ViewGroup; view = (View) view.getParent()) {
                ViewGroup parent = (ViewGroup) view.getParent();
                for (int i = 0; i < parent.indexOfChild(view); i++) {
                    if (parent.getChildAt(i).isDirty()) return true;
                }
            }
            return false;
        }
    }
}
