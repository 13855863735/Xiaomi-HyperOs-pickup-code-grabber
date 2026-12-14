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
import android.graphics.SweepGradient;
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
 * <p><b>玻璃质感（v4.3.1）</b>：光靠模糊只是一块毛玻璃，缺的是「折射」。
 * 这版按 LiquidTab / AndroidLiquidGlass 的材质做法补上了三件事：
 * <ol>
 *   <li><b>边缘折射</b>：用圆角矩形 SDF 把靠近边界的像素朝内弯折
 *       （24dp 折射带、最大 24dp 位移，按圆弧映射衰减），
 *       边缘于是像一块厚玻璃把背后的画面「收」进去；</li>
 *   <li><b>色散</b>：折射带里红/蓝通道各偏一点，斜对角边上出现很淡的彩边；</li>
 *   <li><b>双光描边</b>：12% 白打底 + 两个方向的灯，沿边缘扫出明暗。</li>
 * </ol>
 * 再叠饱和度、掠射光、聚光点、底边内阴影，最后按 20dp 圆角裁掉四角。
 * 底色浓度跟用户选的「透明度」档位联动：实底几乎不透明，全透只剩质感。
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
     * <p>渲染顺序（v4.3.1，按 LiquidTab / AndroidLiquidGlass 的材质思路重排）：
     * <ol>
     *   <li>模糊 + 提饱和，得到「活」的壁纸；</li>
     *   <li><b>边缘折射 + 色散</b>：沿圆角矩形的边缘把像素朝内位移，
     *       越靠近边越强，并让红/蓝通道错开一点（透镜色散）；</li>
     *   <li>Canvas 叠加：底色、掠射光、聚光点、底边内阴影、双光描边。</li>
     * </ol>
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
        float r = Math.max(0f, Math.min(Math.min(W, H) / 2f, cornerPx));
        // 输出图里 1dp 是几像素：圆角固定 20dp，用它的比例反推最省参数
        float pxPerDp = cornerPx > 0f ? cornerPx / CORNER_DP : 1f;

        // 1) 模糊 + 提饱和
        Bitmap base;
        if (src != null && !src.isRecycled()) {
            Bitmap blurred = blur(src, W, H, HALVINGS[level]);
            base = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(base);
            Paint bp = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(1.5f);
            bp.setColorFilter(new ColorMatrixColorFilter(cm));
            bc.drawBitmap(blurred, 0, 0, bp);
            if (blurred != src) blurred.recycle();
        } else {
            base = synthetic(W, H, light);
        }

        // 2) 边缘折射 + 色散：这一步是「液态玻璃」和普通毛玻璃的分界线
        Bitmap lensed = refract(base, W, H, r, 24f * pxPerDp, -24f * pxPerDp, 0.42f);
        base.recycle();

        // 3) 材质叠加
        Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        RectF full = new RectF(0, 0, W, H);
        Path clip = new Path();
        clip.addRoundRect(full, r, r, Path.Direction.CW);
        c.save();
        c.clipPath(clip);
        c.drawBitmap(lensed, 0, 0, null);
        lensed.recycle();

        // 玻璃底色：浓度跟着「透明度」档位走（实底 92 → 几乎不透，全透 0 → 只剩质感）
        float t = Math.max(0f, Math.min(1f, pct / 92f));
        int tone = light ? 0xFFFFFF : 0x0E1218;
        Paint baseFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        baseFill.setColor((Math.round(0x66 * t) << 24) | (tone & 0xFFFFFF));
        c.drawRect(full, baseFill);

        // 顶部斜向掠射光
        Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
        gloss.setShader(new LinearGradient(0, 0, W * 0.55f, H * 0.9f,
                new int[]{0x44FFFFFF, 0x1AFFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.38f, 0.72f}, Shader.TileMode.CLAMP));
        c.drawRect(full, gloss);

        // 左上聚光点
        Paint spot = new Paint(Paint.ANTI_ALIAS_FLAG);
        spot.setShader(new RadialGradient(W * 0.26f, H * 0.10f,
                Math.max(W, H) * 0.62f, 0x2EFFFFFF, 0x00FFFFFF,
                Shader.TileMode.CLAMP));
        c.drawRect(full, spot);

        // 底边内阴影：让玻璃看起来有厚度，不是一张贴纸
        Paint under = new Paint(Paint.ANTI_ALIAS_FLAG);
        under.setShader(new LinearGradient(0, H * 0.62f, 0, H,
                0x00000000, light ? 0x1F000000 : 0x4D000000, Shader.TileMode.CLAMP));
        c.drawRect(full, under);

        // 双光描边：底子是一圈 12% 白，再叠两团「灯」（右下、左上），
        // 用角度渐变做，比原来的上下渐变更像一束光扫过边缘。
        float stroke = Math.max(1f, Math.min(W, H) * 0.006f);
        RectF inset = new RectF(stroke / 2f, stroke / 2f, W - stroke / 2f, H - stroke / 2f);
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(stroke);
        rim.setShader(new SweepGradient(W / 2f, H / 2f,
                new int[]{0x00FFFFFF, 0x55FFFFFF, 0x00FFFFFF,
                        0x00FFFFFF, 0x55FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.125f, 0.30f, 0.55f, 0.625f, 0.80f}));
        c.drawRoundRect(inset, r, r, rim);

        Paint rimBase = new Paint(Paint.ANTI_ALIAS_FLAG);
        rimBase.setStyle(Paint.Style.STROKE);
        rimBase.setStrokeWidth(stroke);
        rimBase.setColor(0x1FFFFFFF);
        c.drawRoundRect(inset, r, r, rimBase);

        // 顶部一条更亮的折射线（左侧更亮，右侧收掉）
        Paint topline = new Paint(Paint.ANTI_ALIAS_FLAG);
        topline.setShader(new LinearGradient(0, 0, W, 0,
                0x00FFFFFF, 0x99FFFFFF, Shader.TileMode.CLAMP));
        c.drawRect(inset.left + r * 0.5f, inset.top,
                inset.right - r * 0.5f, inset.top + stroke * 1.8f, topline);

        c.restore();
        return out;
    }

    /** 没有壁纸快照时的兜底：一块斜向的玻璃渐变。 */
    private static Bitmap synthetic(int w, int h, boolean light) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, w, h,
                light ? new int[]{0xEAF5F8FC, 0xD8E2EBF5, 0xC8D3DEEC}
                        : new int[]{0xE82A3038, 0xD81D242E, 0xC8141922},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        return b;
    }

    /**
     * 边缘折射 + 色散（CPU 版）。
     *
     * <p>数学来自圆角矩形的有符号距离场（SDF）：越靠近边界，采样点越往内偏，
     * 偏移量按圆弧映射 {@code 1 - sqrt(1 - x²)} 递减，所以贴边处折射最强、
     * 到「折射带」内缘正好归零——这正是液态玻璃那道「边缘被弯折」的观感。
     *
     * <p>色散（红蓝分离）只在折射带里做，且强度随象限正负变化，
     * 和真实透镜一样：斜对角方向的边上才看得到彩边。
     *
     * @param band    折射带宽度（px），参考项目取 24dp
     * @param amount  最大偏移（px），负值 = 朝内采样
     * @param chromatic 色散强度，0 关闭
     */
    private static Bitmap refract(Bitmap src, int w, int h, float radius,
                                  float band, float amount, float chromatic) {
        int[] in = new int[w * h];
        src.getPixels(in, 0, w, 0, 0, w, h);
        int[] out = new int[w * h];
        float hw = w / 2f;
        float hh = h / 2f;
        float gradRadius = Math.min(radius * 1.5f, Math.min(hw, hh));
        float safeBand = Math.max(0.001f, band);

        for (int y = 0; y < h; y++) {
            float cy = y + 0.5f - hh;
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                float cx = x + 0.5f - hw;
                float sd = sdRound(cx, cy, hw, hh, radius);
                if (sd > 0f) {
                    out[i] = 0;                      // 圆角之外：透明
                    continue;
                }
                float cover = sd <= -1f ? 1f : -sd;  // 边缘 1px 抗锯齿
                float depth = -sd;
                if (depth >= safeBand) {
                    int a = in[i] >>> 24;
                    out[i] = cover >= 1f ? in[i]
                            : (in[i] & 0x00FFFFFF) | (Math.round(a * cover) << 24);
                    continue;
                }

                float x1 = 1f - depth / safeBand;
                float circle = 1f - (float) Math.sqrt(Math.max(0f, 1f - x1 * x1));
                float d = circle * amount;

                // gradSdRoundedRect + 归一化（depthEffect = 0，不含径向分量）
                float qx = Math.abs(cx) - (hw - gradRadius);
                float qy = Math.abs(cy) - (hh - gradRadius);
                float gx;
                float gy;
                if (qx >= 0f || qy >= 0f) {
                    gx = Math.signum(cx) * Math.max(qx, 0f);
                    gy = Math.signum(cy) * Math.max(qy, 0f);
                } else {
                    float pick = qx >= qy ? 1f : 0f;
                    gx = Math.signum(cx) * pick;
                    gy = Math.signum(cy) * (1f - pick);
                }
                float gl = (float) Math.hypot(gx, gy);
                if (gl < 1e-4f) {
                    gx = 0f;
                    gy = 0f;
                } else {
                    gx /= gl;
                    gy /= gl;
                }

                float sx = x + 0.5f + d * gx;
                float sy = y + 0.5f + d * gy;
                float disp = chromatic * ((cx * cy) / (hw * hh));
                float dx = d * gx * disp;
                float dy = d * gy * disp;

                int cr = sample(in, w, h, sx + dx, sy + dy);
                int cg = sample(in, w, h, sx, sy);
                int cb = sample(in, w, h, sx - dx, sy - dy);
                int a = Math.round((cg >>> 24) * cover);
                out[i] = (a << 24)
                        | (((cr >> 16) & 0xFF) << 16)
                        | (((cg >> 8) & 0xFF) << 8)
                        | (cb & 0xFF);
            }
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setPixels(out, 0, w, 0, 0, w, h);
        return bmp;
    }

    /** 圆角矩形的有符号距离（负 = 在内部） */
    private static float sdRound(float cx, float cy, float hw, float hh, float r) {
        float qx = Math.abs(cx) - (hw - r);
        float qy = Math.abs(cy) - (hh - r);
        float outside = (float) Math.hypot(Math.max(qx, 0f), Math.max(qy, 0f)) - r;
        float inside = Math.min(Math.max(qx, qy), 0f);
        return outside + inside;
    }

    /** 最近邻取样（源图已经是模糊图，不需要再插值） */
    private static int sample(int[] px, int w, int h, float x, float y) {
        int ix = (int) x;
        int iy = (int) y;
        if (ix < 0) ix = 0;
        else if (ix >= w) ix = w - 1;
        if (iy < 0) iy = 0;
        else if (iy >= h) iy = h - 1;
        return px[iy * w + ix];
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
