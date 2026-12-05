package com.x176.engine;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 可视化调参面板（#9 + #10）。
 *
 * <p>读取脚本 → 列出可调参数（旋钮滑条 + 可编辑数字框）→ 实时画出当前调音行为 →
 * 保存时只把数字写回 .eel → 重新转译 + 重新 TCC 编译挂载。
 *
 * <p>为什么滑条之外还要数字框：滑条的行程只是建议值（比如 PRE_* 只到 2.0），
 * 而调音上限应该由用户和脚本决定，不由界面决定 —— 数字框没有上限。
 */
final class ParamSheet {

    /** 面板打开时的实时快照（debug 通道读；release 里没人读，但也只是几个字段）。 */
    static volatile Snap LIVE;

    static final class SnapItem {
        final String name;
        final double value;
        final double orig;

        SnapItem(String name, double value, double orig) {
            this.name = name;
            this.value = value;
            this.orig = orig;
        }
    }

    static final class Snap {
        final int total, visible, changed, imeTop, saveBottom;
        final java.util.List<SnapItem> items;

        Snap(int total, int visible, int changed, int imeTop, int saveBottom,
             java.util.List<SnapItem> items) {
            this.total = total;
            this.visible = visible;
            this.changed = changed;
            this.imeTop = imeTop;
            this.saveBottom = saveBottom;
            this.items = items;
        }
    }

    private ParamSheet() {
    }

    static void show(final Activity act, final File eel, final String title,
                     final Runnable onSaved) {
        final List<EelParams.P> params;
        final List<EelParams.Band> bands;
        try {
            params = EelParams.scan(eel);
            bands = EelParams.bands(eel);
        } catch (Throwable t) {
            Toast.makeText(act, "读取脚本失败：" + t, Toast.LENGTH_LONG).show();
            return;
        }
        if (params.isEmpty()) {
            Toast.makeText(act, act.getString(R.string.pv_none), Toast.LENGTH_LONG).show();
            return;
        }

        final Map<String, Double> vals = new LinkedHashMap<>();
        for (EelParams.P p : params) vals.put(p.name, p.value);

        // 松手/改数字后的自动应用：250 ms 防抖，避免连续拖动时每一下都跑一次转译
        final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable[] kick = {null};       // 视图建好后才赋值，监听器里只负责触发
        final boolean[] dirty = {false};
        /** 参数行索引：搜索过滤、复位、改动计数都靠它，避免二次遍历 View 树。 */
        final List<Row> rowList = new java.util.ArrayList<>();
        final Runnable[] onChange = {null};
        /** 面板快照：D1–D4 与 state.params/layout 的数据源。 */
        final Runnable[] snap = {null};

        final boolean paper = Themes.isPaper(act);
        final Dialog d = new Dialog(act, Themes.sheetStyle(act));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Themes.dp(act, 16);
        root.setPadding(pad, Themes.dp(act, 8), pad, Themes.dp(act, 10));
        root.setBackgroundResource(Themes.drawable(act, R.attr.x_sheet_bg));
        d.setContentView(root);
        final int padH = pad, padT = Themes.dp(act, 8), padB = Themes.dp(act, 10);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(padH, padT, padH, padB + Themes.navBottom(insets));
            return insets;
        });

        // 顶部抓握条：与脚本面板同一种纸面语言
        View grip = new View(act);
        grip.setBackgroundResource(Themes.drawable(act, R.attr.x_grip_bg));
        LinearLayout.LayoutParams gripLp = new LinearLayout.LayoutParams(
                Themes.dp(act, 34), Themes.dp(act, 3));
        gripLp.gravity = Gravity.CENTER_HORIZONTAL;
        gripLp.topMargin = Themes.dp(act, 3);
        gripLp.bottomMargin = Themes.dp(act, 11);
        grip.setClickable(true);
        grip.setFocusable(true);
        grip.setOnClickListener(v -> d.dismiss());
        Motion.pressable(grip, .99f);
        root.addView(grip, gripLp);

        LinearLayout headRow = new LinearLayout(act);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.TOP);

        LinearLayout headCol = new LinearLayout(act);
        headCol.setOrientation(LinearLayout.VERTICAL);

        TextView head = new TextView(act);
        head.setText(act.getString(R.string.pv_title, title));
        head.setTextColor(Themes.color(act, R.attr.x_text));
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, paper ? 23 : 16);
        head.setLetterSpacing(paper ? .01f : 0f);
        head.setMaxLines(2);
        head.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.setTypeface(Themes.cjkDisplay(act));
        headCol.addView(head);

        TextView sub = new TextView(act);
        sub.setText(act.getString(R.string.pv_sub, params.size(), bands.size()));
        sub.setTextColor(Themes.color(act, R.attr.x_text_3));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, paper ? 10 : 11);
        if (paper) {
            sub.setTypeface(Themes.mono(act));
            sub.setLetterSpacing(.04f);
        }
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Themes.dp(act, 3);
        headCol.addView(sub, subLp);

        if (paper) {
            TextView quote = new TextView(act);
            quote.setText(Themes.quote(act));
            quote.setTextColor(Themes.color(act, R.attr.x_text_3));
            quote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            quote.setTypeface(Themes.script(act));
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.topMargin = Themes.dp(act, 2);
            headCol.addView(quote, qLp);
        }
        headRow.addView(headCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.ImageView close = new android.widget.ImageView(act);
        close.setImageResource(R.drawable.ic_close);
        close.setImageTintList(android.content.res.ColorStateList.valueOf(
                Themes.color(act, R.attr.x_text_2)));
        close.setBackgroundResource(Themes.drawable(act, R.attr.x_icon_btn_bg));
        close.setPadding(Themes.dp(act, 9), Themes.dp(act, 9),
                Themes.dp(act, 9), Themes.dp(act, 9));
        close.setContentDescription(act.getString(R.string.ed_cancel));
        close.setOnClickListener(v -> d.dismiss());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                Themes.dp(act, 38), Themes.dp(act, 38));
        closeLp.leftMargin = Themes.dp(act, 10);
        Motion.pressable(close, .94f);
        headRow.addView(close, closeLp);
        root.addView(headRow);

        // 搜索：69 个参数靠滚动找太慢，按名称/注释实时过滤
        final EditText search = new EditText(act);
        search.setHint("搜索参数（名称 / 注释）");
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        search.setTextColor(Themes.color(act, R.attr.x_text));
        search.setHintTextColor(Themes.color(act, R.attr.x_text_3));
        search.setBackgroundResource(Themes.drawable(act, R.attr.x_value_bg));
        search.setPadding(Themes.dp(act, 12), Themes.dp(act, 9),
                Themes.dp(act, 12), Themes.dp(act, 9));
        if (paper) {
            search.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0);
            search.setCompoundDrawablePadding(Themes.dp(act, 8));
            search.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(
                    Themes.color(act, R.attr.x_text_3)));
        }
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = Themes.dp(act, 8);
        root.addView(search, searchLp);

        // 改动计数 + 一键复位（只在有改动时出现）
        final TextView counter = new TextView(act);
        counter.setTextColor(Themes.color(act, R.attr.x_accent_text));
        counter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        if (paper) {
            counter.setTypeface(Themes.mono(act));
            counter.setLetterSpacing(.03f);
        }
        Themes.tabular(counter);
        counter.setVisibility(View.GONE);
        LinearLayout.LayoutParams cntLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cntLp.topMargin = Themes.dp(act, 6);
        root.addView(counter, cntLp);

        final LinearLayout graphBox = new LinearLayout(act);
        graphBox.setOrientation(LinearLayout.VERTICAL);
        graphBox.setBackgroundResource(Themes.drawable(act, R.attr.x_value_bg));
        graphBox.setPadding(Themes.dp(act, 8), Themes.dp(act, 7),
                Themes.dp(act, 8), Themes.dp(act, 4));

        if (paper) {
            TextView graphTop = new TextView(act);
            graphTop.setText("RESPONSE  ·  dB");
            graphTop.setTextColor(Themes.color(act, R.attr.x_text_3));
            graphTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f);
            graphTop.setLetterSpacing(.16f);
            graphTop.setTypeface(Themes.mono(act));
            graphBox.addView(graphTop);
        }

        final TuningCurveView curve = new TuningCurveView(act);
        graphBox.addView(curve, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Themes.dp(act, 112)));
        LinearLayout.LayoutParams curveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        curveLp.topMargin = Themes.dp(act, 10);
        root.addView(graphBox, curveLp);

        final TextView behavior = new TextView(act);
        behavior.setTextColor(Themes.color(act, R.attr.x_text_2));
        behavior.setTextSize(TypedValue.COMPLEX_UNIT_SP, paper ? 9.5f : 10.5f);
        if (paper) {
            behavior.setTypeface(Themes.mono(act));
            behavior.setLetterSpacing(.01f);
        }
        behavior.setLineSpacing(Themes.dp(act, 2), 1f);
        LinearLayout.LayoutParams behLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        behLp.topMargin = Themes.dp(act, 7);
        root.addView(behavior, behLp);

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout rows = new LinearLayout(act);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = Themes.dp(act, 6);
        root.addView(scroll, scLp);

        final Runnable refresh = () -> {
            double out = vals.containsKey("CONST_OUT_GAIN_DB")
                    ? vals.get("CONST_OUT_GAIN_DB") : 0;
            curve.setData(bands, vals, out);
            behavior.setText(behaviorText(bands, vals, out));
        };

        for (final EelParams.P p : params) {
            LinearLayout block = new LinearLayout(act);
            block.setOrientation(LinearLayout.VERTICAL);
            block.setPadding(0, Themes.dp(act, 9), 0, Themes.dp(act, 3));

            LinearLayout line = new LinearLayout(act);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(act);
            name.setText(p.name);
            name.setTextColor(Themes.color(act, R.attr.x_text));
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, paper ? 11.5f : 12.5f);
            name.setTypeface(Themes.mono(act));
            if (paper) name.setLetterSpacing(.02f);
            texts.addView(name);
            if (!p.comment.isEmpty()) {
                TextView cm = new TextView(act);
                cm.setText(p.comment);
                cm.setTextColor(Themes.color(act, R.attr.x_text_3));
                cm.setTextSize(TypedValue.COMPLEX_UNIT_SP, paper ? 9.5f : 10);
                cm.setMaxLines(1);
                cm.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(cm);
            }
            line.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final EditText num = new EditText(act);
            num.setText(EelParams.fmt(p.value));
            num.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                    | InputType.TYPE_NUMBER_FLAG_SIGNED);
            num.setGravity(Gravity.CENTER);
            num.setTextSize(TypedValue.COMPLEX_UNIT_SP, paper ? 12.5f : 13);
            num.setTextColor(Themes.color(act, paper ? R.attr.x_text : R.attr.x_accent_text));
            num.setSingleLine(true);
            if (paper) num.setTypeface(Themes.mono(act));
            Themes.tabular(num);
            num.setBackgroundResource(Themes.drawable(act, R.attr.x_value_bg));
            num.setSelectAllOnFocus(true);
            LinearLayout.LayoutParams numLp = new LinearLayout.LayoutParams(
                    Themes.dp(act, 86), Themes.dp(act, 36));
            numLp.leftMargin = Themes.dp(act, 10);
            line.addView(num, numLp);

            // 复位徽标：只有这个参数被改过才出现，点一下回到脚本里的原值
            final TextView reset = new TextView(act);
            reset.setText("↺");
            reset.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            reset.setTextColor(Themes.color(act, R.attr.x_accent_text));
            reset.setGravity(Gravity.CENTER);
            reset.setVisibility(View.GONE);
            reset.setContentDescription("复位为脚本原值");
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    Themes.dp(act, 28), Themes.dp(act, 32));
            rlp.leftMargin = Themes.dp(act, 6);
            line.addView(reset, rlp);
            block.addView(line);

            final SeekBar bar = new SeekBar(act);
            final double min = p.min, max = p.max;
            bar.setMax(1000);
            bar.setProgress(toProgress(p.value, min, max));
            if (paper) {
                bar.setBackgroundResource(Themes.drawable(act, R.attr.x_seek_track));
                bar.setThumb(act.getDrawable(Themes.drawable(act, R.attr.x_seek_thumb)));
                bar.setSplitTrack(false);
                bar.setPadding(Themes.dp(act, 6), 0, Themes.dp(act, 6), 0);
                bar.setMinimumHeight(Themes.dp(act, 26));
            }
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            barLp.topMargin = Themes.dp(act, paper ? 2 : 4);
            block.addView(bar, barLp);
            rows.addView(block);

            View div = new View(act);
            div.setBackgroundColor(Themes.color(act, R.attr.x_stroke));
            rows.addView(div, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.max(1, Themes.dp(act, paper ? .6f : .5f))));

            final boolean[] lock = {false};
            final Row row = new Row(p, block, div, reset, bar, num, lock, vals);
            rowList.add(row);

            reset.setOnClickListener(v -> {
                vals.put(p.name, p.value);
                syncRow(row);
                refresh.run();
                Haptics.tick(v, false);
                dirty[0] = true;
                if (kick[0] != null) kick[0].run();
                if (onChange[0] != null) onChange[0].run();
            });

            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                    if (!fromUser || lock[0]) return;
                    double v = min + (max - min) * prog / 1000.0;
                    v = Math.round(v / p.step) * p.step;
                    vals.put(p.name, v);
                    lock[0] = true;
                    num.setText(EelParams.fmt(v));
                    num.setSelection(num.getText().length());
                    lock[0] = false;
                    refresh.run();
                    if (onChange[0] != null) onChange[0].run();
                }

                @Override public void onStartTrackingTouch(SeekBar sb) {
                }

                @Override public void onStopTrackingTouch(SeekBar sb) {
                    // 松手即应用（P0-b）：面板不关，后台写回 + 重新编译挂载
                    dirty[0] = true;
                    DevBridge.uiRelease(eel.getName(), changedCount(params, vals));
                    if (kick[0] != null) kick[0].run();
                }
            });

            num.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {
                }

                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                }

                @Override
                public void afterTextChanged(Editable e) {
                    if (lock[0]) return;
                    String t = e.toString().trim();
                    if (t.isEmpty() || t.equals("-") || t.equals("+") || t.equals(".")) return;
                    double v;
                    try {
                        v = Double.parseDouble(t);
                    } catch (NumberFormatException ex) {
                        return;
                    }
                    vals.put(p.name, v);
                    lock[0] = true;
                    bar.setProgress(toProgress(v, min, max));
                    lock[0] = false;
                    refresh.run();
                    if (onChange[0] != null) onChange[0].run();
                    dirty[0] = true;
                    if (kick[0] != null) kick[0].run();
                }
            });
        }

        refresh.run();

        // 改动计数 + 徽标：每次值变化都刷一次（69 行只是比较数字，开销可忽略）
        onChange[0] = () -> {
            int n = 0;
            for (Row r : rowList) {
                boolean ch = r.changed();
                r.badge.setVisibility(ch ? View.VISIBLE : View.GONE);
                if (ch) n++;
            }
            if (n == 0) {
                counter.setVisibility(View.GONE);
            } else {
                counter.setVisibility(View.VISIBLE);
                counter.setText("已修改 " + n + " 项 · 点击全部复位");
            }
            if (snap[0] != null) snap[0].run();
        };
        onChange[0].run();

        counter.setOnClickListener(v -> {
            for (Row r : rowList) {
                vals.put(r.p.name, r.p.value);
                syncRow(r);
            }
            refresh.run();
            onChange[0].run();
            Haptics.tick(v, false);
            dirty[0] = true;
            if (kick[0] != null) kick[0].run();
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable e) {
                applyFilter(e.toString(), rowList);
                scroll.scrollTo(0, 0);      // 过滤后回到列表顶部，避免停在空白处
                if (snap[0] != null) snap[0].run();
            }
        });

        // 底部：状态行 / 取消 / 保存并重编译
        final TextView status = new TextView(act);
        status.setTextColor(Themes.color(act, R.attr.x_text_3));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        status.setVisibility(View.GONE);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Themes.dp(act, 8);
        root.addView(status, stLp);

        final LinearLayout actionRow = new LinearLayout(act);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = Themes.dp(act, 12);
        root.addView(actionRow, actLp);

        TextView cancel = new TextView(act);
        cancel.setText(act.getString(R.string.ed_cancel));
        cancel.setTextColor(Themes.color(act, R.attr.x_text_2));
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cancel.setGravity(Gravity.CENTER);
        if (paper) {
            cancel.setTypeface(Themes.cjkDisplay(act));
            cancel.setLetterSpacing(.05f);
        }
        cancel.setBackgroundResource(Themes.drawable(act, R.attr.x_ghost_bg));
        cancel.setPadding(0, Themes.dp(act, 11), 0, Themes.dp(act, 11));
        Motion.pressable(cancel, .97f);
        cancel.setOnClickListener(v -> d.dismiss());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.rightMargin = Themes.dp(act, 8);
        actionRow.addView(cancel, clp);

        final TextView save = new TextView(act);
        save.setText(act.getString(R.string.pv_save));
        save.setTextColor(Themes.color(act, R.attr.x_cta_text_off));
        save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        save.setTypeface(Themes.cjkDisplay(act));
        if (paper) save.setLetterSpacing(.04f);
        save.setGravity(Gravity.CENTER);
        save.setBackgroundResource(Themes.drawable(act, R.attr.x_cta_bg));
        save.setPadding(0, Themes.dp(act, 11), 0, Themes.dp(act, 11));
        final boolean[] busy = {false};
        final Runnable[] applyNow = new Runnable[1];
        applyNow[0] = () -> {
            if (!dirty[0] || !d.isShowing()) return;
            if (busy[0]) {
                // 上一次还在写盘/转译：等它结束后再补一次，避免丢改动
                ui.postDelayed(applyNow[0], 120);
                return;
            }
            dirty[0] = false;
            // 自动应用也必须重挂载：只重写 .eel/.c 的话，正在跑的链还是旧代码（P0-b 的核心）
            applyAsync(act, eel, params, vals, status, save, busy, () -> {
                if (onSaved != null) onSaved.run();
            });
        };
        kick[0] = () -> {
            ui.removeCallbacks(applyNow[0]);
            ui.postDelayed(applyNow[0], 250);
        };

        Motion.pressable(save, .97f);
        save.setOnClickListener(v -> {
            ui.removeCallbacks(applyNow[0]);
            dirty[0] = false;
            applyAsync(act, eel, params, vals, status, save, busy, () -> {
                d.dismiss();
                if (onSaved != null) onSaved.run();
            });
        });
        actionRow.addView(save, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));

        snap[0] = () -> {
            int visible = 0;
            java.util.List<SnapItem> items = new java.util.ArrayList<>(rowList.size());
            for (Row r : rowList) {
                if (r.block.getVisibility() == View.VISIBLE) visible++;
                items.add(new SnapItem(r.p.name, r.now(), r.p.value));
            }
            int imeTop = 0, saveBottom = 0;
            try {
                android.graphics.Rect fr = new android.graphics.Rect();
                root.getWindowVisibleDisplayFrame(fr);
                imeTop = fr.bottom;
                int[] loc = new int[2];
                save.getLocationOnScreen(loc);
                saveBottom = loc[1] + save.getHeight();
            } catch (Throwable ignored) {
            }
            LIVE = new Snap(params.size(), visible, changedCount(params, vals),
                    imeTop, saveBottom, items);
        };
        snap[0].run();

        d.setOnDismissListener(x -> LIVE = null);
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            if (snap[0] != null) snap[0].run();
        });

        d.setOnShowListener(x -> {
            Window w = d.getWindow();
            if (w == null) return;
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(paper ? .48f : .62f);
            w.setGravity(Gravity.BOTTOM);
            int sheetW = Math.min(act.getResources().getDisplayMetrics().widthPixels
                            - Themes.dp(act, 16),
                    act.getResources().getDimensionPixelSize(R.dimen.x_sheet_max));
            w.setLayout(sheetW, (int) (act.getResources().getDisplayMetrics().heightPixels * .92f));
            w.setFormat(PixelFormat.TRANSLUCENT);
            // 面板一打开就弹键盘会挡住参数列表（搜索框是第一个可输入控件）
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        });
        Window dw = d.getWindow();
        if (dw != null) dw.setGravity(Gravity.BOTTOM);
        root.setTranslationY(Themes.dp(act, 90));
        d.show();
        root.animate().translationY(0f).setDuration(360)
                .setInterpolator(new android.view.animation.PathInterpolator(.3f, .8f, .2f, 1f))
                .start();
    }

    /**
     * 写回 + 重新转译放后台线程（P0-a/P0-b）：UI 线程只负责改数字和刷新曲线。
     * 冷态转译在 PC 上约 200 ms，真机上同步跑会把面板拖住。
     */
    private static void applyAsync(final Activity act, final File eel,
                                   final List<EelParams.P> params, final Map<String, Double> vals,
                                   final TextView status, final TextView save,
                                   final boolean[] busy, final Runnable onDone) {
        if (busy[0]) return;
        busy[0] = true;
        final String idle = act.getString(R.string.pv_save);
        save.setEnabled(false);
        save.setText("保存中…");
        status.setVisibility(View.VISIBLE);
        status.setText("正在写回脚本并重新转译…");

        final Map<String, Double> snap = new LinkedHashMap<>(vals);
        new Thread(() -> {
            boolean ok = true;
            String msg;
            long ms;
            long t0 = System.nanoTime();
            try {
                String wrote = EelParams.apply(eel, params, snap);
                // 强制重转：参数刚被本进程改写，缓存的时间戳判据不可靠
                String rebuilt = ScriptStore.rebuild(act, eel, true);
                msg = wrote + " · " + rebuilt;
            } catch (Throwable t) {
                ok = false;
                msg = "保存失败：" + t.getMessage();
            }
            ms = (System.nanoTime() - t0) / 1_000_000L;
            final boolean fok = ok;
            final String fm = msg;
            final long fms = ms;
            act.runOnUiThread(() -> {
                busy[0] = false;
                save.setEnabled(true);
                save.setText(idle);
                if (!fok) {
                    Haptics.reject(save);
                    status.setText(fm);
                    Toast.makeText(act, fm, Toast.LENGTH_LONG).show();
                    return;
                }
                Haptics.settle(save);
                status.setText("已应用 · " + fm);
                DevBridge.uiApplied(eel.getName(), changedCount(params, snap), fms);
                if (onDone != null) onDone.run();
            });
        }, "x176-param-save").start();
    }

    /** 当前值与脚本原值不同的参数个数（面板计数、debug 事件共用）。 */
    private static int changedCount(List<EelParams.P> params, Map<String, Double> vals) {
        int n = 0;
        for (EelParams.P p : params) {
            Double v = vals.get(p.name);
            if (v != null && Math.abs(v - p.value) > 1e-12) n++;
        }
        return n;
    }

    /** 让滑条与数字框跟上 vals（复位后用），全程持锁避免回调递归。 */
    private static void syncRow(Row r) {
        r.lock[0] = true;
        r.num.setText(EelParams.fmt(r.now()));
        r.bar.setProgress(toProgress(r.now(), r.p.min, r.p.max));
        r.lock[0] = false;
    }

    /** 名称或注释包含关键字才显示；空串 = 全部显示。 */
    private static void applyFilter(String q, List<Row> list) {
        String s = q == null ? "" : q.trim().toLowerCase(Locale.US);
        for (Row r : list) {
            String name = r.p.name == null ? "" : r.p.name.toLowerCase(Locale.US);
            String cm = r.p.comment == null ? "" : r.p.comment.toLowerCase(Locale.US);
            boolean hit = s.isEmpty() || name.contains(s) || cm.contains(s);
            r.block.setVisibility(hit ? View.VISIBLE : View.GONE);
            r.divider.setVisibility(hit ? View.VISIBLE : View.GONE);
        }
    }

    /** 一行参数：视图 + 原值 + 当前值来源，复位/搜索/计数共用。 */
    private static final class Row {
        final EelParams.P p;
        final View block;
        final View divider;
        final TextView badge;
        final SeekBar bar;
        final EditText num;
        final boolean[] lock;
        final Map<String, Double> vals;

        Row(EelParams.P p, View block, View divider, TextView badge, SeekBar bar, EditText num,
            boolean[] lock, Map<String, Double> vals) {
            this.p = p;
            this.block = block;
            this.divider = divider;
            this.badge = badge;
            this.bar = bar;
            this.num = num;
            this.lock = lock;
            this.vals = vals;
        }

        double now() {
            Double v = vals.get(p.name);
            return v == null ? p.value : v;
        }

        boolean changed() {
            return Math.abs(now() - p.value) > 1e-12;
        }
    }

    private static int toProgress(double v, double min, double max) {
        if (max <= min) return 0;
        double t = (v - min) / (max - min);
        if (t < 0) t = 0;
        if (t > 1) t = 1;
        return (int) Math.round(t * 1000);
    }

    /** 「调音行为」文字版：每个节点一行，让用户知道自己在动哪一段。 */
    static String behaviorText(List<EelParams.Band> bands, Map<String, Double> vals,
                               double outGain) {
        StringBuilder sb = new StringBuilder();
        for (EelParams.Band b : bands) {
            double f0 = EelParams.Eval.run(b.freqExpr, vals);
            double g = EelParams.Eval.run(b.gainExpr, vals);
            double midW = EelParams.Eval.run(b.midExpr, vals);
            double sideW = EelParams.Eval.run(b.sideExpr, vals);
            if (Double.isNaN(f0) || Double.isNaN(g)) continue;
            if (Double.isNaN(midW)) midW = 1.0;
            if (Double.isNaN(sideW)) sideW = 0.0;
            if (sb.length() > 0) sb.append('\n');
            sb.append(freq(f0)).append("  ").append(typeName(b.type)).append("  ")
                    .append(String.format(Locale.US, "%+.2f dB", g * midW));
            if (Math.abs(sideW - midW) > 1e-6 && Math.abs(sideW) > 1e-9) {
                sb.append(String.format(Locale.US, "（侧 %+.2f）", g * sideW));
            }
            if (!b.gainExpr.trim().matches("[-+\\d. ]+")) {
                sb.append("  ← ").append(b.gainExpr.trim());
            }
        }
        if (Math.abs(outGain) > 1e-9) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("输出增益  ").append(String.format(Locale.US, "%+.2f dB", outGain));
        }
        if (sb.length() == 0) return "（该脚本没有可解析的 EQ 节点）";
        return sb.toString();
    }

    private static String freq(double f) {
        if (f >= 1000) return String.format(Locale.US, "%.1fk", f / 1000.0);
        return String.format(Locale.US, "%.0fHz", f);
    }

    private static String typeName(String t) {
        if (t.contains("LP")) return "低架";
        if (t.contains("HP")) return "高通";
        if (t.contains("HI") || t.contains("HIGH")) return "高架";
        if (t.contains("SHELF")) return "搁架";
        return "钟形";
    }
}
