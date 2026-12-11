package com.dsh.padkeymap;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;

/**
 * 映射表的持久化。
 *
 * <p>存在 {@code SharedPreferences} 里，序列化格式为分号分隔的 {@link Mapping#serialize()}：
 * <pre>f1,f2|t1,t2|consume|scan;f1|t1|0|0;...</pre>
 *
 * <p><b>{@link #SCHEMA} 的作用</b>：预设的语义改过好几次（最早是 Ctrl→Meta，
 * 后来只留语言切换键），旧数据留在机器上会导致"规则看着有、实际不生效"。
 * 版本号一变就整体重刷预设，用户不用手动清数据。
 */
public class Prefs {
    private static final String FILE = "padkeymap";
    private static final String K_ENABLED = "enabled";
    private static final String K_MODE    = "mode";
    private static final String K_MAPS    = "maps";
    private static final String K_SCHEMA  = "schema";
    private static final String K_BACKEND = "privilege_backend";
    /** 数据结构版本：升级时自动重刷预设 */
    public static final int SCHEMA = Presets.SCHEMA;

    /** 权限后端策略：自动（优先 Shizuku，回落 Root）/ 仅 Shizuku / 仅 Root */
    public static final int BACKEND_AUTO    = 0;
    public static final int BACKEND_SHIZUKU = 1;
    public static final int BACKEND_ROOT    = 2;

    public static SharedPreferences sp(Context c) { return c.getSharedPreferences(FILE, Context.MODE_PRIVATE); }

    public static boolean enabled(Context c) { return sp(c).getBoolean(K_ENABLED, true); }
    public static void setEnabled(Context c, boolean v) { sp(c).edit().putBoolean(K_ENABLED, v).apply(); }

    public static int backend(Context c) { return sp(c).getInt(K_BACKEND, BACKEND_AUTO); }
    public static void setBackend(Context c, int b) { sp(c).edit().putInt(K_BACKEND, b).apply(); }

    public static String backendLabel(int b) {
        switch (b) {
            case BACKEND_SHIZUKU: return "仅 Shizuku";
            case BACKEND_ROOT:    return "仅 Root (su)";
            default:              return "自动（优先 Shizuku，回落 Root）";
        }
    }

    public static int mode(Context c) { return sp(c).getInt(K_MODE, Presets.MODE_MACOS); }
    public static void setMode(Context c, int m) { sp(c).edit().putInt(K_MODE, m).apply(); }

    public static List<Mapping> maps(Context c) {
        if (sp(c).getInt(K_SCHEMA, 0) != SCHEMA) {
            sp(c).edit().putInt(K_SCHEMA, SCHEMA).apply();
            List<Mapping> fresh = Presets.forMode(mode(c));
            save(c, fresh);
            return fresh;
        }
        String s = sp(c).getString(K_MAPS, null);
        List<Mapping> out = new ArrayList<>();
        if (s == null || s.isEmpty()) {
            out.addAll(Presets.forMode(mode(c)));
            save(c, out);
            return out;
        }
        for (String part : s.split(";")) {
            Mapping m = Mapping.parse(part);
            if (m != null) out.add(m);
        }
        if (out.isEmpty()) {
            // 旧版本数据格式不兼容 → 回落到预设
            out.addAll(Presets.forMode(mode(c)));
            save(c, out);
        }
        return out;
    }

    public static void save(Context c, List<Mapping> list) {
        StringBuilder sb = new StringBuilder();
        for (Mapping m : list) { if (sb.length() > 0) sb.append(';'); sb.append(m.serialize()); }
        sp(c).edit().putString(K_MAPS, sb.toString()).apply();
    }

    public static void applyPreset(Context c, int mode) {
        setMode(c, mode);
        save(c, Presets.forMode(mode));
    }
}
