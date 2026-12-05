package com.x176.engine.dev;

import android.app.Activity;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.EditText;
import android.widget.SeekBar;

import com.x176.engine.R;

import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 控制面 P1-a：把命令变成与手指等价的触摸序列（仅 -Dev 包）。
 *
 * <p>契约见 tools/device/DATA_CONTRACT.md v6：
 * <ul>
 *   <li>全部在主线程执行；调用线程（DevChannel loop）用 latch 等结果。</li>
 *   <li>click / long / double / drag / swipe 派发真实 MotionEvent，不调 performClick 伪造。</li>
 *   <li>长按、双击阈值取 ViewConfiguration，不写死。</li>
 *   <li>id 白名单来自 CONTROL_MATRIX.md，静态 switch 解析，不做反射。</li>
 *   <li>结束等 idle：连续 3 帧无绘制 + 主线程队列空闲；2 s 超时 -&gt; UI_TIMEOUT。</li>
 * </ul>
 */
public final class UiDriver {

    public static final String ID_NOT_FOUND = "ID_NOT_FOUND";
    public static final String NOT_INTERACTIVE = "NOT_INTERACTIVE";
    public static final String OP_UNSUPPORTED = "OP_UNSUPPORTED";
    public static final String UI_TIMEOUT = "UI_TIMEOUT";
    public static final String MAIN_THREAD_BLOCKED = "MAIN_THREAD_BLOCKED";

    /** idle 屏障：连续 3 帧无绘制 + 队列空闲。 */
    private static final long IDLE_TIMEOUT_MS = 2000L;
    private static final int QUIET_FRAMES = 3;
    /** 动作序列本身可能很长（drag holdMs），latch 只做兜底。 */
    private static final long LATCH_TIMEOUT_MS = 12000L;

    public static final class Result {
        public volatile boolean ok = true;
        public volatile String error;
        public final String id;
        public final String op;
        public long durationMs;
        public int from = Integer.MIN_VALUE;
        public int to = Integer.MIN_VALUE;
        public volatile String detail = "";

        public Result(String id, String op) {
            this.id = id;
            this.op = op;
        }

        public String json() {
            Json.Obj a = new Json.Obj().put("id", id).put("op", op);
            if (from != Integer.MIN_VALUE) a.put("from", from);
            if (to != Integer.MIN_VALUE) a.put("to", to);
            if (detail != null && !detail.isEmpty()) a.put("detail", detail);
            return a.end();
        }
    }

    private UiDriver() {
    }

    public static Result act(Activity act, JSONObject args, Handler main) {
        final String id = args.optString("id", "");
        final String op = args.optString("op", "");
        final Result r = new Result(id, op);

        if (act == null) {
            fail(r, NOT_INTERACTIVE, "没有前台 Activity");
            return r;
        }
        final int rid = ridOf(id);
        if (rid == 0) {
            fail(r, ID_NOT_FOUND, "不在 CONTROL_MATRIX 白名单：" + id);
            return r;
        }
        if (!knownOp(op)) {
            fail(r, OP_UNSUPPORTED, "未知 op：" + op);
            return r;
        }

        final CountDownLatch done = new CountDownLatch(1);
        final long t0 = SystemClock.elapsedRealtime();
        main.post(() -> {
            try {
                View v = act.findViewById(rid);
                if (v == null) {
                    // 对话框控件在独立 Window，Activity.findViewById 看不到
                    fail(r, NOT_INTERACTIVE, "当前 Activity 窗口内找不到 " + id
                            + "（若在对话框里，需要窗口注册能力，见 P1-b）");
                    done.countDown();
                    return;
                }
                if (!v.isShown() || !v.isEnabled() || v.getWidth() <= 0 || v.getHeight() <= 0) {
                    fail(r, NOT_INTERACTIVE, id + " 不可交互（shown=" + v.isShown()
                            + " enabled=" + v.isEnabled() + " w=" + v.getWidth()
                            + " h=" + v.getHeight() + "）");
                    done.countDown();
                    return;
                }
                switch (op) {
                    case "click":
                        click(v, r, done, main);
                        break;
                    case "long":
                        longPress(v, r, done, main);
                        break;
                    case "double":
                        doubleTap(v, r, done, main);
                        break;
                    case "slider":
                        slider(v, args, r, done, main);
                        break;
                    case "drag":
                        drag(v, args, r, done, main);
                        break;
                    case "swipe":
                        swipe(v, args, r, done, main);
                        break;
                    case "text":
                        text(v, args, r, done, main);
                        break;
                    default:
                        fail(r, OP_UNSUPPORTED, "未知 op：" + op);
                        done.countDown();
                }
            } catch (Throwable t) {
                fail(r, OP_UNSUPPORTED, String.valueOf(t));
                done.countDown();
            }
        });

        try {
            if (!done.await(LATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                fail(r, MAIN_THREAD_BLOCKED, LATCH_TIMEOUT_MS + " ms 内主线程没有完成动作");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(r, MAIN_THREAD_BLOCKED, "等待被中断");
        }
        r.durationMs = SystemClock.elapsedRealtime() - t0;
        return r;
    }

    // ------------------------------------------------------------------ 七个 op

    private static void click(final View v, final Result r, final CountDownLatch done,
                              final Handler main) {
        final long down = SystemClock.uptimeMillis();
        send(v, MotionEvent.ACTION_DOWN, down, down, cx(v), cy(v));
        main.postDelayed(() -> {
            send(v, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), cx(v), cy(v));
            awaitIdle(v, r, done);
        }, 40);
    }

    private static void longPress(final View v, final Result r, final CountDownLatch done,
                                  final Handler main) {
        final int hold = ViewConfiguration.getLongPressTimeout() + 50;
        final long down = SystemClock.uptimeMillis();
        send(v, MotionEvent.ACTION_DOWN, down, down, cx(v), cy(v));
        main.postDelayed(() -> {
            send(v, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), cx(v), cy(v));
            r.detail = "hold=" + hold + "ms";
            awaitIdle(v, r, done);
        }, hold);
    }

    private static void doubleTap(final View v, final Result r, final CountDownLatch done,
                                  final Handler main) {
        final long gap = Math.max(40, Math.min(120, ViewConfiguration.getDoubleTapTimeout() / 2));
        final float x = cx(v);
        final float y = cy(v);
        final long d1 = SystemClock.uptimeMillis();
        send(v, MotionEvent.ACTION_DOWN, d1, d1, x, y);
        main.postDelayed(() -> {
            long t = SystemClock.uptimeMillis();
            send(v, MotionEvent.ACTION_UP, d1, t, x, y);
            main.postDelayed(() -> {
                long d2 = SystemClock.uptimeMillis();
                send(v, MotionEvent.ACTION_DOWN, d2, d2, x, y);
                main.postDelayed(() -> {
                    send(v, MotionEvent.ACTION_UP, d2, SystemClock.uptimeMillis(), x, y);
                    r.detail = "gap=" + gap + "ms limit=" + ViewConfiguration.getDoubleTapTimeout();
                    awaitIdle(v, r, done);
                }, 30);
            }, gap);
        }, 30);
    }

    private static void slider(View v, JSONObject a, Result r, CountDownLatch done, Handler main) {
        if (!(v instanceof SeekBar)) {
            fail(r, OP_UNSUPPORTED, "slider 只能用于 SeekBar：" + v.getClass().getSimpleName());
            done.countDown();
            return;
        }
        if (!a.has("to")) {
            fail(r, OP_UNSUPPORTED, "slider 缺参数 to");
            done.countDown();
            return;
        }
        final SeekBar sb = (SeekBar) v;
        int to = Math.max(sb.getMin(), Math.min(sb.getMax(), a.optInt("to", 0)));
        r.from = sb.getProgress();
        r.to = to;
        // 走真实触摸序列，不调 setProgress(to,true)：
        // 那个 boolean 是 animate，不是 fromUser——fromUser 恒为 false，
        // listener 里的 markCustom() 不会执行，预设 chip 不会清空，与手指拖动不等价。
        final float x0 = xForProgress(sb, r.from);
        final float x1 = xForProgress(sb, to);
        final float y = cy(sb);
        final long down = SystemClock.uptimeMillis();
        final int steps = 6;
        final long stepMs = 16L;
        send(sb, MotionEvent.ACTION_DOWN, down, down, x0, y);
        for (int i = 1; i <= steps; i++) {
            final int k = i;
            main.postDelayed(() -> send(sb, MotionEvent.ACTION_MOVE, down,
                    SystemClock.uptimeMillis(), x0 + (x1 - x0) * (k / (float) steps), y),
                    i * stepMs);
        }
        main.postDelayed(() -> {
            send(sb, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x1, y);
            r.detail = "drag " + r.from + "->" + to + " steps=" + steps;
            awaitIdle(sb, r, done);
        }, (steps + 1) * stepMs);
    }

    /** SeekBar 的 x 与 progress 反函数，与 AbsSeekBar.trackTouchEvent 同一公式。 */
    private static float xForProgress(SeekBar sb, int progress) {
        int pl = sb.getPaddingLeft();
        int available = sb.getWidth() - pl - sb.getPaddingRight();
        int min = sb.getMin();
        int max = sb.getMax();
        float scale = (max <= min) ? 0f : (progress - min) / (float) (max - min);
        return pl + available * scale;
    }

    private static void drag(final View v, JSONObject a, Result r, CountDownLatch done,
                             final Handler main) {
        int dy = a.optInt("dy", 0);
        long hold = Math.max(0, Math.min(3000L, a.optLong("holdMs", 350L)));
        if (dy == 0) {
            fail(r, OP_UNSUPPORTED, "drag 缺参数 dy（像素）");
            done.countDown();
            return;
        }
        final float x = cx(v);
        final float y0 = cy(v);
        final long down = SystemClock.uptimeMillis();
        final int steps = 10;
        final long stepMs = 16L;
        send(v, MotionEvent.ACTION_DOWN, down, down, x, y0);
        for (int i = 1; i <= steps; i++) {
            final int k = i;
            main.postDelayed(() -> {
                float y = y0 + dy * (k / (float) steps);
                send(v, MotionEvent.ACTION_MOVE, down, SystemClock.uptimeMillis(), x, y);
            }, hold + i * stepMs);
        }
        main.postDelayed(() -> {
            send(v, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x, y0 + dy);
            r.detail = "hold=" + hold + "ms dy=" + dy + "px steps=" + steps;
            awaitIdle(v, r, done);
        }, hold + (steps + 1) * stepMs);
    }

    private static void swipe(final View v, JSONObject a, Result r, CountDownLatch done,
                              final Handler main) {
        int dy = a.optInt("dy", 0);
        if (dy == 0) {
            fail(r, OP_UNSUPPORTED, "swipe 缺参数 dy（像素）");
            done.countDown();
            return;
        }
        final float x = cx(v);
        final float y0 = cy(v);
        final long down = SystemClock.uptimeMillis();
        final int steps = 8;
        final long stepMs = 15L;
        send(v, MotionEvent.ACTION_DOWN, down, down, x, y0);
        for (int i = 1; i <= steps; i++) {
            final int k = i;
            main.postDelayed(() -> {
                float y = y0 + dy * (k / (float) steps);
                send(v, MotionEvent.ACTION_MOVE, down, SystemClock.uptimeMillis(), x, y);
            }, i * stepMs);
        }
        main.postDelayed(() -> {
            send(v, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x, y0 + dy);
            r.detail = "dy=" + dy + "px in " + (steps * stepMs) + "ms";
            awaitIdle(v, r, done);
        }, (steps + 1) * stepMs);
    }

    private static void text(View v, JSONObject a, Result r, CountDownLatch done, Handler main) {
        if (!(v instanceof EditText)) {
            fail(r, OP_UNSUPPORTED, "text 只能用于 EditText：" + v.getClass().getSimpleName());
            done.countDown();
            return;
        }
        if (!a.has("value")) {
            fail(r, OP_UNSUPPORTED, "text 缺参数 value");
            done.countDown();
            return;
        }
        EditText et = (EditText) v;
        String value = a.optString("value", "");
        et.setText(value);                 // 触发同一批 TextWatcher
        et.setSelection(et.getText().length());
        r.detail = "len=" + value.length();
        main.post(() -> awaitIdle(v, r, done));
    }

    // ------------------------------------------------------------------ idle 屏障

    /**
     * 连续 3 帧 getDrawingTime 不变（无绘制）+ 主线程队列空闲。
     * 视觉动画会持续触发绘制，因此无需逐个 Animator 枚举；纯属性动画不产生绘制，也不影响 UI 等价。
     */
    private static void awaitIdle(final View v, final Result r, final CountDownLatch done) {
        final View root = v.getRootView();
        final Choreographer ch = Choreographer.getInstance();
        final long deadline = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS;
        final long[] last = {root.getDrawingTime()};
        final int[] quiet = {0};
        final Choreographer.FrameCallback[] cb = new Choreographer.FrameCallback[1];
        cb[0] = frameTimeNanos -> {
            long t = root.getDrawingTime();
            if (t == last[0]) {
                quiet[0]++;
            } else {
                quiet[0] = 0;
                last[0] = t;
            }
            if (quiet[0] >= QUIET_FRAMES && android.os.Looper.getMainLooper().getQueue().isIdle()) {
                done.countDown();
                return;
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                fail(r, UI_TIMEOUT, "2 s 内未 idle（quietFrames=" + quiet[0] + "）");
                done.countDown();
                return;
            }
            ch.postFrameCallback(cb[0]);
        };
        ch.postFrameCallback(cb[0]);
    }

    // ------------------------------------------------------------------ 触摸注入

    private static void send(View v, int action, long downTime, long eventTime, float x, float y) {
        MotionEvent e = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
        try {
            v.dispatchTouchEvent(e);
        } finally {
            e.recycle();
        }
    }

    private static float cx(View v) {
        return v.getWidth() / 2f;
    }

    private static float cy(View v) {
        return v.getHeight() / 2f;
    }

    // ------------------------------------------------------------------ 白名单

    private static boolean knownOp(String op) {
        switch (op) {
            case "click":
            case "long":
            case "double":
            case "slider":
            case "drag":
            case "swipe":
            case "text":
                return true;
            default:
                return false;
        }
    }

    /** id -> R.id；未知返回 0。表来自 CONTROL_MATRIX.md，禁止反射。 */
    public static int ridOf(String id) {
        switch (id) {
            case "btn_back":
                return R.id.btn_back;
            case "btn_config":
                return R.id.btn_config;
            case "btn_copy":
                return R.id.btn_copy;
            case "btn_err_copy":
                return R.id.btn_err_copy;
            case "btn_err_retry":
                return R.id.btn_err_retry;
            case "btn_export":
                return R.id.btn_export;
            case "btn_import":
                return R.id.btn_import;
            case "btn_save":
                return R.id.btn_save;
            case "btn_script_change":
                return R.id.btn_script_change;
            case "btn_script_import_empty":
                return R.id.btn_script_import_empty;
            case "btn_selftest":
                return R.id.btn_selftest;
            case "btn_settings":
                return R.id.btn_settings;
            case "btn_toggle":
                return R.id.btn_toggle;
            case "nav_home":
                return R.id.nav_home;
            case "nav_tune":
                return R.id.nav_tune;
            case "nav_lib":
                return R.id.nav_lib;
            case "card_diag":
                return R.id.card_diag;
            case "card_level":
                return R.id.card_level;
            case "cb_mute":
                return R.id.cb_mute;
            case "cb_pause_unplug":
                return R.id.cb_pause_unplug;
            case "cb_safebuf":
                return R.id.cb_safebuf;
            case "cb_shizuku":
                return R.id.tv_auth_val;
            case "cb_show_fps":
                return R.id.cb_show_fps;
            case "chip_call":
                return R.id.chip_call;
            case "chip_custom":
                return R.id.chip_custom;
            case "chip_haptic_light":
                return R.id.chip_haptic_light;
            case "chip_haptic_normal":
                return R.id.chip_haptic_normal;
            case "chip_haptic_strong":
                return R.id.chip_haptic_strong;
            case "chip_live":
                return R.id.chip_live;
            case "chip_quiet":
                return R.id.chip_quiet;
            case "chip_record":
                return R.id.chip_record;
            case "ed_cancel":
                return R.id.ed_cancel;
            case "ed_save":
                return R.id.ed_save;
            case "ed_text":
                return R.id.ed_text;
            case "hero":
                return R.id.hero;
            case "hold_ring":
                return R.id.hold_ring;
            case "row_about":
                return R.id.row_about;
            case "row_mode_bypass":
                return R.id.row_mode_bypass;
            case "row_mode_full":
                return R.id.row_mode_full;
            case "row_mode_tone":
                return R.id.row_mode_tone;
            case "row_pause_unplug":
                return R.id.row_pause_unplug;
            case "row_presets":
                return R.id.row_presets;
            case "row_safebuf":
                return R.id.row_safebuf;
            case "row_script":
                return R.id.row_script;
            case "row_shizuku":
                return R.id.row_shizuku;
            case "row_show_fps":
                return R.id.row_show_fps;
            case "row_theme_book":
                return R.id.row_theme_book;
            case "row_theme_paper":
                return R.id.row_theme_paper;
            case "row_theme_night":
                return R.id.row_theme_night;
            case "row_theme_twilight":
                return R.id.row_theme_twilight;
            case "sb_delay":
                return R.id.sb_delay;
            case "sb_gain":
                return R.id.sb_gain;
            case "sb_mix":
                return R.id.sb_mix;
            case "script_detail":
                return R.id.script_detail;
            case "sheet_grip":
                return R.id.sheet_grip;
            case "sheet_import":
                return R.id.sheet_import;
            case "tv_script_name":
                return R.id.tv_script_name;
            case "tv_stats":
                return R.id.tv_stats;
            case "zen_scrim":
                return R.id.zen_scrim;
            default:
                return 0;
        }
    }

    /**
     * ui.frame 专用白名单：CONTROL_MATRIX 第四节「自绘视图」在布局里的实际 id。
     * 抓帧是只读操作，和可点控件不是同一张表，所以不并进 {@link #ridOf}。
     */
    public static int frameRidOf(String id) {
        switch (id) {
            case "eq":
                return R.id.eq;
            case "chain":
                return R.id.chain;
            case "hold_ring":
                return R.id.hold_ring;
            case "ignite":
                return R.id.ignite;
            case "axis_in":
                return R.id.axis_in;
            case "axis_out":
                return R.id.axis_out;
            case "curve":
                return R.id.curve;
            case "header_glass":
                return R.id.header_glass;
            case "ed_text":
                return R.id.ed_text;
            default:
                return 0;
        }
    }

    private static void fail(Result r, String code, String detail) {
        r.ok = false;
        r.error = code;
        r.detail = detail;
    }
}
