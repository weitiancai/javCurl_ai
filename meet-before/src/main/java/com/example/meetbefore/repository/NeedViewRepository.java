package com.example.meetbefore.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * need_view 表（采集记录：标题 + 番号 + 磁力链接）访问层。
 * 仅用于记录/审计，不参与去重判断。
 */
public final class NeedViewRepository {

    private static final int IN_CHUNK = 500;

    private NeedViewRepository() {
    }

    public static Set<String> findExistingTitles(Connection conn, Collection<String> titles) throws SQLException {
        return queryStrings(conn, "title", titles);
    }

    public static Set<String> findExistingCodes(Connection conn, Collection<String> codes) throws SQLException {
        return queryStrings(conn, "code_norm", codes);
    }

    private static Set<String> queryStrings(Connection conn, String column, Collection<String> values)
            throws SQLException {
        Set<String> result = new HashSet<>();
        if (values == null || values.isEmpty()) {
            return result;
        }
        List<String> list = new ArrayList<>(new LinkedHashSet<>(values));
        for (int i = 0; i < list.size(); i += IN_CHUNK) {
            List<String> part = list.subList(i, Math.min(i + IN_CHUNK, list.size()));
            StringBuilder sql = new StringBuilder("SELECT " + column + " FROM need_view WHERE " + column + " IN (");
            for (int j = 0; j < part.size(); j++) {
                sql.append(j == 0 ? "?" : ",?");
            }
            sql.append(")");
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int j = 0; j < part.size(); j++) {
                    ps.setString(j + 1, part.get(j));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(rs.getString(1));
                    }
                }
            }
        }
        return result;
    }

    /** 批量写入采集记录；title 唯一键冲突时更新磁力链接与来源页 */
    public static int batchInsert(Connection conn, List<Object[]> args) throws SQLException {
        if (args == null || args.isEmpty()) {
            return 0;
        }
        int written = 0;
        String sql = "INSERT INTO need_view (title, code_norm, magnet, source_url) VALUES (?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE code_norm = VALUES(code_norm), "
                + "magnet = VALUES(magnet), source_url = VALUES(source_url)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (Object[] arg : args) {
                ps.setString(1, (String) arg[0]);
                ps.setString(2, (String) arg[1]);
                ps.setString(3, (String) arg[2]);
                ps.setString(4, (String) arg[3]);
                ps.addBatch();
            }
            for (int r : ps.executeBatch()) {
                written += Math.max(r, 0);
            }
        }
        return written;
    }

    /** 待归一化的历史记录（code_norm IS NULL）：[0]=id, [1]=title */
    public static List<Object[]> findPending(Connection conn, int limit) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        String sql = "SELECT id, title FROM need_view WHERE code_norm IS NULL LIMIT ?";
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

    /** 批量回填 code_norm（同样合并为一条 CASE WHEN 的 UPDATE） */
    public static int batchUpdateCodeNorm(Connection conn, List<Object[]> args) throws SQLException {
        return MenuRepository.batchUpdateCode(conn, "need_view", args);
    }

    public static long count(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM need_view");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }
}
