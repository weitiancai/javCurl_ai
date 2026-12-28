package com.example.meetbefore.server;

import com.example.meetbefore.db.Db;
import com.example.meetbefore.repository.MenuRepository;
import com.example.meetbefore.repository.NeedViewRepository;
import com.example.meetbefore.service.AppConfig;
import com.example.meetbefore.service.CodeNormSyncService;
import com.example.meetbefore.service.Log;
import com.example.meetbefore.service.NeedViewService;
import com.example.meetbefore.service.TitleMatchService;
import com.example.meetbefore.util.Json;
import com.example.meetbefore.util.JwtVerifier;
import com.example.meetbefore.util.CodeNormalizer;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 采集去重服务入口（纯 JDK 实现，无 Spring 等第三方依赖）。
 *
 * <p>接口：
 * <ul>
 *   <li>POST /api/crawler/check/batch          批量判断标题是否已采集（只查 menu 表）</li>
 *   <li>POST /api/crawler/need-view/batch-save 批量保存采集记录（标题 + 磁力链接）</li>
 *   <li>GET  /api/exists?title=xxx             旧版单条判断（兼容老脚本，纯文本 true/false）</li>
 *   <li>GET  /api/crawler/health               健康检查 + 统计</li>
 *   <li>POST /api/crawler/admin/sync           手动触发 code_norm 全量同步</li>
 * </ul>
 */
public final class MeetBeforeServer {

    private final AppConfig config;
    private final CodeNormSyncService syncService;
    private final TitleMatchService titleMatchService;
    private final NeedViewService needViewService;
    private final JwtVerifier jwtVerifier;

    private MeetBeforeServer(AppConfig config) {
        this.config = config;
        this.syncService = new CodeNormSyncService(config);
        this.titleMatchService = new TitleMatchService(config, syncService);
        this.needViewService = new NeedViewService();
        this.jwtVerifier = new JwtVerifier(config.jwtBase64Secret);
    }

    public static void main(String[] args) throws Exception {
        AppConfig config = AppConfig.load();
        Db.init(config.dbHost, config.dbPort, config.dbName, config.dbUser, config.dbPassword);
        Log.info("数据库: " + Db.getUrl() + " user=" + config.dbUser);

        MeetBeforeServer server = new MeetBeforeServer(config);
        server.start();
    }

    private void start() throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress(config.serverPort), 0);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        http.setExecutor(pool);
        http.createContext("/", this::dispatch);
        http.start();
        if (config.jwtBase64Secret.isEmpty()) {
            Log.warn("未配置 JWT_BASE64_SECRET：前端菜单增删改查接口将拒绝所有请求（401）");
        }
        if (config.dbPassword.isEmpty()) {
            Log.warn("未配置 DB_PASSWORD：数据库连接会失败");
        }
        Log.info("服务已启动，端口 " + config.serverPort
                + "，鉴权: " + (config.apiKey.isEmpty() ? "关闭" : "开启")
                + "，忽略数字前缀: " + config.ignoreNumericPrefix
                + "，去前导0: " + config.stripLeadingZeros
                + "，全文兜底: " + config.fulltextEnabled);

        // 启动后异步全量同步一次，并开启定时增量同步
        Thread init = new Thread(() -> {
            try {
                int rows = syncService.syncAll();
                Log.info("启动同步完成，menu 新增归一化 " + rows + " 条");
            } catch (Exception e) {
                Log.warn("启动同步失败: " + e);
            }
        }, "startup-sync");
        init.setDaemon(true);
        init.start();
        syncService.startScheduler();
    }

    // ==================== 路由 ====================

    private void dispatch(HttpExchange ex) {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        try {
            if (path.startsWith("/api/crawler/menu")) {
                handleMenu(ex, path, method);
                return;
            }
            if (!authorized(ex)) {
                writeJson(ex, 401, error("X-API-Key 无效"));
                return;
            }
            switch (path) {
                case "/api/crawler/check/batch":
                    if (!"POST".equalsIgnoreCase(method)) {
                        writeJson(ex, 405, error("仅支持 POST"));
                        return;
                    }
                    handleCheckBatch(ex);
                    return;
                case "/api/crawler/need-view/batch-save":
                    if (!"POST".equalsIgnoreCase(method)) {
                        writeJson(ex, 405, error("仅支持 POST"));
                        return;
                    }
                    handleSaveBatch(ex);
                    return;
                case "/api/exists":
                    handleExists(ex);
                    return;
                case "/api/crawler/health":
                    handleHealth(ex);
                    return;
                case "/api/crawler/admin/sync":
                    if (!"POST".equalsIgnoreCase(method)) {
                        writeJson(ex, 405, error("仅支持 POST"));
                        return;
                    }
                    handleSync(ex);
                    return;
                default:
                    writeJson(ex, 404, error("未知接口: " + path));
            }
        } catch (Exception e) {
            Log.error("处理 " + path + " 失败: " + e);
            try {
                writeJson(ex, 500, error("服务内部错误: " + e.getMessage()));
            } catch (IOException ignored) {
                // 客户端已断开
            }
        } finally {
            ex.close();
        }
    }

    /** POST /api/crawler/check/batch */
    private void handleCheckBatch(HttpExchange ex) throws Exception {
        long t0 = System.currentTimeMillis();
        Map<String, Object> body = Json.parseObject(readBody(ex));
        Object raw = body == null ? null : body.get("titles");
        if (!(raw instanceof List) || ((List<?>) raw).isEmpty()) {
            writeJson(ex, 400, error("titles 不能为空"));
            return;
        }
        List<?> rawList = (List<?>) raw;
        if (rawList.size() > config.maxTitles) {
            writeJson(ex, 400, error("titles 超过上限 " + config.maxTitles + "，请分批请求"));
            return;
        }
        List<String> titles = new ArrayList<>(rawList.size());
        for (Object o : rawList) {
            titles.add(o == null ? "" : String.valueOf(o).trim());
        }

        List<TitleMatchService.Result> results = titleMatchService.check(titles);

        int exists = 0;
        List<Map<String, Object>> items = new ArrayList<>(results.size());
        for (TitleMatchService.Result r : results) {
            if (r.exists) {
                exists++;
            }
            items.add(r.toMap());
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("total", results.size());
        resp.put("existsCount", exists);
        resp.put("notExistsCount", results.size() - exists);
        resp.put("elapsedMs", System.currentTimeMillis() - t0);
        resp.put("results", items);
        Log.info("批量判断 " + results.size() + " 条，已存在 " + exists + " 条，耗时 "
                + (System.currentTimeMillis() - t0) + "ms");
        writeJson(ex, 200, resp);
    }

    /** POST /api/crawler/need-view/batch-save */
    private void handleSaveBatch(HttpExchange ex) throws Exception {
        Object parsed = Json.parse(readBody(ex));
        List<NeedViewService.Item> items = NeedViewService.parseItems(parsed);
        if (items.isEmpty()) {
            writeJson(ex, 400, error("items 不能为空"));
            return;
        }
        int[] r = needViewService.save(items);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("received", r[0]);
        resp.put("inserted", r[1]);
        resp.put("skipped", r[2]);
        Log.info("保存采集记录：收到 " + r[0] + " 条，写入 " + r[1] + " 条，跳过 " + r[2] + " 条");
        writeJson(ex, 200, resp);
    }


    // ==================== 前端菜单 CRUD（需登录态 JWT） ====================

    private void handleMenu(HttpExchange ex, String path, String method) throws Exception {
        String user = currentUser(ex);
        if (user == null) {
            writeJson(ex, 401, error("未登录或登录已过期，请重新登录"));
            return;
        }
        switch (path) {
            case "/api/crawler/menu/page":
                if (!"GET".equalsIgnoreCase(method)) {
                    writeJson(ex, 405, error("仅支持 GET"));
                    return;
                }
                handleMenuPage(ex);
                return;
            case "/api/crawler/menu":
                if ("POST".equalsIgnoreCase(method)) {
                    handleMenuCreate(ex, user);
                } else if ("PUT".equalsIgnoreCase(method)) {
                    handleMenuUpdate(ex, user);
                } else if ("DELETE".equalsIgnoreCase(method)) {
                    handleMenuDelete(ex, user);
                } else {
                    writeJson(ex, 405, error("仅支持 POST / PUT / DELETE"));
                }
                return;
            default:
                writeJson(ex, 404, error("未知接口: " + path));
        }
    }

    /** GET /api/crawler/menu/page?page=1&pageSize=10&title=xxx */
    private void handleMenuPage(HttpExchange ex) throws Exception {
        int page = intParam(ex, "page", 1);
        int pageSize = intParam(ex, "pageSize", 10);
        if (page < 1) {
            page = 1;
        }
        if (pageSize < 1 || pageSize > 500) {
            pageSize = 10;
        }
        String title = queryParam(ex, "title");
        try (Connection conn = Db.getConnection()) {
            Object[] result = MenuRepository.selectPage(conn, title, page, pageSize);
            long total = (Long) result[0];
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> records = (List<Map<String, Object>>) result[1];
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("total", total);
            body.put("page", page);
            body.put("pageSize", pageSize);
            body.put("pages", (total + pageSize - 1) / pageSize);
            body.put("records", records);
            writeJson(ex, 200, body);
        }
    }

    /** POST /api/crawler/menu  新增 */
    private void handleMenuCreate(HttpExchange ex, String user) throws Exception {
        Map<String, Object> body = Json.parseObject(readBody(ex));
        if (body == null || str(body.get("title")) == null || str(body.get("title")).trim().isEmpty()) {
            writeJson(ex, 400, error("title 不能为空"));
            return;
        }
        String title = truncate(str(body.get("title")).trim(), 1000);
        String code = CodeNormalizer.normalize(title);
        try (Connection conn = Db.getConnection()) {
            long id = MenuRepository.insert(conn, title, str(body.get("size")), str(body.get("time")),
                    str(body.get("path")), str(body.get("tag")), longOrNull(body.get("fSize")), code);
            Log.info("新增 menu id=" + id + " title=" + title + " 操作人=" + user);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("id", id);
            resp.put("codeNorm", code);
            writeJson(ex, 200, resp);
        }
    }

    /** PUT /api/crawler/menu  修改（body 需含 id） */
    private void handleMenuUpdate(HttpExchange ex, String user) throws Exception {
        Map<String, Object> body = Json.parseObject(readBody(ex));
        Long id = longOrNull(body == null ? null : body.get("id"));
        if (id == null) {
            writeJson(ex, 400, error("id 不能为空"));
            return;
        }
        if (body.get("title") == null || str(body.get("title")).trim().isEmpty()) {
            writeJson(ex, 400, error("title 不能为空"));
            return;
        }
        String title = truncate(str(body.get("title")).trim(), 1000);
        String code = CodeNormalizer.normalize(title);
        try (Connection conn = Db.getConnection()) {
            int rows = MenuRepository.update(conn, id, title, str(body.get("size")), str(body.get("time")),
                    str(body.get("path")), str(body.get("tag")), longOrNull(body.get("fSize")), code);
            Log.info("修改 menu id=" + id + " 影响 " + rows + " 行 操作人=" + user);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("updated", rows);
            resp.put("codeNorm", code);
            writeJson(ex, 200, resp);
        }
    }

    /** DELETE /api/crawler/menu?id=xxx */
    private void handleMenuDelete(HttpExchange ex, String user) throws Exception {
        Long id = longOrNull(queryParam(ex, "id"));
        if (id == null) {
            writeJson(ex, 400, error("id 不能为空"));
            return;
        }
        try (Connection conn = Db.getConnection()) {
            int rows = MenuRepository.deleteById(conn, id);
            Log.info("删除 menu id=" + id + " 影响 " + rows + " 行 操作人=" + user);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("deleted", rows);
            writeJson(ex, 200, resp);
        }
    }

    /** 取 Authorization 头里的 JWT，校验通过返回用户名 */
    private String currentUser(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        return jwtVerifier.verify(header);
    }

    private static int intParam(HttpExchange ex, String name, int def) {
        Long v = longOrNull(queryParam(ex, name));
        return v == null ? def : v.intValue();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long longOrNull(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** GET /api/exists?title=xxx （兼容老脚本，返回纯文本 true/false） */
    private void handleExists(HttpExchange ex) throws Exception {
        String title = queryParam(ex, "title");
        if (title == null || title.trim().isEmpty()) {
            writeText(ex, 400, "false");
            return;
        }
        List<String> single = new ArrayList<>(1);
        single.add(title.trim());
        List<TitleMatchService.Result> results = titleMatchService.check(single);
        boolean exists = !results.isEmpty() && results.get(0).exists;
        writeText(ex, 200, String.valueOf(exists));
    }

    /** GET /api/crawler/health */
    private void handleHealth(HttpExchange ex) throws Exception {
        try (Connection conn = Db.getConnection()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "UP");
            body.put("menuTotal", MenuRepository.count(conn, null));
            body.put("menuCoded", MenuRepository.count(conn, "code_norm IS NOT NULL AND code_norm <> ''"));
            body.put("menuPending", MenuRepository.count(conn, "code_norm IS NULL"));
            body.put("needViewTotal", NeedViewRepository.count(conn));
            body.put("lastSyncAt", syncService.getLastSyncAt());
            body.put("lastSyncRows", syncService.getLastSyncRows());
            writeJson(ex, 200, body);
        }
    }

    /** POST /api/crawler/admin/sync */
    private void handleSync(HttpExchange ex) throws Exception {
        int rows = syncService.syncAll();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("syncedRows", rows);
        try (Connection conn = Db.getConnection()) {
            body.put("menuPending", MenuRepository.count(conn, "code_norm IS NULL"));
        }
        writeJson(ex, 200, body);
    }

    // ==================== 工具 ====================

    private boolean authorized(HttpExchange ex) {
        if (config.apiKey.isEmpty()) {
            return true;
        }
        String key = ex.getRequestHeaders().getFirst("X-API-Key");
        return config.apiKey.equals(key);
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String queryParam(HttpExchange ex, String name) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null || q.isEmpty()) {
            return null;
        }
        for (String pair : q.split("&")) {
            int idx = pair.indexOf('=');
            String k = idx < 0 ? pair : pair.substring(0, idx);
            if (name.equals(k)) {
                String v = idx < 0 ? "" : pair.substring(idx + 1);
                try {
                    return URLDecoder.decode(v, "UTF-8");
                } catch (Exception e) {
                    return v;
                }
            }
        }
        return null;
    }

    private static Map<String, Object> error(String msg) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", msg);
        return body;
    }

    private static void writeJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void writeText(HttpExchange ex, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/plain; charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
