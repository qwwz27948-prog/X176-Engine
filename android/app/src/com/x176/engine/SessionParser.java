package com.x176.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析 {@code dumpsys audio} 文本里的播放会话。
 *
 * <p>不同 Android 版本的排版差异很大：
 * <ul>
 *   <li>ColorOS 12 / Android 12：一行内含 {@code u/pid:... state:started ... sessionId:...}</li>
 *   <li>AOSP 12+：{@code AudioPlaybackConfiguration} 一行，随后缩进行里才有字段</li>
 *   <li>Android 13+：可能只给 {@code session:}，或只在 {@code media.audio_policy} 里给
 *       {@code Session ID:...; uid ...}</li>
 * </ul>
 * 因此这里按「记录」聚合（关键字行 + 后续最多 3 行），再在整段文本上匹配，
 * 不做逐行强假设。
 */
final class SessionParser {

    private static final Pattern UID = Pattern.compile("u/pid:(\\d+)/(\\d+)");
    private static final Pattern UID_ALT = Pattern.compile("\\buid[=: ](\\d+)");
    private static final Pattern SESSION = Pattern.compile("sessionId[:= ](\\d+)");
    private static final Pattern SESSION_ALT = Pattern.compile("\\bsession[:= ](\\d+)");
    private static final Pattern SESSION_POLICY = Pattern.compile("Session ID[:= ](\\d+)");
    private static final Pattern STATE = Pattern.compile("state[:= ](\\w+)");

    static final class Result {
        final List<AudioSessions.S> list = new ArrayList<>();
        int configs;
        int matched;
        String mismatch = "";

        String summary() {
            return "configs=" + configs + " parsed=" + matched + " sessions=" + list.size()
                    + (mismatch.isEmpty() ? "" : " mismatch=" + mismatch);
        }
    }

    private SessionParser() {
    }

    static Result parse(String text) {
        Result r = new Result();
        if (text == null || text.isEmpty()) {
            r.mismatch = "empty dump";
            return r;
        }
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!line.contains("AudioPlaybackConfiguration")) continue;
            r.configs++;

            StringBuilder rec = new StringBuilder(line);
            for (int k = 1; k <= 3 && i + k < lines.length; k++) {
                String next = lines[i + k];
                if (next.contains("AudioPlaybackConfiguration")) break;
                rec.append('\n').append(next);
            }
            String s = rec.toString();

            String state = find(STATE, s);
            if (state == null) {
                noteMismatch(r, line, "state missing");
                continue;
            }
            if (!"started".equals(state) && !"playing".equals(state) && !"active".equals(state)) {
                continue;                       // paused / stopped / idle
            }

            // sessionId 存在但为 0 = 系统提示音/无会话，属于正常情况，不能算格式失配
            String sidText = find(SESSION, s);
            boolean hadSessionField = sidText != null;
            int sid = parseInt(sidText);
            if (sid <= 0) {
                sidText = find(SESSION_ALT, s);
                hadSessionField |= sidText != null;
                sid = parseInt(sidText);
            }
            if (sid <= 0) {
                sidText = find(SESSION_POLICY, s);
                hadSessionField |= sidText != null;
                sid = parseInt(sidText);
            }
            if (sid <= 0) {
                if (!hadSessionField) noteMismatch(r, line, "session missing");
                continue;
            }

            int uid = -1;
            Matcher um = UID.matcher(s);
            if (um.find()) {
                uid = parseInt(um.group(1));
            } else {
                String alt = find(UID_ALT, s);
                uid = parseInt(alt);
            }
            if (uid < 0) {
                // 没有 uid 就不能可靠地排除自己，宁可跳过也不冒「静音自己」的风险
                noteMismatch(r, line, "uid missing");
                continue;
            }
            r.matched++;
            addOrReplace(r.list, new AudioSessions.S(sid, uid));
        }
        return r;
    }

    private static void addOrReplace(List<AudioSessions.S> list, AudioSessions.S s) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).sid == s.sid) {
                list.set(i, s);
                return;
            }
        }
        list.add(s);
    }

    private static String find(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    private static int parseInt(String s) {
        if (s == null) return -1;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void noteMismatch(Result r, String line, String why) {
        if (!r.mismatch.isEmpty()) return;
        String t = line.trim();
        if (t.length() > 240) t = t.substring(0, 240);
        r.mismatch = why + " @ " + t;
    }
}
