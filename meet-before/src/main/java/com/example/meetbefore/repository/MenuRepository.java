package com.example.meetbefore.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * menu 表（已下载入库的影片，collect.py 写入）访问层。
 * 去重只查这张表。
 */
public final class MenuRepository {

    /** IN 查询每批最大个数，避免超长 SQL */
    private static final int IN_CHUNK = 500;

    private MenuRepository() {
    }

    /** 精确批量查询：code_norm IN (...)；返回 code_norm -> title */
    public static Map<String, String> findByCodes(Connection conn, Collection<String> codes) throws SQLException {
        Map<String, String> result = new HashMap<>();
        if (codes == null || codes.isEmpty()) {
            return result;
        }
        List<String> list = new ArrayList<>(new LinkedHashSet<>(codes));
        for (int i = 0; i < list.size(); i += IN_CHUNK) {
            List<String> part = list.subList(i, Math.min(i + IN_CHUNK, list.size()));
            StringBuilder sql = new StringBuilder("SELECT code_norm, title FROM menu WHERE code_norm IN (");
            for (int j = 0; j < part.size(); j++) {
                sql.append(j == 0 ? "?" : ",?");
            }
            sql.append(") LIMIT 5000");
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int j = 0; j < part.size(); j++) {
                    ps.setString(j + 1, part.get(j));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.put(rs.getString(1), rs.getString(2));
                    }
                }
            }
        }
        return result;
    }

    /**
     * ngram 全文检索兜底：MATCH(code_norm) AGAINST('"code"' IN BOOLEAN MODE)。
     * 返回候选，调用方需再做“包含”校验。
     */
    public static Map<String, String> fulltextSearch(Connection conn, String code) throws SQLException {
        Map<String, String> result = new HashMap<>();
        if (code == null || code.length() < 2) {
            return result;
        }
        String phrase = "\"" + code.replace("\"", "") + "\"";
        String sql = "SELECT code_norm, title FROM menu "
                + "WHERE MATCH(code_norm) AGAINST (? IN BOOLEAN MODE) LIMIT 5";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, phrase);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return result;
    }

    /** 原文兜底（无番号标题，如欧美片名）：LOWER(title) LIKE %title% */
    public static String likeSearch(Connection conn, String title) throws SQLException {
        if (title == null || title.trim().isEmpty()) {
            return null;
        }
        String pattern = "%" + escapeLike(title.trim().toLowerCase()) + "%";
        String sql = "SELECT title FROM menu WHERE LOWER(title) LIKE ? ESCAPE '\\\\' LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pattern);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** 待归一化的记录（code_norm IS NULL）：[0]=id, [1]=title */
    public static List<Object[]> findPending(Connection conn, int limit) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        // 不加 ORDER BY：让 MySQL 直接走 idx_menu_code_norm 的 IS NULL 索引定位，
        // 加了 ORDER BY id 会退化成从主键顶部反复扫描已处理行（O(n^2)）
        String sql = "SELECT id, title FROM menu WHERE code_norm IS NULL LIMIT ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Object[]{rs.getLong(1), rs.getString(2)});
                }
            }
        }
        return rows;
    }

    /**
     * 批量回填 code_norm（无番号的写空串，避免反复扫描）。
     * 用一条 CASE WHEN 的 UPDATE 合并成一次数据库往返，比逐条/批量语句快很多。
     *
     * @param args 每项为 [code_norm, id]
     */
    public static int batchUpdateCodeNorm(Connection conn, List<Object[]> args) throws SQLException {
        return batchUpdateCode(conn, "menu", args);
    }

    static int batchUpdateCode(Connection conn, String table, List<Object[]> args) throws SQLException {
        if (args == null || args.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("UPDATE " + table + " SET code_norm = CASE id");
        for (int i = 0; i < args.size(); i++) {
            sql.append(" WHEN ? THEN ?");
        }
        sql.append(" END WHERE id IN (");
        for (int i = 0; i < args.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(")");

        boolean autoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int p = 1;
            for (Object[] arg : args) {
                ps.setLong(p++, (Long) arg[1]);
                ps.setString(p++, (String) arg[0]);
            }
            for (Object[] arg : args) {
                ps.setLong(p++, (Long) arg[1]);
            }
            int updated = ps.executeUpdate();
            conn.commit();
            return updated;
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(autoCommit);
        }
    }

    public static long count(Connection conn, String where) throws SQLException {
        String sql = "SELECT COUNT(*) FROM menu" + (where == null || where.isEmpty() ? "" : " WHERE " + where);
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }


    // ==================== 前端 CRUD ====================

    /** 分页查询：返回 [总条数, 记录列表]；title 为空则查全部 */
    public static Object[] selectPage(Connection conn, String title, int page, int pageSize) throws SQLException {
        boolean hasTitle = title != null && !title.trim().isEmpty();
        String where = hasTitle ? " WHERE title LIKE ?" : "";
        long total;
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM menu" + where)) {
            if (hasTitle) {
                ps.setString(1, "%" + escapeLike(title.trim()) + "%");
            }
            try (ResultSet rs = ps.executeQuery()) {
                total = rs.next() ? rs.getLong(1) : 0L;
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        int offset = Math.max(page - 1, 0) * pageSize;
        String sql = "SELECT id, title, size, time, path, tag, f_size, code_norm FROM menu"
                + where + " ORDER BY id DESC LIMIT ? OFFSET ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int p = 1;
            if (hasTitle) {
                ps.setString(p++, "%" + escapeLike(title.trim()) + "%");
            }
            ps.setInt(p++, pageSize);
            ps.setInt(p, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("id", rs.getLong("id"));
                    row.put("title", rs.getString("title"));
                    row.put("size", rs.getString("size"));
                    row.put("time", rs.getString("time"));
                    row.put("path", rs.getString("path"));
                    row.put("tag", rs.getString("tag"));
                    row.put("fSize", rs.getObject("f_size"));
                    row.put("codeNorm", rs.getString("code_norm"));
                    rows.add(row);
                }
            }
        }
        return new Object[]{total, rows};
    }

    /** 新增一条记录（同时写入归一化番号），返回自增 id */
    public static long insert(Connection conn, String title, String size, String time,
                              String path, String tag, Long fSize, String codeNorm) throws SQLException {
        String sql = "INSERT INTO menu (title, size, time, path, tag, f_size, code_norm) VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, title);
            ps.setString(2, size);
            ps.setString(3, time);
            ps.setString(4, path);
            ps.setString(5, tag);
            if (fSize == null) {
                ps.setNull(6, java.sql.Types.BIGINT);
            } else {
                ps.setLong(6, fSize);
            }
            ps.setString(7, codeNorm);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0L;
            }
        }
    }

    /** 按 id 修改 */
    public static int update(Connection conn, long id, String title, String size, String time,
                             String path, String tag, Long fSize, String codeNorm) throws SQLException {
        String sql = "UPDATE menu SET title = ?, size = ?, time = ?, path = ?, tag = ?, f_size = ?, code_norm = ? "
                + "WHERE id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, title);
            ps.setString(2, size);
            ps.setString(3, time);
            ps.setString(4, path);
            ps.setString(5, tag);
            if (fSize == null) {
                ps.setNull(6, java.sql.Types.BIGINT);
            } else {
                ps.setLong(6, fSize);
            }
            ps.setString(7, codeNorm);
            ps.setLong(8, id);
            return ps.executeUpdate();
        }
    }

    /** 按 id 删除 */
    public static int deleteById(Connection conn, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM menu WHERE id = ?")) {
            ps.setLong(1, id);
            return ps.executeUpdate();
        }
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
