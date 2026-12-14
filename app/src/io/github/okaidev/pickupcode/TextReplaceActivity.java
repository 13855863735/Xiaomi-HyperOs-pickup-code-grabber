package io.github.okaidev.pickupcode;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 「通知提取 → 替换文本」配置页。
 *
 * <p>一页讲清三件事：
 * <ul>
 *   <li>总开关：关掉后通知按原样识别，配置保留；</li>
 *   <li>配置列表：每条一行「原词 → 替换为」，点「编辑」改、点「删除」删；</li>
 *   <li>新增：底部一个实心按钮，弹窗里带实时效果预览。</li>
 * </ul>
 *
 * <p>替换在通知识别之前发生，所以来源、地点、完整信息、系统待办与桌面小组件
 * 都会显示替换后的文字（见 {@link TextReplace} 与 {@link TodoProvider}）。
 */
public class TextReplaceActivity extends Activity {

    private List<TextReplace.Rule> rules;
    private UiKit.Palette P;
    private LinearLayout listBox;
    private TextView statusLine;
    private TextView headBadge;
    private UiKit.Switch masterSw;

    /** 预览用的示例通知（尽量包含常见驿站词，让效果一眼可见） */
    private static final String SAMPLE =
            "【菜鸟驿站】您的取件码 8-2-1145 已放入 江南绿城西门 驿站，请及时取件";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // 先定主题再 setContentView，避免先按浅色建界面
        UiKit.applyTheme(this);
        super.onCreate(savedInstanceState);
        P = UiKit.palette(this);
        rules = TextReplace.loadAll(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(10), dp(18), dp(28));
        root.setBackgroundColor(P.bg);
        root.addView(buildHeader());

        TextView sub = UiKit.text(this,
                "把通知里出现的某个词，换成你写的文字。识别、待办与桌面小组件都使用替换后的内容。",
                12.5f, UiKit.INK3);
        sub.setLineSpacing(dp(3), 1.05f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.setMargins(0, dp(6), 0, 0);
        root.addView(sub, subLp);

        // 使用说明（与用户规则页同一套「浅色提示卡 + 图标」写法）
        TextView note = new TextView(this);
        note.setText("· 只作用于「通知提取」通道，短信不受影响\n"
                + "· 按列表从上到下依次替换，同一个词出现几次就替换几次\n"
                + "· 替换发生在识别之前：之后收到的通知，其来源、地点、完整信息、\n"
                + "  待办与桌面小组件都用替换后的文字\n"
                + "· 字面量替换（不是正则），最多 " + TextReplace.MAX_RULES + " 条");
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        note.setTextColor(P.heroSubInk);
        note.setLineSpacing(dp(3), 1.0f);
        note.setPadding(dp(13), dp(11), dp(13), dp(11));
        note.setBackground(UiKit.bg(P.accentTint, this, 12));
        android.graphics.drawable.Drawable info = getDrawable(R.drawable.ic_info);
        if (info != null) {
            info = info.mutate();
            info.setTint(P.accentDeep);
            info.setBounds(0, 0, dp(15), dp(15));
            note.setCompoundDrawables(info, null, null, null);
            note.setCompoundDrawablePadding(dp(6));
        }
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.setMargins(0, dp(12), 0, 0);
        root.addView(note, nlp);

        // 总开关
        LinearLayout swCard = UiKit.card(this, P);
        masterSw = new UiKit.Switch(this, P, TextReplace.isEnabled(this));
        masterSw.setOnToggle(on -> {
            TextReplace.setEnabled(this, on);
            refreshStatus();
            Toast.makeText(this, on
                    ? "已开启：新通知会按下面的配置替换文本"
                    : "已关闭：通知按原样识别，配置仍保留", Toast.LENGTH_SHORT).show();
        });
        swCard.addView(UiKit.row(this, P, R.drawable.ic_chat, "启用文本替换",
                "关闭后通知按原样识别，配置保留", masterSw));
        root.addView(swCard, UiKit.cardLp(this, 12));

        statusLine = UiKit.text(this, "", 12f, UiKit.INK3);
        statusLine.setPadding(dp(6), dp(12), dp(6), dp(4));
        root.addView(statusLine);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox);
        renderList();

        // 添加配置
        TextView add = UiKit.buttonIcon(this, P, R.drawable.ic_plus, "添加配置", "");
        add.setOnClickListener(v -> showEditor(null));
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        addLp.setMargins(0, dp(14), 0, 0);
        root.addView(add, addLp);

        TextView foot = UiKit.text(this,
                "例：把「菜鸟驿站」换成「小区驿站」，桌面小组件上的地点会跟着变。\n"
                        + "想直接删掉某个词？把「替换为」留空即可。改完不用重启，下一条通知就生效。",
                11.5f, UiKit.INK3);
        foot.setLineSpacing(dp(3), 1.0f);
        foot.setPadding(dp(6), dp(12), dp(6), 0);
        root.addView(foot);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setFillViewport(true);
        sv.setBackgroundColor(P.bg);
        sv.addView(root);
        setContentView(sv);
        refreshStatus();
    }

    // ================================================================
    //  头部
    // ================================================================

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = UiKit.text(this, "‹", 30f, P.accentInk);
        back.setPadding(0, 0, dp(12), dp(4));
        back.setOnClickListener(v -> finish());
        header.addView(back);

        TextView title = UiKit.text(this, "替换文本", 22f, UiKit.INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        headBadge = UiKit.badgeMute(this, P, "未启用");
        header.addView(headBadge);
        return header;
    }

    private void refreshStatus() {
        int total = rules == null ? 0 : rules.size();
        boolean on = TextReplace.isEnabled(this);
        statusLine.setText("共 " + total + " 条配置（上限 " + TextReplace.MAX_RULES + " 条）｜"
                + (on ? "当前已开启" : "当前已关闭"));
        if (headBadge != null) {
            headBadge.setText(on ? "已启用" : "未启用");
            headBadge.setBackground(UiKit.bg(on ? UiKit.OK_SOFT : P.muteBg, this, 999));
            headBadge.setTextColor(on ? UiKit.OK : P.muteInk);
        }
    }

    // ================================================================
    //  列表
    // ================================================================

    private void renderList() {
        if (listBox == null) return;
        listBox.removeAllViews();
        if (rules.isEmpty()) {
            LinearLayout empty = UiKit.card(this, P);
            empty.setPadding(dp(16), dp(18), dp(16), dp(18));
            TextView t = UiKit.text(this, "还没有配置\n点下方「添加配置」，把通知里的某个词换成你要的文字。",
                    12.5f, UiKit.INK3);
            t.setLineSpacing(dp(4), 1.05f);
            t.setGravity(Gravity.CENTER);
            empty.addView(t);
            listBox.addView(empty, UiKit.cardLp(this, 4));
            return;
        }
        for (final TextReplace.Rule r : rules) {
            LinearLayout card = UiKit.card(this, P);
            card.setPadding(dp(14), dp(12), dp(14), dp(10));

            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView from = UiKit.text(this, safe(r.from), 16f, UiKit.INK);
            from.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            from.setMaxLines(1);
            from.setEllipsize(android.text.TextUtils.TruncateAt.END);
            head.addView(from, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView arrow = UiKit.text(this, "→", 15f, P.muteInk);
            arrow.setPadding(dp(10), 0, dp(10), 0);
            head.addView(arrow);

            boolean remove = r.to == null || r.to.isEmpty();
            TextView to = UiKit.text(this, remove ? "（删掉这个词）" : safe(r.to),
                    16f, remove ? P.muteInk : P.accentInk);
            to.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            to.setMaxLines(1);
            to.setEllipsize(android.text.TextUtils.TruncateAt.END);
            head.addView(to, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(head);

            TextView detail = UiKit.text(this,
                    "通知里出现「" + safe(r.from) + "」时，"
                            + (remove ? "会删除这个词" : "替换为「" + safe(r.to) + "」"),
                    11.5f, UiKit.INK3);
            detail.setPadding(0, dp(7), 0, 0);
            card.addView(detail);

            LinearLayout acts = new LinearLayout(this);
            acts.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.setMargins(0, dp(10), 0, 0);
            acts.setLayoutParams(alp);
            acts.addView(ghostBtn("编辑", P.accentInk, v -> showEditor(r)));
            acts.addView(ghostBtn("删除", UiKit.DANGER, v -> confirmDelete(r)));
            card.addView(acts);

            // 整张卡片也能点进编辑（比只点小按钮好按）；带涟漪反馈，否则点了像没反应
            card.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x14000000),
                    UiKit.bg(P.card, this, 18), null));
            card.setOnClickListener(v -> showEditor(r));
            listBox.addView(card, UiKit.cardLp(this, 8));
        }
    }

    /** 幽灵按钮：浅底 + 指定文字色（卡片内操作用） */
    private TextView ghostBtn(String label, int textColor, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        t.setTextColor(textColor);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(8), dp(8), dp(8), dp(8));
        t.setBackground(UiKit.bg(P.accentTint, this, 11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        t.setLayoutParams(lp);
        t.setOnClickListener(l);
        return t;
    }

    private void confirmDelete(final TextReplace.Rule r) {
        UiKit.dialog(this, P, R.drawable.ic_ban, "删除这条配置",
                "「" + safe(r.from) + "」将不再被替换。删除后可以随时重新添加。", null,
                UiKit.primary("删除", () -> {
                    for (int i = 0; i < rules.size(); i++) {
                        if (rules.get(i) == r) {
                            rules.remove(i);
                            break;
                        }
                    }
                    persist();
                }),
                UiKit.ghost("取消", null));
    }

    // ================================================================
    //  新增 / 编辑
    // ================================================================

    private void showEditor(final TextReplace.Rule existing) {
        final boolean isNew = existing == null;
        final TextReplace.Rule r = isNew ? new TextReplace.Rule() : existing;
        if (isNew) r.id = TextReplace.nextId(this);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView fromLabel = UiKit.text(this, "① 通知里的词（必填）", 12f, UiKit.INK);
        fromLabel.setPadding(0, dp(2), 0, 0);
        box.addView(fromLabel);
        final EditText etFrom = input("例：菜鸟驿站");
        etFrom.setText(safe(r.from));
        box.addView(etFrom);

        TextView toLabel = UiKit.text(this, "② 替换为（留空 = 删掉这个词）", 12f, UiKit.INK);
        toLabel.setPadding(0, dp(10), 0, 0);
        box.addView(toLabel);
        final EditText etTo = input("例：小区驿站 或 XXX");
        etTo.setText(safe(r.to));
        box.addView(etTo);

        TextView prevLabel = UiKit.text(this, "效果预览", 11.5f, P.label);
        prevLabel.setPadding(0, dp(14), 0, dp(6));
        box.addView(prevLabel);

        LinearLayout preview = new LinearLayout(this);
        preview.setOrientation(LinearLayout.VERTICAL);
        preview.setPadding(dp(12), dp(10), dp(12), dp(10));
        preview.setBackground(UiKit.bg(P.cardSoft, this, 12, P.line, 1f));

        TextView orig = UiKit.text(this, "", 11.5f, UiKit.INK3);
        orig.setLineSpacing(dp(2), 1.0f);
        preview.addView(orig);
        TextView out = UiKit.text(this, "", 12.5f, P.accentInk);
        out.setLineSpacing(dp(2), 1.0f);
        out.setPadding(0, dp(6), 0, 0);
        preview.addView(out);
        box.addView(preview);

        final Runnable refreshPreview = () -> {
            List<TextReplace.Rule> one = new ArrayList<>();
            TextReplace.Rule tmp = new TextReplace.Rule();
            tmp.from = etFrom.getText().toString();
            tmp.to = etTo.getText().toString();
            one.add(tmp);
            orig.setText("原文：" + SAMPLE);
            if (tmp.from.trim().isEmpty()) {
                out.setText("替换后：填写左边的词后，这里会实时显示效果");
            } else {
                out.setText("替换后：" + TextReplace.applyRules(one, SAMPLE));
            }
        };
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { refreshPreview.run(); }
        };
        etFrom.addTextChangedListener(watcher);
        etTo.addTextChangedListener(watcher);
        refreshPreview.run();

        final android.app.Dialog[] holder = new android.app.Dialog[1];
        holder[0] = UiKit.dialog(this, P,
                isNew ? R.drawable.ic_plus : R.drawable.ic_chat,
                isNew ? "添加配置" : "编辑配置", null, box, 0,
                UiKit.keepOpen("保存", () -> {
                    String nFrom = etFrom.getText().toString().trim();
                    String nTo = etTo.getText().toString().trim();
                    TextReplace.Rule check = new TextReplace.Rule();
                    check.from = nFrom;
                    check.to = nTo;
                    String err = TextReplace.validate(check);
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                        return;
                    }
                    for (TextReplace.Rule other : rules) {
                        if (other != r && safe(other.from).equals(nFrom)) {
                            Toast.makeText(this, "「" + nFrom + "」已经配置过了，请直接编辑那一条",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                    }
                    r.from = nFrom;
                    r.to = nTo;
                    if (isNew) rules.add(r);
                    if (persist()) {
                        holder[0].dismiss();
                    }
                }),
                UiKit.ghost("取消", null));
    }

    private EditText input(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        e.setTextColor(UiKit.INK2);
        e.setHintTextColor(UiKit.INK3);
        e.setSingleLine(true);
        e.setBackground(UiKit.bg(P.cardSoft, this, 12, P.line, 1f));
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        e.setLayoutParams(lp);
        return e;
    }

    // ================================================================
    //  保存
    // ================================================================

    /** @return true = 已保存 */
    private boolean persist() {
        String err = TextReplace.saveAll(this, rules);
        if (err != null) {
            Toast.makeText(this, "保存失败：" + err, Toast.LENGTH_LONG).show();
            return false;
        }
        rules = TextReplace.loadAll(this);
        // 与用户规则页一致：保存了配置却忘了开总开关，是「明明配了却不生效」的常见来源。
        // 有配置时自动打开，用户想停用随时可以关掉。
        boolean autoOn = false;
        if (!rules.isEmpty() && !TextReplace.isEnabled(this)) {
            TextReplace.setEnabled(this, true);
            autoOn = true;
            if (masterSw != null) masterSw.setChecked(true, false);
        }
        renderList();
        refreshStatus();
        Toast.makeText(this, autoOn ? "已保存，并自动开启了文本替换" : "已保存",
                Toast.LENGTH_SHORT).show();
        return true;
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }
}
