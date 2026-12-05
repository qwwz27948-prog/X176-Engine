package com.x176.engine;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * B 方案：脚本动作菜单（底部纸面 sheet）。
 *
 * <p>替换原来的 AlertDialog 列表：标题用 C02 小薇，条目是「图标 + 名称 + 说明」，
 * 主操作左侧有 2dp 强调线；危险项用主题 danger 色。纸页 / 书页工程都从 ?attr 取色。
 */
final class ActionSheet {

    interface OnPick {
        void pick(int which);
    }

    private ActionSheet() {
    }

    static void show(final Activity act, String title, String subtitle,
                     String[] labels, String[] subs, int[] icons,
                     int primary, int danger, final OnPick cb) {
        final Dialog d = new Dialog(act, Themes.sheetStyle(act));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = act.getLayoutInflater().inflate(R.layout.x_sheet_actions, null);
        d.setContentView(root);
        final int padH = Themes.dp(act, 15), padT = Themes.dp(act, 8), padB = Themes.dp(act, 10);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(padH, padT, padH, padB + Themes.navBottom(insets));
            return insets;
        });

        final boolean paper = Themes.isPaper(act);
        TextView tvTitle = root.findViewById(R.id.action_title);
        tvTitle.setText(title);
        if (paper) tvTitle.setTypeface(Themes.cjkDisplay(act));
        TextView tvSub = root.findViewById(R.id.action_subtitle);
        tvSub.setText(subtitle == null ? "" : subtitle);
        tvSub.setTypeface(Themes.mono(act));
        tvSub.setLetterSpacing(.05f);
        if (subtitle == null || subtitle.isEmpty()) tvSub.setVisibility(View.GONE);

        LinearLayout menu = root.findViewById(R.id.action_menu);
        final LinearLayout[] rows = new LinearLayout[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final LinearLayout item = (LinearLayout) act.getLayoutInflater()
                    .inflate(R.layout.x_sheet_action_item, menu, false);
            LinearLayout line = item.findViewById(R.id.action_row);
            TextView label = item.findViewById(R.id.action_label);
            TextView sub = item.findViewById(R.id.action_sub);
            ImageView icon = item.findViewById(R.id.action_icon);
            ImageView chev = item.findViewById(R.id.action_chev);
            View bar = item.findViewById(R.id.action_bar);
            View divider = item.findViewById(R.id.action_divider);

            label.setText(labels[i]);
            sub.setText(subs[i]);
            sub.setTypeface(Themes.mono(act));
            sub.setLetterSpacing(.03f);
            icon.setImageResource(icons[i]);

            int tint = i == danger ? act.getColor(R.color.x_danger)
                    : Themes.color(act, i == primary ? R.attr.x_accent : R.attr.x_text_3);
            icon.setImageTintList(ColorStateList.valueOf(tint));

            if (i == primary) {
                label.setTextColor(Themes.color(act, R.attr.x_text));
                bar.setVisibility(View.VISIBLE);
                chev.setVisibility(View.VISIBLE);
                chev.setImageTintList(ColorStateList.valueOf(
                        Themes.color(act, R.attr.x_accent)));
                line.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(Themes.color(act, R.attr.x_ripple)),
                        new ColorDrawable(Themes.color(act, R.attr.x_chip)), null));
            }
            if (i == danger) {
                label.setTextColor(act.getColor(R.color.x_danger));
                icon.setImageTintList(ColorStateList.valueOf(act.getColor(R.color.x_danger)));
            }
            divider.setVisibility(i == labels.length - 1 ? View.GONE : View.VISIBLE);

            final int which = i;
            line.setOnClickListener(v -> {
                Haptics.tick(v, false);
                v.postDelayed(() -> {
                    if (!d.isShowing()) return;
                    d.dismiss();
                    if (cb != null) cb.pick(which);
                }, 90);
            });
            menu.addView(item);
            rows[i] = item;
        }

        View grip = root.findViewById(R.id.action_grip);
        grip.setOnClickListener(v -> d.dismiss());
        TextView cancel = root.findViewById(R.id.action_cancel);
        if (paper) cancel.setTypeface(Themes.mono(act));
        Motion.pressable(grip, .99f);
        cancel.setOnClickListener(v -> d.dismiss());

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(.52f);
            w.setFormat(PixelFormat.TRANSLUCENT);
            int width = Math.min(act.getResources().getDisplayMetrics().widthPixels
                            - Themes.dp(act, 16),
                    act.getResources().getDimensionPixelSize(R.dimen.x_sheet_max));
            w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);

        // 滑入：面板 72dp 起，条目 60ms 错峰
        root.setTranslationY(Themes.dp(act, 72));
        for (int i = 0; i < rows.length; i++) {
            rows[i].setAlpha(0f);
            rows[i].setTranslationY(Themes.dp(act, 12));
        }
        cancel.setAlpha(0f);
        d.show();
        if (w != null) w.setGravity(Gravity.BOTTOM);

        root.animate().translationY(0f).setDuration(360)
                .setInterpolator(new android.view.animation.PathInterpolator(.3f, .8f, .2f, 1f))
                .start();
        for (int i = 0; i < rows.length; i++) {
            rows[i].animate().alpha(1f).translationY(0f)
                    .setStartDelay(50 + i * 40L).setDuration(300)
                    .setInterpolator(new android.view.animation.PathInterpolator(.3f, .8f, .2f, 1f))
                    .start();
        }
        cancel.animate().alpha(1f).setStartDelay(50 + rows.length * 40L)
                .setDuration(260).start();
    }
}
