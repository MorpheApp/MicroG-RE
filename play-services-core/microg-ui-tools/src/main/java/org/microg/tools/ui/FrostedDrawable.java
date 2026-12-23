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

import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewTreeObserver;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.graphics.ColorUtils;
import androidx.core.widget.NestedScrollView;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;

/**
 * Background of a view floating over content that scrolls on under it, as Morphe Manager draws
 * its own: the content blurred under a thin tint. Solid where the platform cannot blur (before
 * API 31) or the theme turns it off (blurEffect), so the content never reads through sharp.
 */
public class FrostedDrawable extends Drawable {
    private static final int BLUR_RADIUS_DP = 20;
    static final float TINT_ALPHA = 0.55f;
    private static final int BAND_INK_ALPHA = Math.round(0.06f * 255);
    private static final int BAND_CORNER_DP = 16;
    private static final int RIPPLE_ALPHA = Math.round(0.1f * 255);

    /** Room a page leaves between a header band and its first line, over which the band fades in. */
    public static final int BAND_GAP_DP = 12;

    private final Backdrop backdrop;
    private final Path shape = new Path();
    private final int[] drawnAt = new int[2];
    private final int[] hostAt = new int[2];
    private float density;
    private int page;
    private int fill;
    private int tint;
    private float topRadius;
    private float bottomRadius;
    private boolean blurred;
    private boolean following;
    private Blur blur;
    private int alpha = 255;

    /** What shows through the glass. */
    interface Backdrop {
        /** Draws it where it is on screen, in the coordinates of {@code host}, which is at {@code hostAt}. */
        void draw(View host, int[] hostAt, Canvas canvas);

        /** Whether it changed since it was last drawn. */
        boolean isDirty(View host);
    }

    FrostedDrawable(Backdrop backdrop) {
        this.backdrop = backdrop;
    }

    /** Whether glass is blurred in {@code theme}, which it is unless the theme says otherwise. */
    static boolean isBlurred(Resources.Theme theme) {
        TypedValue value = new TypedValue();
        return !theme.resolveAttribute(R.attr.blurEffect, value, true) || value.data != 0;
    }

    final void setGlass(boolean blurred, float density, @ColorInt int page, @ColorInt int fill, float tintAlpha, float topRadius, float bottomRadius) {
        this.blurred = blurred;
        this.density = density;
        this.page = page;
        this.fill = fill;
        this.tint = ColorUtils.setAlphaComponent(fill, Math.round(tintAlpha * 255));
        this.topRadius = topRadius;
        this.bottomRadius = bottomRadius;
        this.blur = null;
    }

    /**
     * Frosts {@code host} as a button with fully rounded ends over {@code content}, which must be
     * drawn before it and not contain it.
     *
     * @param page color of the page the content is on
     * @param fill opaque color of the host where nothing scrolls under it
     */
    public static void applyPill(@NonNull View host, @NonNull View content, @ColorInt int page, @ColorInt int fill) {
        host.setBackground(over(host, content, page, fill, Float.MAX_VALUE, Float.MAX_VALUE));
    }

    /** Fill of a filled button on glass, as in Morphe Manager: a tint of {@code accent} over the page. */
    @ColorInt
    public static int accentFill(@ColorInt int accent, @ColorInt int page) {
        float alpha = MaterialColors.isColorLight(page) ? 0.25f : 0.3f;
        return ColorUtils.compositeColors(ColorUtils.setAlphaComponent(accent, Math.round(alpha * 255)), page);
    }

    /** Edge of a button filled with {@link #accentFill}. */
    @ColorInt
    public static int accentEdge(@ColorInt int accent, @ColorInt int page) {
        float alpha = MaterialColors.isColorLight(page) ? 0.4f : 0.5f;
        return ColorUtils.setAlphaComponent(accent, Math.round(alpha * 255));
    }

    /** Glass for {@code host} to wear, its corners in pixels and held to half its height. */
    private static FrostedDrawable over(View host, View content, int page, int fill, float topRadius, float bottomRadius) {
        FrostedDrawable drawable = new FrostedDrawable(new ContentBackdrop(content));
        drawable.setGlass(isBlurred(host.getContext().getTheme()), host.getResources().getDisplayMetrics().density,
                page, fill, TINT_ALPHA, topRadius, bottomRadius);
        return drawable;
    }

    /**
     * Frosts {@code host} as the band of a header along the top of the screen: a tone off the page,
     * rounded off below, and hidden until {@link #setBandRoom} finds the content close to it.
     */
    @NonNull
    public static FrostedDrawable applyBand(@NonNull View host, @NonNull View content, @ColorInt int page) {
        int ink = MaterialColors.getColor(host, com.google.android.material.R.attr.colorOnSurface);
        int fill = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(ink, BAND_INK_ALPHA), page);
        float density = host.getResources().getDisplayMetrics().density;
        FrostedDrawable band = over(host, content, page, fill, 0, BAND_CORNER_DP * density);
        band.setAlpha(0);
        host.setBackground(band);
        return band;
    }

    /**
     * Fades the band in as the content comes up to it, so it is whole by the time they meet.
     *
     * @param room pixels left between the band and the first line of the content, negative once under it
     */
    public void setBandRoom(float room) {
        float gap = BAND_GAP_DP * density;
        setAlpha(Math.round(255 * Math.max(0, Math.min(1, 1 - room / gap))));
    }

    /**
     * Frosts the collapsing app bar of a settings page as the band of a header. The page scrolls on
     * out of sight at the edge of the app bar, and shows blurred through it from there.
     */
    public static void applyAppBar(View appBar, NestedScrollView scrollView) {
        FrostedDrawable band = applyBand(appBar, scrollView, MaterialColors.getColor(appBar, R.attr.colorSettingsPage));
        float gap = BAND_GAP_DP * band.density;
        appBar.getViewTreeObserver().addOnScrollChangedListener(() -> band.setBandRoom(gap - scrollView.getScrollY()));
    }

    /**
     * Frosts the floating button of a settings page as a filled button on glass.
     */
    public static void applyFab(ExtendedFloatingActionButton fab, NestedScrollView scrollView) {
        int page = MaterialColors.getColor(fab, R.attr.colorSettingsPage);
        int accent = MaterialColors.getColor(fab, com.google.android.material.R.attr.colorTertiary);
        int ink = MaterialColors.getColor(fab, com.google.android.material.R.attr.colorOnSurface);
        float density = fab.getResources().getDisplayMetrics().density;
        float size = fab.getCollapsedSize();
        float radius = fab.getShapeAppearanceModel().getTopLeftCornerSize().getCornerSize(new RectF(0, 0, size, size));

        Drawable glass = over(fab, scrollView, page, accentFill(accent, page), radius, radius);
        GradientDrawable edge = new GradientDrawable();
        edge.setCornerRadius(radius);
        edge.setStroke(Math.round(density), accentEdge(accent, page));
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(radius);
        mask.setColor(ink);
        // The button's own background, replaced by the glass, also drew its edge and ripple. Not a
        // foreground: the button scrolls its label away as it shrinks, and that would go along.
        fab.setBackground(new RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ink, RIPPLE_ALPHA)),
                new LayerDrawable(new Drawable[]{glass, edge}), mask));
    }

    /** The blur is a copy of the backdrop, so it is drawn again whenever that changes or the host moves over it. */
    private void followBackdrop(View host) {
        following = true;
        ViewTreeObserver.OnScrollChangedListener onScroll = host::invalidate;
        ViewTreeObserver.OnPreDrawListener onPreDraw = () -> {
            host.getLocationOnScreen(hostAt);
            if (hostAt[0] != drawnAt[0] || hostAt[1] != drawnAt[1] || backdrop.isDirty(host)) host.invalidate();
            return true;
        };
        View.OnAttachStateChangeListener onAttach = new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                v.getViewTreeObserver().addOnScrollChangedListener(onScroll);
                v.getViewTreeObserver().addOnPreDrawListener(onPreDraw);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                v.getViewTreeObserver().removeOnScrollChangedListener(onScroll);
                v.getViewTreeObserver().removeOnPreDrawListener(onPreDraw);
            }
        };
        host.addOnAttachStateChangeListener(onAttach);
        if (host.isAttachedToWindow()) onAttach.onViewAttachedToWindow(host);
    }

    @Override
    protected void onBoundsChange(@NonNull Rect bounds) {
        float half = bounds.height() / 2f;
        float top = Math.min(topRadius, half);
        float bottom = Math.min(bottomRadius, half);
        shape.reset();
        shape.addRoundRect(new RectF(bounds), new float[]{top, top, top, top, bottom, bottom, bottom, bottom}, Path.Direction.CW);
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        Rect bounds = getBounds();
        if (alpha == 0 || bounds.isEmpty()) return;
        int save = alpha < 255 ? canvas.saveLayerAlpha(new RectF(bounds), alpha) : canvas.save();
        canvas.clipPath(shape);
        View host = getHost();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurred && host != null && canvas.isHardwareAccelerated()) {
            if (!following) followBackdrop(host);
            if (blur == null) blur = new Blur(BLUR_RADIUS_DP * density);
            host.getLocationOnScreen(drawnAt);
            blur.draw(canvas, bounds, page, host, drawnAt, backdrop);
            canvas.drawColor(tint);
        } else {
            canvas.drawColor(fill);
        }
        canvas.restoreToCount(save);
    }

    /** The view this is the background of, itself or within another drawable (an inset, a ripple). */
    @Nullable
    private View getHost() {
        Drawable.Callback callback = getCallback();
        while (callback instanceof Drawable) callback = ((Drawable) callback).getCallback();
        return callback instanceof View ? (View) callback : null;
    }

    /** The glass lets no light through from under it, so an elevated host casts its shadow. */
    @SuppressWarnings("deprecation") // Outline.setPath only exists from API 30
    @Override
    public void getOutline(@NonNull Outline outline) {
        if (shape.isEmpty()) {
            outline.setEmpty();
        } else if (topRadius == bottomRadius) {
            outline.setRoundRect(getBounds(), Math.min(topRadius, getBounds().height() / 2f));
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            outline.setPath(shape);
        } else if (shape.isConvex()) {
            outline.setConvexPath(shape);
        }
        outline.setAlpha(alpha / 255f);
    }

    @Override
    public void setAlpha(int alpha) {
        if (this.alpha == alpha) return;
        this.alpha = alpha;
        invalidateSelf();
    }

    @Override
    public int getAlpha() {
        return alpha;
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    /** Draws {@code view} where it is on screen, in the coordinates of a view at {@code hostAt}. */
    static void drawInPlace(View view, int[] hostAt, Canvas canvas) {
        int[] viewAt = new int[2];
        view.getLocationOnScreen(viewAt);
        int save = canvas.save();
        // A view asked to draw itself leaves its own scroll to the caller
        canvas.translate(viewAt[0] - hostAt[0] - view.getScrollX(), viewAt[1] - hostAt[1] - view.getScrollY());
        view.draw(canvas);
        canvas.restoreToCount(save);
    }

    /** A view the host floats over. */
    private static final class ContentBackdrop implements Backdrop {
        private final View content;

        ContentBackdrop(View content) {
            this.content = content;
        }

        @Override
        public void draw(View host, int[] hostAt, Canvas canvas) {
            drawInPlace(content, hostAt, canvas);
        }

        @Override
        public boolean isDirty(View host) {
            return content.isDirty();
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private static final class Blur {
        private final RenderNode node = new RenderNode("frosted");

        Blur(float radius) {
            node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
        }

        void draw(Canvas canvas, Rect bounds, int page, View host, int[] hostAt, Backdrop backdrop) {
            node.setPosition(bounds);
            RecordingCanvas recording = node.beginRecording();
            try {
                recording.drawColor(page);
                recording.translate(-bounds.left, -bounds.top);
                backdrop.draw(host, hostAt, recording);
            } finally {
                node.endRecording();
            }
            canvas.drawRenderNode(node);
        }
    }
}
