package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;
import com.github.catvod.net.Net;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * 苹果CMS V10 采集接口通用爬虫（provide/vod 标准格式）。
 *
 * ext：采集接口地址，例如 http://api.ffzyapi.com/api.php/provide/vod/
 * 也接受 JSON：{"url":"http://api.ffzyapi.com/api.php/provide/vod/"}
 *
 * 取数策略与接口差异：
 * 1. 分类内容优先请求站点自带的 /index.php/ajax/data?mid=1&tid=X。
 *    该接口一部分站点提供，且不区分一级/二级 tid；但分页参数是 page/limit（limit 只认 10/20/30），
 *    并且忽略 year/area 等筛选，所以只在不带筛选条件时使用。
 * 2. 该接口不存在或带了筛选条件时，回退 ac=videolist。
 *    ac=videolist 的 t 参数在多数采集站只认二级分类，所以一级分类会展开成所有二级，
 *    用 net.batch 并行请求同一页后合并。
 */
public class MacCms extends Spider {

    /** ac=videolist 每页条数，与接口默认一致 */
    private static final int PAGE_SIZE = 20;
    /** ajax/data 每页条数：实测只认 10/20/30，其他值会回落到 10 */
    private static final int AJAX_PAGE_SIZE = 20;

    private String api;
    private String ajax;
    private JSONArray catalog;
    private Boolean ajaxReady;

    @Override
    public void init(Context context, String extend) throws Exception {
        String value = extend == null ? "" : extend.trim();
        if (value.startsWith("{")) {
            JSONObject options = new JSONObject(value);
            value = options.optString("url", options.optString("urlapi", ""));
        }
        if (value.isEmpty()) throw new IllegalArgumentException("ext 需要配置采集接口地址");
        api = value.endsWith("/") ? value : value + "/";
        ajax = ajaxUrl(api);
        catalog = null;
        ajaxReady = null;
    }

    /** 由采集接口推导 ajax 数据接口：http://host/api.php/provide/vod/ → http://host/index.php/ajax/data */
    private static String ajaxUrl(String api) {
        int index = api.indexOf("/api.php");
        String root = index > 0 ? api.substring(0, index) : rootOf(api);
        return root.isEmpty() ? null : root + "/index.php/ajax/data";
    }

    private static String rootOf(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return "";
        int slash = url.indexOf('/', scheme + 3);
        return slash > 0 ? url.substring(0, slash) : url;
    }

    private JSONObject request(JSONObject params) throws Exception {
        return request(api, params);
    }

    /** JSON 请求，params 自动编码；网络失败或非 JSON 直接抛出，不伪装成空列表 */
    private JSONObject request(String url, JSONObject params) throws Exception {
        JSONObject options = new JSONObject().put("params", params);
        return new JSONObject(net.json(url, options.toString()));
    }

    private JSONArray catalog() throws Exception {
        if (catalog != null) return catalog;
        JSONArray list = request(new JSONObject().put("ac", "list")).optJSONArray("class");
        if (list == null || list.length() == 0) throw new IllegalStateException("采集接口未返回分类");
        catalog = list;
        return catalog;
    }

    /** 一级分类（type_pid=0）；接口只给扁平分类时全部当作一级 */
    private JSONArray tops() throws Exception {
        JSONArray all = catalog();
        JSONArray tops = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject type = all.getJSONObject(i);
            if ("0".equals(type.optString("type_pid"))) tops.put(type);
        }
        return tops.length() == 0 ? all : tops;
    }

    /** 一级分类下的二级分类 ID；没有子类时返回自身 */
    private JSONArray children(String tid) throws Exception {
        JSONArray all = catalog();
        JSONArray ids = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject type = all.getJSONObject(i);
            if (tid.equals(type.optString("type_pid"))) ids.put(type.optString("type_id"));
        }
        if (ids.length() == 0) ids.put(tid);
        return ids;
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONArray classes = new JSONArray();
        JSONObject filters = new JSONObject();
        JSONArray tops = tops();
        for (int i = 0; i < tops.length(); i++) {
            JSONObject type = tops.getJSONObject(i);
            String id = type.optString("type_id");
            classes.put(new JSONObject().put("type_id", id).put("type_name", clean(type.optString("type_name"))));
            if (filter) filters.put(id, filterRows(id));
        }
        JSONObject result = new JSONObject().put("class", classes);
        if (filter) result.put("filters", filters);
        return result.toString();
    }

    /** 首页推荐：取第一个一级分类的第一页 */
    @Override
    public String homeVideoContent() throws Exception {
        JSONArray tops = tops();
        if (tops.length() == 0) return new JSONObject().put("list", new JSONArray()).toString();
        String tid = tops.getJSONObject(0).optString("type_id");
        JSONObject json = ajaxReady()
                ? request(ajax, new JSONObject().put("mid", 1).put("tid", tid).put("page", 1).put("limit", AJAX_PAGE_SIZE))
                : listRequest(children(tid).optString(0), 1, new JSONObject());
        return new JSONObject().put("list", cards(json.optJSONArray("list"))).toString();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        int page = parseInt(pg, 1);
        String type = pick(extend, "type");
        JSONObject extra = extra(extend);
        if (extra.length() == 0 && ajaxReady()) {
            JSONObject params = new JSONObject().put("mid", 1).put("tid", type.isEmpty() ? tid : type)
                    .put("page", page).put("limit", AJAX_PAGE_SIZE);
            JSONObject json = request(ajax, params);
            if (json.optJSONArray("list") == null) throw new IllegalStateException("ajax 接口返回格式异常");
            return paged(json, page);
        }
        return merged(tid, type, page, extra);
    }

    /** ajax 接口是否存在：只探测一次，返回非 JSON 或空列表视为没有 */
    private boolean ajaxReady() throws Exception {
        if (ajaxReady != null) return ajaxReady;
        ajaxReady = false;
        if (ajax == null || ajax.isEmpty()) return false;
        JSONArray tops = tops();
        if (tops.length() == 0) return false;
        String tid = tops.getJSONObject(0).optString("type_id");
        if (tid.isEmpty()) return false;
        try {
            JSONObject json = request(ajax, new JSONObject().put("mid", 1).put("tid", tid).put("page", 1).put("limit", AJAX_PAGE_SIZE));
            JSONArray list = json.optJSONArray("list");
            ajaxReady = json.optInt("code", 0) == 1 && list != null && list.length() > 0;
        } catch (Exception e) {
            ajaxReady = false;
        }
        return ajaxReady;
    }

    /**
     * 回退 ac=videolist：一级分类展开子类并行请求同一页，
     * 再把各子类的同序号条目轮询交错合并成一页，避免整页都是同一个子类。
     */
    private String merged(String tid, String type, int page, JSONObject extra) throws Exception {
        JSONArray types = type.isEmpty() ? children(tid) : new JSONArray().put(type);
        if (types.length() == 1) return paged(listRequest(types.optString(0), page, extra), page);
        JSONArray requests = new JSONArray();
        for (int i = 0; i < types.length(); i++) {
            requests.put(new JSONObject().put("url", api).put("options", new JSONObject().put("params", listParams(types.optString(i), page, extra))));
        }
        List<JSONArray> groups = new ArrayList<>();
        int pagecount = 1;
        int total = 0;
        boolean hasTotal = true;
        for (Net.Result response : net.batch(requests.toString())) {
            if (response.error != null) throw new IllegalStateException(response.error);
            if (((Number) response.code).intValue() < 200 || ((Number) response.code).intValue() >= 300) throw new IllegalStateException("HTTP " + response.code);
            JSONObject json = new JSONObject(response.text());
            JSONArray group = new JSONArray();
            JSONArray list = json.optJSONArray("list");
            for (int i = 0; list != null && i < list.length(); i++) group.put(card(list.getJSONObject(i)));
            groups.add(group);
            pagecount = Math.max(pagecount, json.optInt("pagecount", 1));
            if (json.has("total")) total += json.optInt("total");
            else hasTotal = false;
        }
        JSONArray items = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int round = 0; items.length() < PAGE_SIZE; round++) {
            boolean added = false;
            for (JSONArray group : groups) {
                if (round >= group.length()) continue;
                JSONObject item = group.getJSONObject(round);
                if (!seen.add(item.optString("vod_id"))) continue;
                items.put(item);
                added = true;
                if (items.length() >= PAGE_SIZE) break;
            }
            if (!added) break;
        }
        JSONObject result = new JSONObject().put("list", items).put("page", page).put("pagecount", pagecount).put("limit", items.length());
        if (hasTotal && total > 0) result.put("total", total);
        return result.toString();
    }

    private JSONObject listRequest(String t, int page, JSONObject extra) throws Exception {
        return request(listParams(t, page, extra));
    }

    private JSONObject listParams(String t, int page, JSONObject extra) throws Exception {
        JSONObject params = new JSONObject().put("ac", "videolist").put("t", t).put("pg", page).put("pagesize", PAGE_SIZE);
        // Android 的 org.json 没有 keySet()，只能用 keys() 迭代
        java.util.Iterator<String> keys = extra.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            params.put(key, extra.optString(key));
        }
        return params;
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        JSONObject params = new JSONObject().put("ac", "videolist").put("wd", key).put("pg", parseInt(pg, 1)).put("pagesize", PAGE_SIZE);
        return paged(request(params), parseInt(pg, 1));
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        JSONObject params = new JSONObject().put("ac", "detail").put("ids", String.join(",", ids));
        JSONArray list = request(params).optJSONArray("list");
        if (list == null || list.length() == 0) return new JSONObject().put("msg", "没有找到该影片").put("list", new JSONArray()).toString();
        JSONArray items = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            JSONObject vod = list.getJSONObject(i);
            items.put(new JSONObject()
                    .put("vod_id", vod.optString("vod_id"))
                    .put("vod_name", vod.optString("vod_name"))
                    .put("vod_pic", vod.optString("vod_pic"))
                    .put("vod_remarks", vod.optString("vod_remarks"))
                    .put("type_name", vod.optString("type_name", vod.optString("vod_class")))
                    .put("vod_year", vod.optString("vod_year"))
                    .put("vod_area", vod.optString("vod_area"))
                    .put("vod_actor", vod.optString("vod_actor"))
                    .put("vod_director", vod.optString("vod_director"))
                    .put("vod_content", stripHtml(vod.optString("vod_content")))
                    .put("vod_play_from", sources(vod.optString("vod_play_from")))
                    .put("vod_play_url", sources(vod.optString("vod_play_url"))));
        }
        return new JSONObject().put("list", items).toString();
    }

    /**
     * 播放值：直链 m3u8/mp4 直接播放，分享页等网页线路交给 App 嗅探。
     * 采集接口的播放值可能是 m3u8，也可能是带分享码的解析页，靠后缀区分。
     */
    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        String link = id.split("#", 2)[0].trim();
        String path = link.split("\\?", 2)[0].toLowerCase(java.util.Locale.ROOT);
        boolean direct = link.startsWith("http") && (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".flv") || path.endsWith(".mkv"));
        return new JSONObject().put("parse", direct ? 0 : 1).put("jx", 0).put("url", link).toString();
    }

    /** 接口分页字段直接透传，不再切片 */
    private String paged(JSONObject json, int page) throws Exception {
        JSONObject result = new JSONObject()
                .put("list", cards(json.optJSONArray("list")))
                .put("page", json.optInt("page", page))
                .put("pagecount", json.optInt("pagecount", page))
                .put("limit", parseInt(json.optString("limit", String.valueOf(PAGE_SIZE)), PAGE_SIZE));
        if (json.has("total")) result.put("total", json.optInt("total"));
        return result.toString();
    }

    private JSONArray cards(JSONArray source) throws Exception {
        JSONArray items = new JSONArray();
        for (int i = 0; source != null && i < source.length(); i++) items.put(card(source.getJSONObject(i)));
        return items;
    }

    private JSONObject card(JSONObject vod) throws Exception {
        JSONObject item = new JSONObject()
                .put("vod_id", vod.optString("vod_id"))
                .put("vod_name", vod.optString("vod_name"))
                .put("vod_pic", vod.optString("vod_pic"))
                .put("vod_remarks", vod.optString("vod_remarks"))
                .put("vod_year", vod.optString("vod_year"));
        String typeId = vod.optString("type_id");
        String typeName = clean(vod.optString("type_name"));
        if (!typeId.isEmpty()) item.put("type_id", typeId);
        if (!typeName.isEmpty()) item.put("type_name", typeName);
        return item;
    }

    private JSONArray filterRows(String tid) throws Exception {
        JSONArray rows = new JSONArray();
        rows.put(filter("year", "年份", yearValues()));
        rows.put(filter("area", "地区", areaValues()));
        rows.put(filter("type", "类型", typeValues(tid)));
        return rows;
    }

    private JSONObject filter(String key, String name, JSONArray values) throws Exception {
        return new JSONObject().put("key", key).put("name", name).put("init", "all").put("value", values);
    }

    private JSONArray yearValues() throws Exception {
        JSONArray values = new JSONArray().put(new JSONObject().put("n", "全部").put("v", "all"));
        int year = Calendar.getInstance().get(Calendar.YEAR);
        for (int i = 0; i < 20; i++) {
            String value = String.valueOf(year - i);
            values.put(new JSONObject().put("n", value).put("v", value));
        }
        return values;
    }

    private JSONArray areaValues() throws Exception {
        JSONArray values = new JSONArray().put(new JSONObject().put("n", "全部").put("v", "all"));
        for (String area : new String[]{"大陆", "香港", "台湾", "美国", "韩国", "日本", "其他"}) {
            values.put(new JSONObject().put("n", area).put("v", area));
        }
        return values;
    }

    private JSONArray typeValues(String tid) throws Exception {
        JSONArray values = new JSONArray().put(new JSONObject().put("n", "全部").put("v", "all"));
        JSONArray all = catalog();
        for (int i = 0; i < all.length(); i++) {
            JSONObject type = all.getJSONObject(i);
            if (tid.equals(type.optString("type_pid"))) {
                values.put(new JSONObject().put("n", clean(type.optString("type_name"))).put("v", type.optString("type_id")));
            }
        }
        return values;
    }

    /** extend 中除 type 外的筛选参数；空值/全部跳过 */
    private JSONObject extra(HashMap<String, String> extend) throws Exception {
        JSONObject extra = new JSONObject();
        if (extend == null) return extra;
        for (Map.Entry<String, String> entry : extend.entrySet()) {
            if (entry.getKey().equals("type")) continue;
            String value = entry.getValue();
            if (value == null || value.isEmpty() || value.equals("all")) continue;
            extra.put(entry.getKey(), value);
        }
        return extra;
    }

    private static String pick(HashMap<String, String> extend, String key) {
        if (extend == null) return "";
        String value = extend.get(key);
        return value == null || value.equals("all") ? "" : value.trim();
    }

    /**
     * 线路分隔统一成 $$$（客户端格式）：
     * 采集接口有的用 $$$、有的用 $$，同时保留单 $（集名与播放值之间）。
     */
    private static String sources(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.contains("$$$")) return raw.replaceAll("\\$\\$\\$+", Matcher.quoteReplacement("$$$"));
        if (raw.contains("$$")) return raw.replace("$$", "$$$");
        return raw;
    }

    /** 分类名去掉空格，如 "综 艺片" → "综艺片" */
    private static String clean(String name) {
        return name.replace(" ", "").replace("\u3000", "").trim();
    }

    private static String stripHtml(String text) {
        return text.replaceAll("<[^>]+>", "").trim();
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
