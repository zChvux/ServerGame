package com.pvelogserver.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.logging.Logger;

/**
 * Ghi nhan 1 tran vao MySQL (bang matches): match_id + duong dan file CSV da luu tren dia.
 *
 * KHONG DOC NOI DUNG CSV. Noi dung file duoc giu nguyen ban goc tren dia va API tra lai
 * dung file do. Nho vay server khong phu thuoc cac cot cua log (log v0, v1, v2... deu duoc), va khi
 * Core doi cot thi server khong hong. (Ban cu doc tung cot theo vi tri nen khong nhap duoc log v1:
 * cot 2 la match_id dang chu bi doc nhu so -> NumberFormatException.)
 *
 * CHONG NHAP TRUNG: moi match_id chi duoc ghi nhan 1 lan.
 *   - matchExists(): kiem tra nhanh truoc khi luu file (truong hop thuong gap: client retry).
 *   - Bang matches co PRIMARY KEY (match_id): 2 lan gui den DUNG CUNG LUC thi MySQL tu choi lan sau
 *     (loi 1062) -> DuplicateMatchException.
 */
public class DbImporter {
    private static final Logger LOGGER = Logger.getLogger(DbImporter.class.getName());

    // Ma loi cua MySQL cho "Duplicate entry ... for key ..."
    private static final int MYSQL_ERR_DUPLICATE_ENTRY = 1062;

    private static final String SELECT_MATCH_SQL =
            "SELECT 1 FROM matches WHERE match_id = ?";

    // Dung cho PendingImportJob: file nay da duoc ghi nhan chua? (theo match_id HOAC theo duong dan file)
    private static final String SELECT_IMPORTED_SQL =
            "SELECT 1 FROM matches WHERE match_id = ? OR csv_file_path = ? LIMIT 1";

    // Khong dung INSERT IGNORE: can MySQL bao loi khi trung de biet ma bo qua
    private static final String INSERT_MATCH_SQL =
            "INSERT INTO matches (match_id, csv_file_path) VALUES (?, ?)";

    /** Bao hieu tran nay da duoc ghi nhan truoc do (khong phai loi he thong). */
    public static class DuplicateMatchException extends Exception {
        private static final long serialVersionUID = 1L;

        public DuplicateMatchException(String matchId) {
            super("Tran '" + matchId + "' da ton tai trong DB");
        }
    }

    /** Kiem tra match_id da co trong bang matches chua. Nem exception neu khong ket noi duoc DB. */
    public static boolean matchExists(String matchId) throws Exception {
        try (Connection conn = open(); PreparedStatement stmt = conn.prepareStatement(SELECT_MATCH_SQL)) {
            stmt.setString(1, matchId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Tran nay (hoac chinh file CSV nay) da duoc ghi nhan chua?
     * Kiem tra ca duong dan file de khong ghi nhan lai 1 file da co duoi match_id khac.
     */
    public static boolean isAlreadyImported(String matchId, String csvFilePath) throws Exception {
        try (Connection conn = open(); PreparedStatement stmt = conn.prepareStatement(SELECT_IMPORTED_SQL)) {
            stmt.setString(1, matchId);
            stmt.setString(2, csvFilePath);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Ghi nhan tran vao MySQL (giu ten "importCsvFile" de cac lop goi no khong phai doi).
     * Chi can file ton tai tren dia; noi dung file khong duoc doc.
     */
    public static void importCsvFile(String matchId, String csvFilePath) throws Exception {
        try (Connection conn = open(); PreparedStatement stmt = conn.prepareStatement(INSERT_MATCH_SQL)) {
            stmt.setString(1, matchId);
            stmt.setString(2, csvFilePath);
            try {
                stmt.executeUpdate();
            } catch (SQLException e) {
                if (e.getErrorCode() == MYSQL_ERR_DUPLICATE_ENTRY) {
                    throw new DuplicateMatchException(matchId);
                }
                throw e;
            }
            LOGGER.info("Import thanh cong tran " + matchId + " (ghi nhan vao MySQL, file " + csvFilePath + ")");
        } catch (DuplicateMatchException e) {
            throw e; // giu nguyen de ClientHandler/Job phan biet voi loi DB that su
        } catch (Exception e) {
            throw new Exception("Loi ghi nhan tran vao DB: " + csvFilePath, e);
        }
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(DbConfig.getUrl(), DbConfig.getUser(), DbConfig.getPassword());
    }
}