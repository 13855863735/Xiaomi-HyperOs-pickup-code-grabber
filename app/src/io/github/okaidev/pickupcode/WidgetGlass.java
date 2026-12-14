package io.github.okaidev.pickupcode;

import android.appwidget.AppWidgetManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 桌面小组件的「玻璃材质」（v4.3）。
 *
 * <p><b>为什么要把模糊画成图</b>：AppWidget 的 RemoteViews 里没有任何
 * 「模糊背后内容」的能力——没有 RenderEffect、没有 backdrop blur，
 * 连给 View 设实时模糊的接口都没有。唯一能做的，是把「组件背后那块壁纸」
 * 先模糊好，做成一张 Bitmap，通过 {@code setImageViewBitmap} 铺成最底下一层。
 * 背景图来自 {@link WidgetBackdrop}（本来就为预览截了那块壁纸），
 * 所以不用额外的权限、也不用再截一次屏。
 *
 * <p><b>「高速模糊」怎么实现</b>：没有 RenderScript、也不想为一个模糊去引入
 * 依赖库，这里用最省的做法——连续折半降采样再双线性放大。
 * 每次折半本身就是一次 2×2 的滤波，折 3~4 次就非常接近高斯，
 * 而计算量只有原图面积的几分之一，在组件刷新的那条路径上完全跑得动。
 * 折半次数就是设置页里的「模糊度」四档。
 *
 * <p><b>玻璃质感</b>：光靠模糊只是一块毛玻璃，缺的是「折射」。
 * 这里在模糊层上再叠：饱和度（让壁纸颜色透出来更鲜）、
 * 顶部斜向掠射光、左上聚光点、底边内阴影、一圈外描边和顶部亮线、
 * 最后按 20dp 圆角裁掉四角。浓度跟用户选的「透明度」档位联动：
 * 实底几乎不透明，全透只剩高光和描边。
 */
public final class WidgetGlass {

    private static final String TAG = "PICKUPDEBUG";

    /** 折半次数：0→2×、1→4×、2→8×、3→16× 的降采样。 */
    private static final int[] HALVINGS = {1, 2, 3, 4};

    /** 组件卡片的圆角（dp），与 widget_bg_* drawable 保持一致。 */
    public static final float CORNER_DP = 20f;

    /**
     * 缓存最近几张渲染结果。
     *
     * <p>桌面每次刷新（点勾、复制、重新载入）都会走一遍 build()，
     * 如果每次都重新解码背景图 + 重新模糊，会明显拖慢刷新。
     * 键里带上尺寸、模糊度、深浅、透明度、背景图版本，任何一项变了才重画。
     *
     * <p>只留 3 张：多组件尺寸不同时够用，又不会把内存撑大。
     * 淘汰时**不 recycle**——同一张 Bitmap 可能还被桌面进程的 RemoteViews 引用着。
     */
    private static final LinkedHashMap<String, Bitmap> CACHE =
            new LinkedHashMap<>(4, 0.75f, true);
    private static final int CACHE_MAX = 3;

    /** 解码出来的壁纸快照（省掉每次刷新都解一次 PNG） */
    private static Bitmap srcCache;
    private static long srcStamp = Long.MIN_VALUE;

    private WidgetGlass() { }

    /**
     * 给组件用：按组件的实际尺寸渲染一张玻璃背景。
     *
     * <p>分辨率只取组件像素尺寸的一半（上限 720）：反正整张图都是模糊的，
     * 送进桌面进程的图越小，跨进程传输和内存都越省，肉眼也看不出差别。
     *
     * @return 永远非 null（没有壁纸快照时退回合成玻璃渐变）
     */
    public static synchronized Bitmap renderForWidget(Context ctx, int widgetId) {
        int wDp = 0;
        int hDp = 0;
        try {
            Bundle opt = AppWidgetManager.getInstance(ctx).getAppWidgetOptions(widgetId);
            if (opt != null) {
                wDp = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
                hDp = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
            }
        } catch (Throwable t) {
            Log.w(TAG, "glass: widget options failed: " + t);
        }
        if (wDp <= 0) wDp = 320;
        if (hDp <= 0) hDp = 110;

        float density = ctx.getResources().getDisplayMetrics().density;
        int realW = Math.max(2, Math.round(wDp * density));
        int realH = Math.max(2, Math.round(hDp * density));
        int outW = Math.max(120, Math.min(720, realW / 2));
        float k = outW / (float) realW;
        int outH = Math.max(60, Math.round(realH * k));
        float corner = CORNER_DP * density * k;

        boolean light = PickupWidgetProvider.isLightTheme(ctx);
        int level = WidgetPrefs.glassBlurIndex(ctx);
        int pct = WidgetPrefs.alphaPct(ctx);
        Bitmap src = backdrop(ctx);
        String key = outW + "x" + outH + "/" + level + "/" + (light ? 1 : 0)
                + "/" + pct + "/" + srcStamp;

        Bitmap hit = CACHE.get(key);
        if (hit != null && !hit.isRecycled()) return hit;

        Bitmap made = render(ctx, src, outW, outH, corner);
        CACHE.put(key, made);
        while (CACHE.size() > CACHE_MAX) {
            Iterator<Map.Entry<String, Bitmap>> it = CACHE.entrySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        return made;
    }

    /**
     * 渲染一张玻璃图。
     *
     * @param src      背后那块壁纸；为 null 时画合成玻璃渐变
     * @param w,h      输出像素尺寸
     * @param cornerPx 圆角像素（按输出尺寸等比换算后的 20dp）
     */
    public static Bitmap render(Context ctx, Bitmap src, int w, int h, float cornerPx) {
        final int W = Math.max(4, w);
        final int H = Math.max(4, h);
        boolean light = PickupWidgetProvider.isLightTheme(ctx);
        int pct = WidgetPrefs.alphaPct(ctx);
        int level = WidgetPrefs.glassBlurIndex(ctx);

        Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        float r = Math.max(0f, Math.min(Math.min(W, H) / 2f, cornerPx));

        // 四角之外必须透明：组件是圆角卡片，直接铺一张方图会把桌面的圆角盖掉
        RectF full = new RectF(0, 0, W, H);
        Path clip = new Path();
        clip.addRoundRect(full, r, r, Path.Direction.CW);
        c.save();
        c.clipPath(clip);

        // 1) 底层：模糊后的壁纸（或合成渐变）
        if (src != null && !src.isRecycled()) {
            Bitmap blurred = blur(src, W, H, HALVINGS[level]);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            // 提高饱和度：壁纸透过玻璃后颜色要更「活」，这是液态玻璃的一半观感
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(1.55f);
            p.setColorFilter(new ColorMatrixColorFilter(cm));
            c.drawBitmap(blurred, 0, 0, p);
            blurred.recycle();
        } else {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setShader(new LinearGradient(0, 0, W, H,
                    light ? new int[]{0xEAF5F8FC, 0xD8E2EBF5, 0xC8D3DEEC}
                            : new int[]{0xE82A3038, 0xD81D242E, 0xC8141922},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(full, p);
        }

        // 2) 玻璃底色：浓度跟着「透明度」档位走（实底 92 → 几乎不透，全透 0 → 只剩质感）
        float t = Math.max(0f, Math.min(1f, pct / 92f));
        int tone = light ? 0xFFFFFF : 0x101419;
        int baseAlpha = Math.round((light ? 0x66 : 0x78) * t);
        Paint base = new Paint(Paint.ANTI_ALIAS_FLAG);
        base.setColor((baseAlpha << 24) | (tone & 0xFFFFFF));
        c.drawRect(full, base);

        // 3) 顶部斜向掠射光：苹果那块玻璃最显眼的一道高光
        Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
        gloss.setShader(new LinearGradient(0, 0, W * 0.55f, H * 0.9f,
                new int[]{0x4DFFFFFF, 0x1FFFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.38f, 0.72f}, Shader.TileMode.CLAMP));
        c.drawRect(full, gloss);

        // 4) 左上聚光点：折射的「亮点」
        Paint spot = new Paint(Paint.ANTI_ALIAS_FLAG);
        spot.setShader(new RadialGradient(W * 0.26f, H * 0.10f,
                Math.max(W, H) * 0.62f, 0x33FFFFFF, 0x00FFFFFF,
                Shader.TileMode.CLAMP));
        c.drawRect(full, spot);

        // 5) 底边内阴影：让玻璃看起来有厚度，不是一张贴纸
        Paint under = new Paint(Paint.ANTI_ALIAS_FLAG);
        under.setShader(new LinearGradient(0, H * 0.62f, 0, H,
                0x00000000, light ? 0x1F000000 : 0x4D000000, Shader.TileMode.CLAMP));
        c.drawRect(full, under);

        // 6) 外描边：一圈上亮下暗的细边，勾出玻璃的边界
        float stroke = Math.max(1f, Math.min(W, H) * 0.006f);
        RectF inset = new RectF(stroke / 2f, stroke / 2f, W - stroke / 2f, H - stroke / 2f);
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(stroke);
        rim.setShader(new LinearGradient(0, 0, 0, H,
                0x99FFFFFF, 0x1FFFFFFF, Shader.TileMode.CLAMP));
        c.drawRoundRect(inset, r, r, rim);

        // 7) 顶部一条更亮的折射线（左侧更亮，右侧收掉）
        Paint topline = new Paint(Paint.ANTI_ALIAS_FLAG);
        topline.setShader(new LinearGradient(0, 0, W, 0,
                0x00FFFFFF, 0xAAFFFFFF, Shader.TileMode.CLAMP));
        c.drawRect(inset.left + r * 0.5f, inset.top,
                inset.right - r * 0.5f, inset.top + stroke * 1.8f, topline);

        c.restore();
        return out;
    }

    /**
     * 折半降采样再放大 = 便宜的高斯近似。
     *
     * <p>直接 {@code createScaledBitmap(src, w/factor, h/factor)} 再放大，只有一次
     * 2×2 采样，细密纹理会有锯齿；多折几次，每次都是一次 2×2 平均，
     * 叠加起来就是一条很接近高斯的核。
     */
    private static Bitmap blur(Bitmap src, int w, int h, int halvings) {
        Bitmap cur = src;
        boolean owned = false;
        for (int i = 0; i < halvings; i++) {
            int nw = Math.max(1, cur.getWidth() / 2);
            int nh = Math.max(1, cur.getHeight() / 2);
            Bitmap next = Bitmap.createScaledBitmap(cur, nw, nh, true);
            if (owned && next != cur) cur.recycle();
            cur = next;
            owned = true;
        }
        Bitmap out = Bitmap.createScaledBitmap(cur, w, h, true);
        if (owned && out != cur) cur.recycle();
        return out;
    }

    /** 读壁纸快照；按文件时间戳缓存，换壁纸/重新抓图后会重新解码 */
    private static Bitmap backdrop(Context ctx) {
        try {
            File f = WidgetBackdrop.file(ctx);
            long stamp = (f.exists() && f.length() > 1024)
                    ? (f.lastModified() * 31L + f.length()) : 0L;
            if (srcCache != null && stamp == srcStamp) return srcCache;
            if (srcCache != null) {
                srcCache.recycle();
                srcCache = null;
            }
            if (stamp != 0L) srcCache = BitmapFactory.decodeFile(f.getAbsolutePath());
            srcStamp = stamp;
            return srcCache;
        } catch (Throwable t) {
            return null;
        }
    }
}
