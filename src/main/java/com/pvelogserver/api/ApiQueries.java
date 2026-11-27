package com.pvelogserver.api;

import com.pvelogserver.db.DbConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Cac truy van CHI DOC phuc vu API (chi doc bang matches; noi dung CSV doc truc tiep tu file).
 * Moi gia tri nguoi dung deu di qua tham so (?) cua PreparedStatement; chi huong sap xep (ASC/DESC)
 * duoc noi chuoi va no chi nhan 1 trong 2 gia tri co dinh do ApiServer da kiem tra
 * -> khong co duong SQL injection.
 *
 * Thoi gian (received_at) tra ve dang chuoi 'yyyy-MM-dd HH:mm:ss' theo MUI GIO CUA MYSQL
 * (DATE_FORMAT trong SQL de ket qua khong phu thuoc driver JDBC).
 */
class ApiQueries {

    static final class MatchInfo {
        final String matchId;
        final String receivedAt;
        final String csvPath; // noi bo, KHONG tra ra ngoai API

        MatchInfo(String matchId, String receivedAt, String csvPath) {
            this.matchId = matchId;
            this.receivedAt = receivedAt;
            this.csvPath = csvPath;
        }
    }

    private static final String MATCH_SELECT =
            "SELECT m.match_id, DATE_FORMAT(m.created_at, '%Y-%m-%d %H:%i:%s') AS received_at, m.csv_file_path "
            + "FROM matches m ";

    private Connection open() throws SQLException {
        return DriverManager.getConnection(DbConfig.getUrl(), DbConfig.getUser(), DbConfig.getPassword());
    }

    /** fromTs: bao gom; toTs: KHONG bao gom. Moi gia tri co the null (khong loc). */
    long count(String fromTs, String toTs) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM matches m WHERE 1=1");
        List<String> params = new ArrayList<>();
        appendTimeFilter(sql, params, fromTs, toTs);
        try (Connection c = open(); PreparedStatement st = c.prepareStatement(sql.toString())) {
            bind(st, params);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    List<MatchInfo> list(String fromTs, String toTs, boolean ascending, int limit, int offset) throws SQLException {
        StringBuilder sql = new StringBuilder(MATCH_SELECT).append("WHERE 1=1");
        List<String> params = new ArrayList<>();
        appendTimeFilter(sql, params, fromTs, toTs);
        String dir = ascending ? "ASC" : "DESC"; // chi 2 gia tri co dinh
        sql.append(" ORDER BY m.created_at ").append(dir).append(", m.match_id ").append(dir);
        sql.append(" LIMIT ? OFFSET ?");

        List<MatchInfo> out = new ArrayList<>();
        try (Connection c = open(); PreparedStatement st = c.prepareStatement(sql.toString())) {
            int i = bind(st, params);
            st.setInt(i++, limit);
            st.setInt(i, offset);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    out.add(new MatchInfo(rs.getString("match_id"), rs.getString("received_at"), rs.getString("csv_file_path")));
                }
            }
        }
        return out;
    }

    /** Tra ve null neu khong co tran nay. */
    MatchInfo find(String matchId) throws SQLException {
        try (Connection c = open(); PreparedStatement st = c.prepareStatement(MATCH_SELECT + "WHERE m.match_id = ?")) {
            st.setString(1, matchId);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) return null;
                return new MatchInfo(rs.getString("match_id"), rs.getString("received_at"), rs.getString("csv_file_path"));
            }
        }
    }

    private static void appendTimeFilter(StringBuilder sql, List<String> params, String fromTs, String toTs) {
        if (fromTs != null) {
            sql.append(" AND m.created_at >= ?");
            params.add(fromTs);
        }
        if (toTs != null) {
            sql.append(" AND m.created_at < ?");
            params.add(toTs);
        }
    }

    /** Gan cac tham so chuoi, tra ve chi so tham so ke tiep. */
    private static int bind(PreparedStatement st, List<String> params) throws SQLException {
        int i = 1;
        for (String p : params) {
            st.setString(i++, p);
        }
        return i;
    }
}
