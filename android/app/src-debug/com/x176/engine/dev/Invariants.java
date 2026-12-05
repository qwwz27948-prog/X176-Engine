package com.x176.engine.dev;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import com.x176.engine.CaptureService;
import com.x176.engine.R;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 控制面 P1-b：九条全局不变量（I1–I7、I9、I12），仅 -Dev 包。
 *
 * <p>契约见 tools/device/DATA_CONTRACT.md v6 的 `invariants` 节，判据见
 * tools/device/CONTROL_MATRIX.md 第八节。设计上把「判定」和「读数」拆开：
 * <ul>
 *   <li>{@link #evaluate} 是纯函数，只吃 {@link Facts}，PC 上可以直接构造假数据跑正反用例；</li>
 *   <li>{@link #collect} 从真实视图树填 Facts，只在设备上走。</li>
 * </ul>
 *
 * <p>任何一项读不到（view 为空、getBackground 为 null、prefs 缺失）都返回 ok:false 并写明原因，
 * 不做静默跳过——跳过的不变量等于没有。
 */
public final class Invariants {

    /** 读不到的哨兵值。整数用 MIN_VALUE，布尔/字符串用 null。 */
    private static final int MISS = Integer.MIN_VALUE;

    public static final class Facts {
        // I1 控件 ↔ 引擎参数
        public int sbGain = MISS, sbDelay = MISS, sbMix = MISS;
        public Boolean cbMute;
        public int engGain = MISS, engDelay = MISS, engMix = MISS;
        public Boolean engMute;

        // I2 按钮文案 ↔ 引擎状态
        public Boolean labelIsStop;      // 文案 == btn_stop
        public Boolean engineActive;

        // I3 script_detail 高度（折叠态不可见，不检查高度）
        public Boolean detailShown;      // null = view 不在布局里；false = 折叠；true = 展开可见
        public int detailH = MISS, detailMeasuredH = MISS;

        // I4 每张卡：背景 bounds 高 == 视图高
        public final List<String> cardNames = new ArrayList<>();
        public final List<Integer> cardH = new ArrayList<>();
        public final List<Integer> cardBgH = new ArrayList<>();

        // I5 诊断行数
        public int statsMaxLines = MISS;
        public Boolean diagOpen;

        // I6 脚本名
        public String scriptLabel;
        public String scriptName;

        // I7 预设选中
        public int chipCount = MISS, chipSelCount = MISS;
        public String chipSelTag;        // 选中 chip 的 tag（预设名）
        public String presetName;        // prefs.preset_name，"" 表示无预设

        // I9 前台通知
        public Boolean notifPresent;

        // I12 命中区
        public int targetW = MISS, targetH = MISS, hitMinPx = MISS;
    }

    public static final class Item {
        public final String id;
        public final boolean ok;
        public final String detail;

        Item(String id, boolean ok, String detail) {
            this.id = id;
            this.ok = ok;
            this.detail = detail;
        }

        Json.Obj json() {
            return new Json.Obj().put("id", id).put("ok", ok).put("detail", detail == null ? "" : detail);
        }
    }

    private Invariants() {
    }

    // ------------------------------------------------------------------ 判定（纯函数）

    public static List<Item> evaluate(Facts f, String targetId) {
        List<Item> out = new ArrayList<>(9);
        out.add(i1(f));
        out.add(i2(f));
        out.add(i3(f));
        out.add(i4(f));
        out.add(i5(f));
        out.add(i6(f));
        out.add(i7(f));
        out.add(i9(f));
        out.add(i12(f, targetId));
        return out;
    }

    private static Item i1(Facts f) {
        if (f.sbGain == MISS || f.engGain == MISS || f.sbDelay == MISS || f.engDelay == MISS
                || f.sbMix == MISS || f.engMix == MISS || f.cbMute == null || f.engMute == null) {
            return bad("I1", "读数缺失（sb=" + f.sbGain + "/" + f.sbDelay + "/" + f.sbMix
                    + " eng=" + f.engGain + "/" + f.engDelay + "/" + f.engMix + "）");
        }
        boolean ok = f.sbGain == f.engGain && f.sbDelay == f.engDelay && f.sbMix == f.engMix
                && f.cbMute.equals(f.engMute);
        String d = "gain " + f.sbGain + "→" + f.engGain + " · delay " + f.sbDelay + "→" + f.engDelay
                + " · mix " + f.sbMix + "→" + f.engMix + " · mute " + f.cbMute + "→" + f.engMute;
        return new Item("I1", ok, d);
    }

    private static Item i2(Facts f) {
        if (f.labelIsStop == null || f.engineActive == null) {
            return bad("I2", "读数缺失（label/active 为空）");
        }
        // 运行中按钮显示「暂停」，停机显示「启用」
        boolean ok = f.labelIsStop == f.engineActive;
        return new Item("I2", ok, "label=" + (f.labelIsStop ? "暂停" : "启用")
                + " active=" + f.engineActive);
    }

    private static Item i3(Facts f) {
        if (f.detailShown == null) {
            return bad("I3", "读数缺失（script_detail 不在布局里）");
        }
        if (!f.detailShown) {
            // 折叠是正常状态（默认就是折叠），此时没有高度可比，写清楚而不是假装通过
            return new Item("I3", true, "折叠态（不可见，不检查高度）");
        }
        if (f.detailH == MISS || f.detailMeasuredH == MISS) {
            return bad("I3", "读数缺失（script_detail 可见但测量失败）");
        }
        int diff = Math.abs(f.detailH - f.detailMeasuredH);
        return new Item("I3", diff <= 1,
                "h=" + f.detailH + "px measuredH=" + f.detailMeasuredH + "px diff=" + diff + "px");
    }

    private static Item i4(Facts f) {
        if (f.cardNames.isEmpty()) {
            return bad("I4", "没有可检查的卡片");
        }
        StringBuilder d = new StringBuilder();
        boolean ok = true;
        for (int i = 0; i < f.cardNames.size(); i++) {
            int vh = f.cardH.get(i);
            int bh = f.cardBgH.get(i);
            boolean one = vh != MISS && bh != MISS && Math.abs(vh - bh) <= 1;
            if (!one) ok = false;
            if (d.length() > 0) d.append(" · ");
            d.append(f.cardNames.get(i)).append(" h=").append(vh)
                    .append(" bg=").append(bh == MISS ? "null" : String.valueOf(bh));
        }
        return new Item("I4", ok, d.toString());
    }

    private static Item i5(Facts f) {
        if (f.statsMaxLines == MISS || f.diagOpen == null) {
            return bad("I5", "读数缺失（tv_stats / diag_open）");
        }
        int want = f.diagOpen ? 8 : 1;
        return new Item("I5", f.statsMaxLines == want,
                "maxLines=" + f.statsMaxLines + " want=" + want + "（diag_open=" + f.diagOpen + "）");
    }

    private static Item i6(Facts f) {
        if (f.scriptLabel == null || f.scriptName == null) {
            return bad("I6", "读数缺失（tv_script_name / state.script.name）");
        }
        boolean same = f.scriptLabel.equals(f.scriptName);
        String note = "";
        // 内置脚本两套叫法：UI 用资源名「X176 Warm Body」，state.script.name 用
        // ScriptManager.activeName() 的「内置 X176 Warm Body」。同一脚本，前缀归一后再比。
        if (!same && f.scriptName.startsWith("内置 ")
                && f.scriptLabel.equals(f.scriptName.substring("内置 ".length()))) {
            same = true;
            note = "（内置前缀归一）";
        }
        return new Item("I6", same,
                "label=「" + f.scriptLabel + "」state=「" + f.scriptName + "」" + note);
    }

    private static Item i7(Facts f) {
        if (f.chipCount == MISS || f.chipSelCount == MISS) {
            return bad("I7", "读数缺失（chip_row）");
        }
        if (f.chipSelCount > 1) {
            return new Item("I7", false, "同时选中 " + f.chipSelCount + " 个 chip");
        }
        boolean hasPreset = f.presetName != null && !f.presetName.isEmpty();
        // 预设名与选中态必须一一对应：手动态 0 个，预设态恰好 1 个
        if (hasPreset != (f.chipSelCount == 1)) {
            return new Item("I7", false, "preset_name=「" + f.presetName + "」但选中 "
                    + f.chipSelCount + " 个 chip");
        }
        if (hasPreset && !f.presetName.equals(f.chipSelTag)) {
            return new Item("I7", false, "选中的 chip 是「" + f.chipSelTag
                    + "」，prefs 记的是「" + f.presetName + "」");
        }
        return new Item("I7", true, hasPreset ? "选中「" + f.presetName + "」"
                : "无选中（手动态）· " + f.chipCount + " 个 chip");
    }

    private static Item i9(Facts f) {
        if (f.notifPresent == null || f.engineActive == null) {
            return bad("I9", "读数缺失（通知 / active）");
        }
        boolean ok = f.notifPresent == f.engineActive;
        return new Item("I9", ok, "notif=" + f.notifPresent + " active=" + f.engineActive);
    }

    private static Item i12(Facts f, String targetId) {
        if (f.targetW == MISS || f.targetH == MISS || f.hitMinPx == MISS) {
            return bad("I12", "读数缺失（" + (targetId == null ? "?" : targetId) + "）");
        }
        boolean ok = f.targetW >= f.hitMinPx && f.targetH >= f.hitMinPx;
        return new Item("I12", ok, (targetId == null ? "?" : targetId)
                + " " + f.targetW + "×" + f.targetH + "px ≥ " + f.hitMinPx + "px");
    }

    private static Item bad(String id, String why) {
        return new Item(id, false, why);
    }

    // ------------------------------------------------------------------ 读数（设备侧）

    public static Facts collect(Activity act, String targetId, String stateScriptName) {
        Facts f = new Facts();
        if (act == null) return f;
        SharedPreferences p = act.getSharedPreferences("x176", 0);

        // I1
        SeekBar g = act.findViewById(R.id.sb_gain);
        SeekBar d = act.findViewById(R.id.sb_delay);
        SeekBar m = act.findViewById(R.id.sb_mix);
        Switch mute = act.findViewById(R.id.cb_mute);
        if (g != null) f.sbGain = g.getProgress();
        if (d != null) f.sbDelay = d.getProgress();
        if (m != null) f.sbMix = m.getProgress();
        if (mute != null) f.cbMute = mute.isChecked();
        f.engGain = CaptureService.gainDb;
        f.engDelay = CaptureService.delayMs;
        f.engMix = CaptureService.mix;
        f.engMute = CaptureService.muteOriginal;

        // I2
        TextView toggle = act.findViewById(R.id.btn_toggle_label);
        if (toggle != null && toggle.getText() != null) {
            f.labelIsStop = act.getString(R.string.btn_stop).contentEquals(toggle.getText());
        }
        f.engineActive = CaptureService.active;

        // I3
        View detail = act.findViewById(R.id.script_detail);
        if (detail != null) {
            f.detailShown = detail.getVisibility() == View.VISIBLE;
            if (f.detailShown) {
                f.detailH = detail.getHeight();
                int w = detail.getWidth();
                if (w <= 0) w = act.getResources().getDisplayMetrics().widthPixels;
                detail.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                f.detailMeasuredH = detail.getMeasuredHeight();
                detail.requestLayout();      // 让下一次 layout 用真实约束重算
            }
        }

        // I4
        int[] cardIds = {R.id.card_tune, R.id.card_level, R.id.card_diag, R.id.row_script};
        String[] cardLabel = {"card_tune", "card_level", "card_diag", "row_script"};
        for (int i = 0; i < cardIds.length; i++) {
            View c = act.findViewById(cardIds[i]);
            if (c == null || c.getVisibility() != View.VISIBLE) continue;
            f.cardNames.add(cardLabel[i]);
            f.cardH.add(c.getHeight());
            Drawable bg = c.getBackground();
            f.cardBgH.add(bg == null ? MISS : bg.getBounds().height());
        }

        // I5
        TextView stats = act.findViewById(R.id.tv_stats);
        if (stats != null) f.statsMaxLines = stats.getMaxLines();
        f.diagOpen = p.getBoolean("diag_open", false);

        // I6
        TextView name = act.findViewById(R.id.tv_script_name);
        if (name != null && name.getText() != null) f.scriptLabel = name.getText().toString();
        f.scriptName = stateScriptName;

        // I7
        LinearLayout row = act.findViewById(R.id.chip_row);
        if (row != null) {
            f.chipCount = row.getChildCount();
            f.chipSelCount = 0;
            for (int i = 0; i < row.getChildCount(); i++) {
                View v = row.getChildAt(i);
                if (!v.isSelected()) continue;
                f.chipSelCount++;
                Object tag = v.getTag();
                if (tag instanceof String) f.chipSelTag = (String) tag;
            }
        }
        f.presetName = p.getString("preset_name", "");

        // I9
        NotificationManager nm = (NotificationManager) act.getSystemService(Activity.NOTIFICATION_SERVICE);
        if (nm != null) {
            int n = nm.getActiveNotifications() == null ? 0 : nm.getActiveNotifications().length;
            f.notifPresent = n > 0;
        }

        // I12：与 UiDriver 共用同一份 id 白名单，避免两处各写一半
        if (targetId != null && !targetId.isEmpty()) {
            int rid = UiDriver.ridOf(targetId);
            if (rid != 0) {
                View t = act.findViewById(rid);
                if (t != null) {
                    f.targetW = t.getWidth();
                    f.targetH = t.getHeight();
                }
            }
        }
        f.hitMinPx = act.getResources().getDimensionPixelSize(R.dimen.x_hit_min);
        return f;
    }

    // ------------------------------------------------------------------ 序列化

    public static Json.Arr toJson(List<Item> items) {
        Json.Arr a = new Json.Arr();
        if (items == null) return a;
        for (Item it : items) a.add(it.json());
        return a;
    }

    public static boolean allOk(List<Item> items) {
        if (items == null) return false;
        for (Item it : items) if (!it.ok) return false;
        return true;
    }

    /** 第一条失败的 id + detail，给响应顶层 error 用。 */
    public static String firstFailure(List<Item> items) {
        if (items == null) return "invariants 为空";
        for (Item it : items) if (!it.ok) return it.id + ": " + it.detail;
        return "";
    }

    static List<Item> none() {
        return Collections.emptyList();
    }
}
