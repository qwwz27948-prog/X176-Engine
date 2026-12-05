package com.x176.engine;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 可持久化预设：JSONArray 存在 prefs("presets_json")。
 * 首次读取为空/损坏 → 用内置 4 条做种子并回写。
 * 所有写操作 synchronized，数据量极小，不另开线程。
 */
final class PresetStore {

    static final int MAX = 8;

    static final class Preset {
        final String name;
        final int gain;
        final int delay;
        final int mix;
        final boolean builtin;

        Preset(String name, int gain, int delay, int mix, boolean builtin) {
            this.name = name == null ? "未命名" : name;
            this.gain = clamp(gain, 0, 24);
            this.delay = clamp(delay, 0, 300);
            this.mix = clamp(mix, 0, 100);
            this.builtin = builtin;
        }

        boolean sameParams(int g, int d, int m) {
            return gain == g && delay == d && mix == m;
        }

        String label() {
            return name + " · " + gain + "dB/" + delay + "ms/" + mix + "%";
        }
    }

    private static final String KEY = "presets_json";
    private static PresetStore instance;

    private final SharedPreferences prefs;

    private PresetStore(Context c) {
        prefs = c.getApplicationContext().getSharedPreferences("x176", Context.MODE_PRIVATE);
        ensureSeeded();
    }

    static synchronized PresetStore get(Context c) {
        if (instance == null) instance = new PresetStore(c);
        return instance;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void ensureSeeded() {
        List<Preset> now = list();
        if (!now.isEmpty()) return;
        resetDefaults();
    }

    static List<Preset> defaults() {
        List<Preset> d = new ArrayList<>(4);
        d.add(new Preset("通话", 6, 0, 100, true));
        d.add(new Preset("录音", 12, 0, 100, true));
        d.add(new Preset("直播", 3, 0, 100, true));
        d.add(new Preset("安静", 18, 120, 60, true));
        return d;
    }

    List<Preset> list() {
        String raw = prefs.getString(KEY, "");
        if (raw == null || raw.isEmpty()) return new ArrayList<>();
        List<Preset> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new Preset(o.optString("name"),
                        o.optInt("gain"), o.optInt("delay"), o.optInt("mix"),
                        o.optInt("b", 0) == 1));
            }
        } catch (Throwable t) {
            return new ArrayList<>();
        }
        return out;
    }

    Preset byName(String name) {
        for (Preset p : list()) {
            if (p.name.equals(name)) return p;
        }
        return null;
    }

    /** 同名覆盖，否则追加；已达上限返回 false。 */
    synchronized boolean save(Preset p) {
        List<Preset> now = list();
        boolean replaced = false;
        for (int i = 0; i < now.size(); i++) {
            if (now.get(i).name.equals(p.name)) {
                now.set(i, p);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            if (now.size() >= MAX) return false;
            now.add(p);
        }
        write(now);
        return true;
    }

    /** 内置 4 条不可删。 */
    synchronized boolean remove(String name) {
        List<Preset> now = list();
        for (int i = 0; i < now.size(); i++) {
            Preset p = now.get(i);
            if (p.name.equals(name)) {
                if (p.builtin) return false;
                now.remove(i);
                write(now);
                return true;
            }
        }
        return false;
    }

    synchronized void resetDefaults() {
        List<Preset> d = new ArrayList<>(defaults());
        Collections.sort(d, (a, b) -> 0);
        write(d);
    }

    private void write(List<Preset> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Preset p : list) {
                JSONObject o = new JSONObject();
                o.put("name", p.name);
                o.put("gain", p.gain);
                o.put("delay", p.delay);
                o.put("mix", p.mix);
                o.put("b", p.builtin ? 1 : 0);
                arr.put(o);
            }
        } catch (Throwable ignored) {
        }
        prefs.edit().putString(KEY, arr.toString()).apply();
    }

    /** 生成不重复的名字：预设 N（N 递增）。 */
    String nextName() {
        List<Preset> now = list();
        int n = now.size() + 1;
        while (byName("预设 " + n) != null) n++;
        return "预设 " + n;
    }
}
