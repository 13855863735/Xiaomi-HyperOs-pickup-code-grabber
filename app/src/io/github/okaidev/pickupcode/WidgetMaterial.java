package io.github.okaidev.pickupcode;

import android.appwidget.AppWidgetManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 玻璃仅渲染透明底色和边缘高光，真实桌面由宿主实时透出。
 * 高斯模糊模式单独使用校准快照，不具备实时模糊或光学折射能力。
 */
final class WidgetMaterial {

    /** 渲染成组件像素尺寸的几分之一（折射带要有一定像素才细腻） */
    private static final float SCALE = 1f / 2f;

    private static final LinkedHashMap<String, Bitmap> CACHE =
            new LinkedHashMap<>(4, 0.75f, true);

    private WidgetMaterial() { }

    /** 采样图：没有抓到过就返回 null（玻璃会退回合成渐变） */
    static Bitmap backdrop(Context ctx) {
        if (WidgetPrefs.material(ctx) != WidgetPrefs.MATERIAL_BLUR) return null;
        try {
            return WidgetBackdrop.load(ctx);
        } catch (Throwable t) {
            return null;
        }
    }

    static Bitmap renderForWidget(Context ctx, int widgetId, Bitmap backdrop) {
        int wDp = 0;
        int hDp = 0;
        try {
            Bundle opt = AppWidgetManager.getInstance(ctx).getAppWidgetOptions(widgetId);
            if (opt != null) {
                wDp = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
                hDp = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
            }
        } catch (Throwable ignored) { }
        if (wDp <= 0) wDp = 320;
        if (hDp <= 0) hDp = 110;
        float density = ctx.getResources().getDisplayMetrics().density;
        int w = Math.max(8, Math.round(wDp * density * SCALE));
        int h = Math.max(8, Math.round(hDp * density * SCALE));
        return render(ctx, w, h, 20f * density * SCALE, backdrop);
    }

    static Bitmap render(Context ctx, int w, int h, float corner, Bitmap backdrop) {
        int mode = WidgetPrefs.material(ctx);
        // 玻璃只绘制透明叠层，不能把桌面快照烘焙进背景。
        if (mode != WidgetPrefs.MATERIAL_BLUR) backdrop = null;
        int color = PickupWidgetProvider.glassTintColor(ctx);
        int opacity = WidgetPrefs.glassOpacity(ctx);
        int mask = WidgetPrefs.glassMask(ctx);
        int refract = WidgetPrefs.glassRefract(ctx);
        int blurPct = WidgetPrefs.glassBlur(ctx);

        String key = w + "x" + h + "/" + corner + "/" + mode + "/" + color
                + "/" + opacity + "/" + mask + "/" + refract + "/" + blurPct
                + "/" + (backdrop == null ? 0 : backdrop.getGenerationId());
        Bitmap hit = CACHE.get(key);
        if (hit != null && !hit.isRecycled()) return hit;

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        RectF rect = new RectF(0, 0, w, h);
        float r = Math.max(1f, corner);
        Path clip = new Path();
        clip.addRoundRect(rect, r, r, Path.Direction.CW);
        c.clipPath(clip);

        // 1. 背景采样（可选）
        if (backdrop != null) {
            Bitmap sampled = sample(ctx, backdrop, w, h, mode, blurPct);
            if (sampled != null) {
                c.drawBitmap(sampled, null, rect, new Paint(Paint.FILTER_BITMAP_FLAG));
            }
        } else if (mode == WidgetPrefs.MATERIAL_GLASS) {
            drawSynthGradient(c, rect);
        }

        // 2. 底色（材质颜色 + 不透明度）
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int alpha = Math.round(Math.max(0, Math.min(100, opacity)) / 100f * 255f);
        p.setColor((alpha << 24) | (color & 0xFFFFFF));
        c.drawRect(rect, p);

        // 3. 遮罩：四周压暗，中心透光
        if (mask > 0) {
            int ma = Math.round(mask / 100f * 90f);
            Paint m = new Paint(Paint.ANTI_ALIAS_FLAG);
            m.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(w, h) * 0.72f,
                    new int[]{0x00000000, ma << 24}, new float[]{0.45f, 1f},
                    Shader.TileMode.CLAMP));
            c.drawRect(rect, m);
        }

        // 4. 边缘折射亮带：贴边越亮，向内淡出
        if (mode == WidgetPrefs.MATERIAL_GLASS && refract > 0) {
            float band = Math.max(1.5f, Math.min(w, h) * 0.055f) * (refract / 100f) * 2f;
            int ba = Math.round(80f + 110f * (refract / 100f));
            Paint b = new Paint(Paint.ANTI_ALIAS_FLAG);
            b.setStyle(Paint.Style.STROKE);
            b.setStrokeWidth(band);
            b.setShader(new LinearGradient(0, 0, w, h,
                    new int[]{(ba << 24) | 0xFFFFFF, (ba / 4) << 24, 0x00FFFFFF},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            float half = band / 2f;
            c.drawRoundRect(new RectF(half, half, w - half, h - half), r, r, b);

            Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(Math.max(1f, band * 0.14f));
            edge.setColor(0x59FFFFFF);
            c.drawRoundRect(rect, r, r, edge);
        }

        // 5. 顶部高光：上亮下暗
        Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
        gloss.setShader(new LinearGradient(0, 0, 0, h,
                new int[]{0x33FFFFFF, 0x0AFFFFFF, 0x00000000, 0x1A000000},
                new float[]{0f, 0.18f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(rect, gloss);

        CACHE.put(key, bmp);
        while (CACHE.size() > 3) {
            Iterator<Map.Entry<String, Bitmap>> it = CACHE.entrySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        return bmp;
    }

    /** 采样图 → 目标尺寸；玻璃做轻模糊 + 边缘折射，高斯模糊只做模糊 */
    private static Bitmap sample(Context ctx, Bitmap src, int w, int h, int mode, int blurPct) {
        try {
            Bitmap scaled = centerCrop(src, w, h);
            if (mode == WidgetPrefs.MATERIAL_BLUR) {
                float radius = Math.min(w, h) * 0.005f * blurPct;
                return blur(scaled, radius);
            }
            // 玻璃：轻模糊打底，再把边缘挤一遍，形成「透镜边」
            Bitmap base = blur(scaled, Math.max(1.5f, Math.min(w, h) * 0.006f));
            int refract = WidgetPrefs.glassRefract(ctx);
            if (refract <= 0) return base;
            float band = Math.min(w, h) * 0.10f * (0.4f + 0.6f * refract / 100f);
            float shift = Math.min(w, h) * 0.035f * (refract / 100f);
            return refractEdge(base, band, shift);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap centerCrop(Bitmap src, int w, int h) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        float sw = src.getWidth();
        float sh = src.getHeight();
        float scale = Math.max(w / sw, h / sh);
        float dw = sw * scale;
        float dh = sh * scale;
        float left = (w - dw) / 2f;
        float top = (h - dh) / 2f;
        c.drawBitmap(src, new android.graphics.Rect(0, 0, src.getWidth(), src.getHeight()),
                new RectF(left, top, left + dw, top + dh), new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    /**
     * 便宜的模糊：缩到 1/n 再用双线性放大回去，得到近似高斯。
     * 小组件尺寸只有几百像素，这样做的观感和真高斯几乎没差别，但快一个量级。
     */
    static Bitmap blur(Bitmap src, float radiusPx) {
        if (radiusPx < 0.6f) return src;
        int factor = Math.max(2, Math.round(radiusPx / 1.6f));
        int w = src.getWidth();
        int h = src.getHeight();
        int sw = Math.max(1, w / factor);
        int sh = Math.max(1, h / factor);
        Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
        Bitmap out = Bitmap.createScaledBitmap(small, w, h, true);
        if (small != out && small != src) small.recycle();
        return out;
    }

    /**
     * 边缘折射：越靠近边缘，采样点越往边缘方向偏 —— 画面在边上被「压」进去，
     * 就是厚玻璃边缘那种聚光、拉长的观感。只处理边缘一条带，成本很低。
     */
    private static Bitmap refractEdge(Bitmap src, float band, float maxShift) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (band <= 0 || maxShift <= 0.2f) return src;
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        int[] out = px.clone();
        float cx = w / 2f;
        float cy = h / 2f;
        for (int y = 0; y < h; y++) {
            float dy = Math.min(y, h - 1 - y);
            for (int x = 0; x < w; x++) {
                float dx = Math.min(x, w - 1 - x);
                float d = Math.min(dx, dy);
                if (d >= band) continue;
                float t = 1f - d / band;                       // 0=带内缘，1=最外圈
                float s = maxShift * (1f - (float) Math.sqrt(Math.max(0f, 1f - t * t)));
                int sx = x;
                int sy = y;
                if (dx < dy) {
                    sx = clampInt(Math.round(x + (x < cx ? s : -s)), 0, w - 1);
                } else {
                    sy = clampInt(Math.round(y + (y < cy ? s : -s)), 0, h - 1);
                }
                out[y * w + x] = px[sy * w + sx];
            }
        }
        Bitmap res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        res.setPixels(out, 0, w, 0, 0, w, h);
        return res;
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 没有背景采样时的兜底：一层合成渐变，至少不是一块死板 */
    private static void drawSynthGradient(Canvas c, RectF rect) {
        Paint g = new Paint(Paint.ANTI_ALIAS_FLAG);
        g.setShader(new LinearGradient(0, 0, rect.width(), rect.height(),
                new int[]{0x33FFFFFF, 0x11FFFFFF, 0x22000000},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(rect, g);
    }
}
