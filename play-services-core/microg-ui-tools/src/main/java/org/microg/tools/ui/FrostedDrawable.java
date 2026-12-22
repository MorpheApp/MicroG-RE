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

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewTreeObserver;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.MaterialColors;

/**
 * Background of a view floating over content that scrolls on under it, as Morphe Manager draws
 * its own: the content blurred under a thin tint. Solid where the platform cannot blur (before
 * API 31), so the content never reads through sharp.
 */
public final class FrostedDrawable extends Drawable {
    private static final int BLUR_RADIUS_DP = 20;
    private static final int TINT_ALPHA = Math.round(0.55f * 255);
    private static final int BAND_INK_ALPHA = Math.round(0.06f * 255);
    private static final int BAND_CORNER_DP = 16;

    /** Room a page leaves between a header band and its first line, over which the band fades in. */
    public static final int BAND_GAP_DP = 12;

    private final float density;
    private final int page;
    private final int fill;
    private final float topRadius;
    private final float bottomRadius;
    private final Path shape = new Path();
    private final Blur blur;
    private int alpha = 255;

    private FrostedDrawable(View host, View content, int page, int fill, float topRadius, float bottomRadius) {
        this.density = host.getResources().getDisplayMetrics().density;
        this.page = page;
        this.fill = fill;
        this.topRadius = topRadius;
        this.bottomRadius = bottomRadius;
        this.blur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new Blur(host, content, BLUR_RADIUS_DP * density) : null;
    }

    /**
     * Frosts {@code host} over {@code content}, which must be drawn before it and not contain it.
     *
     * @param page         color of the page the content is on
     * @param fill         opaque color of the host where nothing scrolls under it
     * @param topRadius    top corners in pixels, held to half the height
     * @param bottomRadius bottom corners in pixels, held to half the height
     */
    @NonNull
    public static FrostedDrawable apply(@NonNull View host, @NonNull View content, @ColorInt int page, @ColorInt int fill,
                                        float topRadius, float bottomRadius) {
        FrostedDrawable drawable = new FrostedDrawable(host, content, page, fill, topRadius, bottomRadius);
        host.setBackground(drawable);
        if (drawable.blur != null) followContent(host, content);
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
        FrostedDrawable band = apply(host, content, page, fill, 0, BAND_CORNER_DP * density);
        band.setAlpha(0);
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

    /** The blur is a copy of the content, so it is drawn again whenever the content is. */
    private static void followContent(View host, View content) {
        ViewTreeObserver.OnScrollChangedListener onScroll = host::invalidate;
        ViewTreeObserver.OnPreDrawListener onPreDraw = () -> {
            if (content.isDirty()) host.invalidate();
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blur != null && canvas.isHardwareAccelerated()) {
            blur.draw(canvas, bounds, page);
            canvas.drawColor(ColorUtils.setAlphaComponent(fill, TINT_ALPHA));
        } else {
            canvas.drawColor(fill);
        }
        canvas.restoreToCount(save);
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

    @RequiresApi(Build.VERSION_CODES.S)
    private static final class Blur {
        private final View host;
        private final View content;
        private final RenderNode node = new RenderNode("frosted");
        private final int[] hostAt = new int[2];
        private final int[] contentAt = new int[2];

        Blur(View host, View content, float radius) {
            this.host = host;
            this.content = content;
            node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
        }

        void draw(Canvas canvas, Rect bounds, int page) {
            host.getLocationInWindow(hostAt);
            content.getLocationInWindow(contentAt);
            node.setPosition(bounds);
            RecordingCanvas recording = node.beginRecording();
            try {
                recording.drawColor(page);
                // A view asked to draw itself leaves its own scroll to the caller
                recording.translate(contentAt[0] - hostAt[0] - bounds.left - content.getScrollX(),
                        contentAt[1] - hostAt[1] - bounds.top - content.getScrollY());
                content.draw(recording);
            } finally {
                node.endRecording();
            }
            canvas.drawRenderNode(node);
        }
    }
}
