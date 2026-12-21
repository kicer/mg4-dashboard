package ov.dash;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/**
 * 用户页面（ui-main / ui-cluster 等）自己声明的自定义配置。
 *
 * 一个页面一份：{title, cards:[{title,tag,items:[...]}], values:{key:val}, ts}
 * 每个 item：{key,label,type,default,min,max,step,unit,options}
 *   type = range（滑块）/ number / text / switch / select / file / multi（多选，options + max）
 *   file 可选 accept：[扩展名...]，由设置页传给 dash.files(acceptCsv) 过滤；不写=任意文件
 *
 * 接口（HttpFeed 转进来）：
 *   POST /uiconfig?page=<slot>      页面启动时登记 schema → 回当前生效值
 *   GET  /uiconfig                  设置页「用户配置」拉全部页面
 *   POST /uiconfig/set?page=<slot>  设置页保存 → 推 window.onConfig(values) 回页面
 * 存 <root>/uiconfig.json：schema 每次登记覆盖，values 保留（按 schema 过滤）。
 */
final class UiConfig {

    private static final String TAG = "OVDASH";
    private static final String FILE = "uiconfig.json";

    private UiConfig() {
    }

    private static File file(Context c) {
        return new File(Paths.root(c), FILE);
    }

    private static synchronized JSONObject load(Context c) {
        File f = file(c);
        if (!f.exists()) {
            return new JSONObject();
        }
        try {
            return new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"));
        } catch (Throwable t) {
            Log.e(TAG, "uiconfig parse fail, file untouched: " + t);
            return new JSONObject();
        }
    }

    private static synchronized void save(Context c, JSONObject all) {
        try {
            File f = file(c);
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            try {
                fo.write(all.toString(2).getBytes("UTF-8"));
            } finally {
                fo.close();
            }
            if (!tmp.renameTo(f)) {
                Log.e(TAG, "uiconfig rename fail: " + f);
            }
        } catch (Throwable t) {
            Log.e(TAG, "uiconfig save fail: " + t);
        }
    }

    /** 把 cards[].items 摊平；没有 key 的项直接丢 */
    private static List<JSONObject> itemsOf(JSONArray cards) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        if (cards == null) {
            return out;
        }
        for (int i = 0; i < cards.length(); i++) {
            JSONObject card = cards.optJSONObject(i);
            if (card == null) {
                continue;
            }
            JSONArray its = card.optJSONArray("items");
            if (its == null) {
                continue;
            }
            for (int j = 0; j < its.length(); j++) {
                JSONObject it = its.optJSONObject(j);
                if (it != null && !it.optString("key", "").isEmpty()) {
                    out.add(it);
                }
            }
        }
        return out;
    }

    /** schema 的 default 打底，再盖已存的值（只留 schema 里还存在的 key） */
    private static JSONObject effective(JSONArray cards, JSONObject saved) {
        JSONObject out = new JSONObject();
        for (JSONObject it : itemsOf(cards)) {
            String key = it.optString("key");
            Object v = (saved != null && saved.has(key))
                    ? coerce(it, saved.opt(key)) : it.opt("default");
            if (v == null) {
                continue;
            }
            try {
                out.put(key, v);
            } catch (Throwable ignore) {
                // key 非法就跳过
            }
        }
        return out;
    }

    /** 按 type 把值归正；range/number 夹到 min/max，select 不在选项里就回落 default */
    private static Object coerce(JSONObject it, Object v) {
        String type = it.optString("type", "text");
        if ("switch".equals(type)) {
            if (v instanceof Boolean) {
                return v;
            }
            String s = String.valueOf(v);
            return "true".equalsIgnoreCase(s) || "1".equals(s);
        }
        if ("range".equals(type) || "number".equals(type)) {
            double d;
            try {
                d = Double.parseDouble(String.valueOf(v));
            } catch (Throwable t) {
                return it.opt("default");
            }
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                if (it.has("min")) {
                    d = Math.max(it.optDouble("min"), d);
                }
                if (it.has("max")) {
                    d = Math.min(it.optDouble("max"), d);
                }
                return d == Math.rint(d) ? (Object) Long.valueOf((long) d) : (Object) Double.valueOf(d);
            }
            return it.opt("default");
        }
        if ("multi".equals(type)) {
            /* 多选：options 白名单 + 去重 + 保序；schema 写了 max 才截断，不写不限制 */
            JSONArray opts = it.optJSONArray("options");
            List<String> allowed = new ArrayList<>();
            if (opts != null) {
                for (int i = 0; i < opts.length(); i++) {
                    Object o = opts.opt(i);
                    String ov = o instanceof JSONArray ? ((JSONArray) o).optString(0, "") : String.valueOf(o);
                    if (!ov.isEmpty()) {
                        allowed.add(ov);
                    }
                }
            }
            int max = it.optInt("max", -1);   /* -1 = 不限制；只有 schema 显式写了 max 才截断 */
            List<String> src = new ArrayList<>();
            if (v instanceof JSONArray) {
                JSONArray a = (JSONArray) v;
                for (int i = 0; i < a.length(); i++) {
                    src.add(String.valueOf(a.opt(i)));
                }
            } else if (v != null) {
                for (String x : String.valueOf(v).split(",")) {
                    if (!x.trim().isEmpty()) {
                        src.add(x.trim());
                    }
                }
            }
            JSONArray out = new JSONArray();
            for (String x : src) {
                if (max >= 0 && out.length() >= max) {
                    break;
                }
                if (!allowed.isEmpty() && !allowed.contains(x)) {
                    continue;
                }
                boolean dup = false;
                for (int i = 0; i < out.length(); i++) {
                    if (x.equals(out.optString(i))) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    out.put(x);
                }
            }
            return out;
        }
        String s = v == null ? "" : String.valueOf(v);
        if ("select".equals(type)) {
            JSONArray opts = it.optJSONArray("options");
            if (opts != null) {
                for (int i = 0; i < opts.length(); i++) {
                    Object o = opts.opt(i);
                    String ov = o instanceof JSONArray ? ((JSONArray) o).optString(0, "") : String.valueOf(o);
                    if (s.equals(ov)) {
                        return s;
                    }
                }
                return it.opt("default");
            }
        }
        return s;
    }

    /** POST /uiconfig?page=x：登记 schema，返回当前生效值 */
    static synchronized String register(Context c, String page, JSONObject body) {
        try {
            JSONObject all = load(c);
            JSONObject e = all.optJSONObject(page);
            if (e == null) {
                e = new JSONObject();
            }
            JSONArray cards = body.optJSONArray("cards");
            if (cards == null) {
                cards = new JSONArray();
            }
            JSONObject values = effective(cards, e.optJSONObject("values"));
            e.put("title", body.optString("title", page));
            e.put("cards", cards);
            e.put("values", values);
            e.put("ts", System.currentTimeMillis());
            all.put(page, e);
            save(c, all);
            Log.e(TAG, "uiconfig register " + page + " cards=" + cards.length() + " values=" + values);
            return new JSONObject().put("ok", true).put("values", values).toString();
        } catch (Throwable t) {
            Log.e(TAG, "uiconfig register fail: " + t);
            return "{\"ok\":false,\"reason\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    /** GET /uiconfig：给设置页「用户配置」用的全量（页面按登记时间倒序） */
    static synchronized String allJson(Context c) {
        try {
            final JSONObject all = load(c);
            List<String> keys = new ArrayList<String>();
            Iterator<String> it = all.keys();
            while (it.hasNext()) {
                keys.add(it.next());
            }
            Collections.sort(keys, new Comparator<String>() {
                @Override
                public int compare(String a, String b) {
                    JSONObject ea = all.optJSONObject(a);
                    JSONObject eb = all.optJSONObject(b);
                    long ta = ea == null ? 0 : ea.optLong("ts", 0);
                    long tb = eb == null ? 0 : eb.optLong("ts", 0);
                    return ta < tb ? 1 : (ta > tb ? -1 : a.compareTo(b));
                }
            });
            /* 只保留当前屏（slotName）对应的卡片：换掉/删掉的页面不再显示，顺手从文件清掉 */
            java.util.Set<String> live = new java.util.HashSet<String>(DashService.liveSlots());
            boolean dropped = false;
            JSONArray pages = new JSONArray();
            for (String k : keys) {
                if (!live.isEmpty() && !live.contains(k)) {
                    all.remove(k);
                    dropped = true;
                    continue;
                }
                JSONObject e = all.optJSONObject(k);
                if (e == null) {
                    continue;
                }
                JSONArray cards = e.optJSONArray("cards");
                pages.put(new JSONObject()
                        .put("page", k)
                        .put("title", e.optString("title", k))
                        .put("cards", cards == null ? new JSONArray() : cards)
                        .put("values", effective(cards, e.optJSONObject("values")))
                        .put("ts", e.optLong("ts", 0)));
            }
            if (dropped) {
                save(c, all);
            }
            return new JSONObject().put("ok", true).put("pages", pages).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"reason\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    /** POST /uiconfig/set?page=x：存值并推 window.onConfig(values) 回页面 */
    static synchronized String set(Context c, String page, JSONObject vals) {
        try {
            JSONObject all = load(c);
            JSONObject e = all.optJSONObject(page);
            if (e == null) {
                return "{\"ok\":false,\"reason\":\"unknown page\"}";
            }
            JSONArray cards = e.optJSONArray("cards");
            JSONObject cur = e.optJSONObject("values");
            JSONObject next = new JSONObject();
            for (JSONObject it : itemsOf(cards)) {
                String key = it.optString("key");
                Object v;
                if (vals != null && vals.has(key)) {
                    v = coerce(it, vals.opt(key));
                } else if (cur != null && cur.has(key)) {
                    v = coerce(it, cur.opt(key));
                } else {
                    v = it.opt("default");
                }
                if (v != null) {
                    next.put(key, v);
                }
            }
            e.put("values", next);
            all.put(page, e);
            save(c, all);
            DashService.pushConfig(page, next.toString());
            Log.e(TAG, "uiconfig set " + page + " " + next);
            return new JSONObject().put("ok", true).put("values", next).toString();
        } catch (Throwable t) {
            Log.e(TAG, "uiconfig set fail: " + t);
            return "{\"ok\":false,\"reason\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }
}
