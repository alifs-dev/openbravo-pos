package com.openbravo.pos.util;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.Date;

public class FiscalArchiver {

    /**
     * Exporte l'archive fiscale complète sur une période donnée, génère le scellement SHA-256
     * et enregistre l'événement dans le JET (Journal d'Événements Techniques).
     */
    public static ArchiveResult exportFiscalArchive(
            Connection conn, File targetDir, Date dateStart, Date dateEnd, String userId, String hostName) throws Exception {

        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw new Exception("Impossible de créer le dossier d'archive : " + targetDir.getAbsolutePath());
        }

        SimpleDateFormat fileFmt = new SimpleDateFormat("yyyyMMdd_HHmmss");
        SimpleDateFormat sqlFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String timestampStr = fileFmt.format(new Date());

        File archiveFile = new File(targetDir, "ARCHIVE_FISCALE_" + timestampStr + ".csv");
        File sealFile = new File(targetDir, "ARCHIVE_FISCALE_" + timestampStr + ".sha256");

        int recordCount = 0;

        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(archiveFile), StandardCharsets.UTF_8))) {

            // En-tête de l'archive
            writer.write("ID_SIG;DOC_TYPE;DOC_ID;DOC_DATE;TOTAL_TTC;GRAND_TOTAL_TTC;PREV_HASH;CURR_HASH;KEY_VERSION");
            writer.newLine();

            String sql = "SELECT ID, DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH, KEY_VERSION " +
                         "FROM FISCAL_SIGNATURES " +
                         "WHERE DOC_DATE >= ? AND DOC_DATE <= ? " +
                         "ORDER BY ID ASC";

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setTimestamp(1, new Timestamp(dateStart.getTime()));
                ps.setTimestamp(2, new Timestamp(dateEnd.getTime()));

                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recordCount++;
                        String line = String.format("%d;%s;%s;%s;%s;%s;%s;%s;%s",
                                rs.getInt("ID"),
                                rs.getString("DOC_TYPE"),
                                rs.getString("DOC_ID"),
                                sqlFmt.format(rs.getTimestamp("DOC_DATE")),
                                rs.getBigDecimal("TOTAL_TTC").toPlainString(),
                                rs.getBigDecimal("GRAND_TOTAL_TTC").toPlainString(),
                                rs.getString("PREV_HASH"),
                                rs.getString("CURR_HASH"),
                                rs.getString("KEY_VERSION")
                        );
                        writer.write(line);
                        writer.newLine();
                    }
                }
            }
        }

        // Calculer le hash SHA-256 du fichier généré pour le scellement externe
        String fileHash = computeFileSha256(archiveFile);

        try (BufferedWriter sealWriter = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(sealFile), StandardCharsets.UTF_8))) {
            sealWriter.write(fileHash + " *" + archiveFile.getName());
            sealWriter.newLine();
        }

        // Enregistrer obligatoirement l'archivage dans JET_EVENTS (chaîné)
        String details = String.format("Archive=%s | Lignes=%d | SHA256=%s",
                archiveFile.getName(), recordCount, fileHash);
        logJetEvent(conn, "ARCHIVE", userId, hostName, details);

        return new ArchiveResult(archiveFile, sealFile, fileHash, recordCount);
    }

    /**
     * Insère un événement chaîné dans la table JET_EVENTS
     */
    public static void logJetEvent(Connection conn, String eventCode, String userId, String hostName, String details) throws Exception {
        String prevHash = "0000000000000000000000000000000000000000000000000000000000000000";

        String lastSql = "SELECT CURR_HASH FROM JET_EVENTS ORDER BY ID DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(lastSql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                prevHash = rs.getString("CURR_HASH");
            }
        }

        Timestamp now = new Timestamp(System.currentTimeMillis());
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String payload = sdf.format(now) + "|" + eventCode + "|" + userId + "|" + hostName + "|" + details + "|" + prevHash;
        String currHash = sha256String(payload);

        String insertSql = "INSERT INTO JET_EVENTS (EVENT_DATE, EVENT_CODE, USER_ID, HOST_NAME, DETAILS, PREV_HASH, CURR_HASH) " +
                           "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setTimestamp(1, now);
            ps.setString(2, eventCode);
            ps.setString(3, userId != null ? userId : "SYSTEM");
            ps.setString(4, hostName != null ? hostName : "UNKNOWN");
            ps.setString(5, details);
            ps.setString(6, prevHash);
            ps.setString(7, currHash);
            ps.executeUpdate();
        }
    }

    private static String computeFileSha256(File file) throws Exception {
        byte[] fileBytes = Files.readAllBytes(file.toPath());
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hashBytes = digest.digest(fileBytes);
        return bytesToHex(hashBytes);
    }

    private static String sha256String(String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return bytesToHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public static class ArchiveResult {
        public final File archiveFile;
        public final File sealFile;
        public final String sha256;
        public final int recordCount;

        public ArchiveResult(File archiveFile, File sealFile, String sha256, int recordCount) {
            this.archiveFile = archiveFile;
            this.sealFile = sealFile;
            this.sha256 = sha256;
            this.recordCount = recordCount;
        }
    }
}