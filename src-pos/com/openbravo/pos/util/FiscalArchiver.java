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
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * Générateur d'archives fiscales scellées (Critères Conservation & Archivage ISCA / BOFiP).
 */
public final class FiscalArchiver {

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    private final FiscalSigner signer;

    public FiscalArchiver(FiscalSigner signer) {
        this.signer = signer;
    }

    /**
     * Vérifie la chaîne fiscale, exporte l'archive XML sur la période [start, end]
     * et crée un fichier .sha256 contenant l'empreinte d'intégrité de l'archive.
     */
    public File exportFiscalArchive(Connection conn, File outputDir, Timestamp start, Timestamp end) throws Exception {
        // 1. Audit obligatoire de la chaîne avant archivage
        FiscalSigner.AuditResult audit = signer.verifyFullChain(conn);
        if (!audit.valid()) {
            throw new IllegalStateException("Archivage refusé : chaîne fiscale corrompue (" + audit.message() + ")");
        }

        if (!outputDir.exists() && !outputDir.mkdirs()) {
            throw new IllegalStateException("Impossible de créer le dossier d'archives : " + outputDir.getAbsolutePath());
        }

        String timestampTag = FILE_TS.format(Instant.now());
        File xmlFile = new File(outputDir, "archive_fiscale_" + timestampTag + ".xml");

        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(xmlFile), StandardCharsets.UTF_8))) {

            writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
            writer.write("<FiscalArchive generatedAt=\"" + Instant.now() + "\" periodStart=\"" + start.toInstant() + "\" periodEnd=\"" + end.toInstant() + "\">\n");
            writer.write("  <ChainAudit valid=\"true\" verifiedRecords=\"" + audit.verifiedRecords() + "\"/>\n");

            // 2. Export des signatures fiscales (Tickets, Avoirs, Clôtures Z)
            writer.write("  <FiscalSignatures>\n");
            String sigSql = "SELECT ID, DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH, KEY_VERSION "
                          + "FROM FISCAL_SIGNATURES WHERE DOC_DATE BETWEEN ? AND ? ORDER BY ID ASC";
            try (PreparedStatement ps = conn.prepareStatement(sigSql)) {
                ps.setTimestamp(1, start);
                ps.setTimestamp(2, end);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        writer.write(String.format(
                                "    <Record id=\"%d\" type=\"%s\" docId=\"%s\" date=\"%s\" totalTTC=\"%s\" grandTotalTTC=\"%s\" prevHash=\"%s\" currHash=\"%s\" keyVer=\"%s\"/>\n",
                                rs.getLong("ID"),
                                escapeXml(rs.getString("DOC_TYPE")),
                                escapeXml(rs.getString("DOC_ID")),
                                rs.getTimestamp("DOC_DATE").toInstant(),
                                rs.getBigDecimal("TOTAL_TTC").toPlainString(),
                                rs.getBigDecimal("GRAND_TOTAL_TTC").toPlainString(),
                                rs.getString("PREV_HASH"),
                                rs.getString("CURR_HASH"),
                                escapeXml(rs.getString("KEY_VERSION"))
                        ));
                    }
                }
            }
            writer.write("  </FiscalSignatures>\n");

            // 3. Export du Journal d'Événements Techniques (JET)
            writer.write("  <JetEvents>\n");
            String jetSql = "SELECT ID, EVENT_DATE, EVENT_CODE, USER_ID, HOST_NAME, DETAILS, PREV_HASH, CURR_HASH "
                          + "FROM JET_EVENTS WHERE EVENT_DATE BETWEEN ? AND ? ORDER BY ID ASC";
            try (PreparedStatement ps = conn.prepareStatement(jetSql)) {
                ps.setTimestamp(1, start);
                ps.setTimestamp(2, end);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        writer.write(String.format(
                                "    <Event id=\"%d\" date=\"%s\" code=\"%s\" user=\"%s\" host=\"%s\" prevHash=\"%s\" currHash=\"%s\">%s</Event>\n",
                                rs.getLong("ID"),
                                rs.getTimestamp("EVENT_DATE").toInstant(),
                                escapeXml(rs.getString("EVENT_CODE")),
                                escapeXml(rs.getString("USER_ID")),
                                escapeXml(rs.getString("HOST_NAME")),
                                rs.getString("PREV_HASH"),
                                rs.getString("CURR_HASH"),
                                escapeXml(rs.getString("DETAILS"))
                        ));
                    }
                }
            }
            writer.write("  </JetEvents>\n");
            writer.write("</FiscalArchive>\n");
        }

        // 4. Génération de l'empreinte SHA-256 de l'archive complète
        byte[] fileBytes = Files.readAllBytes(xmlFile.toPath());
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(fileBytes);
        String archiveHash = HexFormat.of().formatHex(sha256);

        File hashFile = new File(outputDir, xmlFile.getName() + ".sha256");
        Files.writeString(hashFile.toPath(), archiveHash + "  " + xmlFile.getName() + "\n", StandardCharsets.UTF_8);

        return xmlFile;
    }

    private String escapeXml(String input) {
        if (input == null) return "";
        return input.replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                    .replace("\"", "&quot;")
                    .replace("'", "&apos;");
    }
}