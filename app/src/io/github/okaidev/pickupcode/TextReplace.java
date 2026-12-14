package io.github.okaidev.pickupcode;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 通知文本替换配置（「通知提取 → 替换文本」）。
 *
 * <p><b>做什么</b>：用户配置一组「通知里的词 → 换成另一段文字」。
 * 通知通道收到文本后，先按列表顺序替换，再交给识别引擎。
 * 因此来源、地点、「完整信息」里的原文、系统待办与桌面小组件
 * 拿到的都是替换后的文字——替换不是只在设置页演示，而是真的改写了这条事件。
 *
 * <p><b>边界</b>：
 * <ul>
 *   <li>只处理通知通道（sender 以「通知:」开头），短信通道不受影响；</li>
 *   <li>字面量替换，不是正则：用户填什么就找什么，避免正则写错带来的意外；</li>
 *   <li>按列表顺序执行，后面的规则作用在前面替换后的文本上；</li>
 *   <li>任何异常都吞掉并返回原文——替换永远不能挡住取件码识别。</li>
 * </ul>
 */
public final class TextReplace {

    private static final String TAG = "PICKUPDEBUG";
    private static final String PREFS = "dedup";
    private static final String KEY_ENABLED = "text_replace_enabled";
    private static final String KEY_JSON = "text_replace_json";
    private static final String KEY_SEQ = "text_replace_seq";

    /** 配置条数上限（防止无限膨胀拖慢每条通知） */
    public static final int MAX_RULES = 20;
    /** 「通知里的词」长度上限 */
    public static final int MAX_FROM = 40;
    /** 替换内容长度上限 */
    public static final int MAX_TO = 120;

    /** 一条替换配置 */
    public static final class Rule {
        public String id = "";
        /** 通知里要查找的词（字面量） */
        public String from = "";
        /** 替换成什么；空串表示把这个词删掉 */
        public String to = "";
    }

    private TextReplace() { }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context ctx) {
        try {
            return sp(ctx).getBoolean(KEY_ENABLED, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setEnabled(Context ctx, boolean on) {
        if (ctx == null) return;
        sp(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
    }

    /** 读取全部配置（App 侧） */
    public static List<Rule> loadAll(Context ctx) {
        List<Rule> out = new ArrayList<>();
        if (ctx == null) return out;
        String json = sp(ctx).getString(KEY_JSON, "");
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Rule r = new Rule();
                r.id = o.optString("id", "");
                r.from = o.optString("from", "");
                r.to = o.optString("to", "");
                // 空词没有意义（applyRules 也会跳过），读到就丢弃，避免列表出现空白卡片
                if (!r.from.trim().isEmpty()) out.add(r);
            }
        } catch (Throwable t) {
            Log.w(TAG, "TextReplace.loadAll failed: " + t);
        }
        return out;
    }

    /**
     * 保存全部配置。校验不过直接拒绝并返回原因（返回 null = 成功）。
     */
    public static String saveAll(Context ctx, List<Rule> rules) {
        if (ctx == null) return "环境异常";
        if (rules == null) return "配置列表为空";
        if (rules.size() > MAX_RULES) {
            return "配置数量超出上限（最多 " + MAX_RULES + " 条）";
        }
        JSONArray arr = new JSONArray();
        List<String> seen = new ArrayList<>();
        for (Rule r : rules) {
            String err = validate(r);
            if (err != null) return err;
            String from = r.from.trim();
            if (seen.contains(from)) {
                return "「" + from + "」重复配置了，请合并成一条";
            }
            seen.add(from);
            try {
                JSONObject o = new JSONObject();
                o.put("id", r.id == null ? "" : r.id);
                o.put("from", from);
                o.put("to", r.to == null ? "" : r.to);
                arr.put(o);
            } catch (Throwable t) {
                return "保存失败：" + t.getMessage();
            }
        }
        sp(ctx).edit().putString(KEY_JSON, arr.toString()).apply();
        return null;
    }

    /** 单条配置合法性检查（返回错误说明；null = 合法） */
    public static String validate(Rule r) {
        if (r == null) return "配置为空";
        String from = r.from == null ? "" : r.from.trim();
        if (from.isEmpty()) return "请填写「通知里的词」";
        if (from.length() > MAX_FROM) return "「通知里的词」太长（最多 " + MAX_FROM + " 字）";
        if (r.to != null && r.to.length() > MAX_TO) {
            return "替换内容太长（最多 " + MAX_TO + " 字）";
        }
        return null;
    }

    public static String nextId(Context ctx) {
        int seq = sp(ctx).getInt(KEY_SEQ, 0) + 1;
        sp(ctx).edit().putInt(KEY_SEQ, seq).apply();
        return "t_" + seq + "_" + (seq * 7919);
    }

    /**
     * 按用户配置替换文本。
     *
     * <p>未开启、没有配置或任何异常时都原样返回——替换是增强，不是必需环节。
     */
    public static String apply(Context ctx, String text) {
        if (text == null || text.isEmpty() || ctx == null) return text;
        try {
            if (!isEnabled(ctx)) return text;
            return applyRules(loadAll(ctx), text);
        } catch (Throwable t) {
            Log.w(TAG, "TextReplace.apply failed: " + t);
            return text;
        }
    }

    /** 替换结果的硬上限：防止「短词 → 长文本」的多条配置叠加把正文撑爆 */
    private static final int MAX_RESULT_CHARS = 20000;

    /** 纯替换逻辑（便于离线测试 / 预览）：按列表顺序做字面量替换 */
    public static String applyRules(List<Rule> rules, String text) {
        if (text == null || text.isEmpty() || rules == null || rules.isEmpty()) return text;
        String out = text;
        for (Rule r : rules) {
            if (r == null) continue;
            String from = r.from == null ? "" : r.from;
            if (from.isEmpty()) continue;
            String to = r.to == null ? "" : r.to;
            try {
                out = out.replace(from, to);
            } catch (Throwable ignored) {
                // 单条失败不影响其余配置
            }
            // 一条「1 个字 → 几十个字」的配置作用在长通知上可能膨胀得很大；
            // 超过上限就停在这里，宁可后半段不替换，也不让一条通知把内存吃满。
            if (out.length() > MAX_RESULT_CHARS) {
                out = out.substring(0, MAX_RESULT_CHARS);
                break;
            }
        }
        return out;
    }
}
