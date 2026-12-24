package com.openbravo.pos.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class FiscalSigner {

    private static final String GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000";
    private final String secretKey;
    private final String keyVersion;

    public FiscalSigner(String secretKey, String keyVersion) {
        this.secretKey = secretKey;
        this.keyVersion = (keyVersion != null && !keyVersion.isBlank()) ? keyVersion : "V1";
    }

    public String getGenesisHash() {
        return GENESIS_HASH;
    }

    /**
     * Récupère dynamiquement la clé secrète correspondant à la version stockée en
     * base (ex: V1 -> OPENBRAVO_FISCAL_KEY_V1)
     */
    private static FiscalSigner getVerifierForVersion(String keyVersion) {
        String ver = (keyVersion != null && !keyVersion.isBlank()) ? keyVersion.trim().toUpperCase() : "V1";

        // 1. Chercher d'abord une clé spécifique à la version (ex:
        // OPENBRAVO_FISCAL_KEY_V2)
        String key = System.getenv("OPENBRAVO_FISCAL_KEY_" + ver);

        // 2. Rétrocompatibilité : si V1 et pas de _V1 défini, utiliser
        // OPENBRAVO_FISCAL_KEY
        if ((key == null || key.isBlank()) && "V1".equals(ver)) {
            key = System.getenv("OPENBRAVO_FISCAL_KEY");
        }

        if (key == null || key.isBlank()) {
            throw new IllegalStateException("Clé fiscale introuvable pour la version '" + ver +
                    "' (définissez OPENBRAVO_FISCAL_KEY_" + ver + " ou OPENBRAVO_FISCAL_KEY).");
        }

        return new FiscalSigner(key, ver);
    }

    /**
     * Signe et insère un ticket ou un avoir (CREDIT_NOTE) en incluant toutes ses
     * lignes, taxes et paiements.
     */
    public String signAndInsertTicket(Connection conn, String docType, String receiptId) throws Exception {
        String prevHash = GENESIS_HASH;
        BigDecimal prevGrandTotal = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);

        String lastSigSql = "SELECT CURR_HASH, GRAND_TOTAL_TTC FROM FISCAL_SIGNATURES ORDER BY ID DESC LIMIT 1 FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(lastSigSql);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                prevHash = rs.getString("CURR_HASH");
                prevGrandTotal = rs.getBigDecimal("GRAND_TOTAL_TTC").setScale(4, RoundingMode.HALF_UP);
            }
        }

        Timestamp docDate = getReceiptDate(conn, receiptId);
        if (docDate == null) {
            throw new IllegalStateException("[SIGN ERROR] Reçu introuvable dans RECEIPTS pour ID=" + receiptId);
        }

        BigDecimal totalTtc = computeTicketTotalTTC(conn, receiptId);
        BigDecimal newGrandTotal = prevGrandTotal.add(totalTtc).setScale(4, RoundingMode.HALF_UP);

        String canonicalPayload = buildCanonicalPayload(conn, docType, receiptId, docDate, totalTtc, newGrandTotal,
                prevHash);
        String currHash = hmacSha256(canonicalPayload);

        String insertSql = "INSERT INTO FISCAL_SIGNATURES " +
                "(DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH, KEY_VERSION) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, docType);
            ps.setString(2, receiptId);
            ps.setTimestamp(3, docDate);
            ps.setBigDecimal(4, totalTtc);
            ps.setBigDecimal(5, newGrandTotal);
            ps.setString(6, prevHash);
            ps.setString(7, currHash);
            ps.setString(8, this.keyVersion);
            ps.executeUpdate();
        }

        return currHash;
    }

    /**
     * Utilisé par DataLogicSales.logJetEvent()
     */
    public String computeHash(String docType, String docId, Timestamp docDate,
            BigDecimal totalTtc, BigDecimal grandTotalTtc, String prevHash) throws SQLException {
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
            String payload = docType + "|" + docId + "|" + sdf.format(docDate) + "|" +
                    formatDec(totalTtc) + "|" + formatDec(grandTotalTtc) + "|" + prevHash;
            return hmacSha256(payload);
        } catch (Exception e) {
            throw new SQLException("Erreur de calcul cryptographique HMAC", e);
        }
    }

    /**
     * Audit fiscal complet avec diagnostic ultra-verbeux pour localiser précisément
     * toute anomalie.
     */
    public static AuditResult verifyFiscalChain(Connection conn) {
        StringBuilder traceLog = new StringBuilder();
        traceLog.append("=== DÉBUT DU DIAGNOSTIC D'AUDIT FISCAL ===\n");

        String fiscalKey = System.getenv("OPENBRAVO_FISCAL_KEY");
        if (fiscalKey == null || fiscalKey.isBlank()) {
            return new AuditResult(false,
                    "[ÉTAPE 0 - CONFIGURATION] Variable d'environnement OPENBRAVO_FISCAL_KEY absente ou vide.");
        }

        String expectedPrevHash = GENESIS_HASH;
        BigDecimal runningGrandTotal = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        int checkedCount = 0;

        String sql = "SELECT ID, DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH, KEY_VERSION "
                +
                "FROM FISCAL_SIGNATURES ORDER BY ID ASC";

        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {

            while (rs.next()) {
                checkedCount++;
                int sigId = rs.getInt("ID");
                String docType = rs.getString("DOC_TYPE");
                String docId = rs.getString("DOC_ID");
                Timestamp storedDate = rs.getTimestamp("DOC_DATE");
                BigDecimal storedTotal = rs.getBigDecimal("TOTAL_TTC").setScale(4, RoundingMode.HALF_UP);
                BigDecimal storedGrandTotal = rs.getBigDecimal("GRAND_TOTAL_TTC").setScale(4, RoundingMode.HALF_UP);
                String storedPrevHash = rs.getString("PREV_HASH");
                String storedCurrHash = rs.getString("CURR_HASH");
                String keyVer = rs.getString("KEY_VERSION");
                String ticketHumanNum = getHumanTicketNumber(conn, docId);
                String contextHeader = String.format("[Sig ID=%d | Type=%s | Ticket N°=%s | UUID=%s | Key=%s]",
                        sigId, docType, ticketHumanNum, docId, keyVer);
        
                FiscalSigner verifier = getVerifierForVersion(keyVer);

                // ÉTAPE 1 : Vérification du chaînage (PREV_HASH)
                if (!expectedPrevHash.equals(storedPrevHash)) {
                    return new AuditResult(false, traceLog.toString() +
                            "\n[ÉCHEC ÉTAPE 1 - RUPTURE DE CHAÎNAGE] " + contextHeader +
                            "\n -> PREV_HASH attendu (CURR_HASH précédent) : " + expectedPrevHash +
                            "\n -> PREV_HASH trouvé dans FISCAL_SIGNATURES   : " + storedPrevHash +
                            "\n -> Cause probable : Suppression d'une ligne dans FISCAL_SIGNATURES ou réécriture manuelle du hash.");
                }

                if ("TICKET".equals(docType) || "CREDIT_NOTE".equals(docType)) {
                    // ÉTAPE 2 : Existence du reçu et intégrité de l'horodatage
                    Timestamp actualDate = getReceiptDate(conn, docId);
                    if (actualDate == null) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 2 - DOCUMENT SUPPRIMÉ] " + contextHeader +
                                "\n -> Le reçu n'existe plus dans la table RECEIPTS !");
                    }
                    if (!actualDate.equals(storedDate)) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 2 - HORODATAGE ALTÉRÉ] " + contextHeader +
                                "\n -> Date signée (FISCAL_SIGNATURES) : " + storedDate +
                                "\n -> Date réelle (RECEIPTS.DATENEW)  : " + actualDate);
                    }

                    // ÉTAPE 3 : Recalcul du Total TTC réel depuis TICKETLINES + TAXES
                    BigDecimal actualTotalTtc = computeTicketTotalTTC(conn, docId);
                    if (actualTotalTtc.compareTo(storedTotal) != 0) {
                        BigDecimal diff = actualTotalTtc.subtract(storedTotal);
                        String linesDump = dumpTicketLinesDetail(conn, docId);
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 3 - MONTANT TICKET ALTÉRÉ] " + contextHeader +
                                "\n -> Total TTC signé (FISCAL_SIGNATURES) : " + storedTotal +
                                "\n -> Total TTC recalculé (TICKETLINES)   : " + actualTotalTtc +
                                "\n -> Écart détecté (DIFF)                : " + diff +
                                "\n -> Détail actuel des lignes en base    :\n" + linesDump);
                    }

                    // ÉTAPE 4 : Vérification de la cohérence des règlements (PAYMENTS)
                    BigDecimal paidTotal = computePaymentsTotal(conn, docId);
                    if (paidTotal.compareTo(actualTotalTtc) != 0) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 4 - PAIEMENTS INCOHÉRENTS] " + contextHeader +
                                "\n -> Total TTC des lignes (TICKETLINES) : " + actualTotalTtc +
                                "\n -> Total encaissé (PAYMENTS)          : " + paidTotal +
                                "\n -> Écart paiement                     : " + paidTotal.subtract(actualTotalTtc));
                    }

                    // ÉTAPE 5 : Vérification du Grand Total perpétuel cumulé
                    runningGrandTotal = runningGrandTotal.add(actualTotalTtc).setScale(4, RoundingMode.HALF_UP);
                    if (runningGrandTotal.compareTo(storedGrandTotal) != 0) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 5 - GRAND TOTAL PERPÉTUEL ALTÉRÉ] " + contextHeader +
                                "\n -> Grand Total attendu (cumul calculé) : " + runningGrandTotal +
                                "\n -> Grand Total stocké en base          : " + storedGrandTotal);
                    }

                    // ÉTAPE 6 : Recalcul complet de l'empreinte HMAC-SHA256 (lignes + taxes +
                    // paiements)
                    String recalculatedPayload = buildCanonicalPayload(

                            conn, docType, docId, actualDate, actualTotalTtc, runningGrandTotal, storedPrevHash);
                    String recalculatedHash = verifier.hmacSha256(recalculatedPayload);
                    if (!recalculatedHash.equals(storedCurrHash)) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 6 - SIGNATURE HMAC INVALIDE (ALTÉRATION INTERNE)] " + contextHeader +
                                "\n -> Le total TTC est identique, mais le détail interne (produit, quantité, taxe ou paiement) a été modifié !"
                                +
                                "\n -> Hash stocké (CURR_HASH) : " + storedCurrHash +
                                "\n -> Hash recalculé          : " + recalculatedHash +
                                "\n -> Chaîne canonique recalculée :\n    " + recalculatedPayload);
                    }
                }
                traceLog.append("OK -> ").append(contextHeader)
                        .append(" | TTC=").append(storedTotal)
                        .append(" | GrandTotal=").append(storedGrandTotal).append("\n");
                expectedPrevHash = storedCurrHash;
            }
            traceLog.append("=== RÉSULTAT : 100% INTÈGRE (").append(checkedCount)
                    .append(" enregistrements vérifiés) ===");
            return new AuditResult(true, traceLog.toString());
        } catch (Exception e) {
            return new AuditResult(false, traceLog.toString() +
                    "\n[ERREUR TECHNIQUE SQL/CRYPTO] Exception à l'enregistrement #" + checkedCount +
                    "\n -> Type    : " + e.getClass().getName() +
                    "\n -> Message : " + e.getMessage());
        }
    }

    /**
     * Affiche le détail lisible des lignes d'un ticket en cas d'erreur de montant
     */
    private static String dumpTicketLinesDetail(Connection conn, String receiptId) {
        StringBuilder sb = new StringBuilder();
        String sql = "SELECT tl.LINE, COALESCE(p.NAME, tl.PRODUCT, 'SANS_NOM') AS PNAME, tl.UNITS, tl.PRICE, t.NAME AS TAXNAME, t.RATE "
                +
                "FROM TICKETLINES tl " +
                "LEFT JOIN PRODUCTS p ON tl.PRODUCT = p.ID " +
                "JOIN TAXES t ON tl.TAXID = t.ID " +
                "WHERE tl.TICKET = ? ORDER BY tl.LINE ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, receiptId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    BigDecimal u = rs.getBigDecimal("UNITS");
                    BigDecimal pr = rs.getBigDecimal("PRICE");
                    BigDecimal r = rs.getBigDecimal("RATE");
                    BigDecimal lineTtc = u.multiply(pr).multiply(BigDecimal.ONE.add(r)).setScale(4,
                            RoundingMode.HALF_UP);
                    sb.append(String.format("    * Ligne %d : %s | Qté=%s | PU_HT=%s | TVA=%s (%s) | Total_TTC=%s\n",
                            rs.getInt("LINE"), rs.getString("PNAME"), u, pr, rs.getString("TAXNAME"), r, lineTtc));
                }
            }
        } catch (SQLException e) {
            sb.append("    (Impossible de lire le détail des lignes : ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
    }

    private static String getHumanTicketNumber(Connection conn, String receiptId) {
        String sql = "SELECT TICKETTYPE, TICKETID FROM TICKETS WHERE ID = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, receiptId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt("TICKETID") + " (Type=" + rs.getInt("TICKETTYPE") + ")";
                }
            }
        } catch (SQLException ignored) {
        }
        return "INCONNU";
    }

    private static String buildCanonicalPayload(
            Connection conn, String docType, String docId, Timestamp docDate,
            BigDecimal totalTtc, BigDecimal grandTotalTtc, String prevHash) throws SQLException {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        StringBuilder sb = new StringBuilder();
        sb.append(docType).append("|")
                .append(docId).append("|")
                .append(sdf.format(docDate)).append("|")
                .append(formatDec(totalTtc)).append("|")
                .append(formatDec(grandTotalTtc)).append("|")
                .append(prevHash).append("#LINES:");
        String linesSql = "SELECT tl.LINE, COALESCE(tl.PRODUCT, 'NULL') AS PROD, tl.UNITS, tl.PRICE, tl.TAXID, t.RATE "
                +
                "FROM TICKETLINES tl JOIN TAXES t ON tl.TAXID = t.ID " +
                "WHERE tl.TICKET = ? ORDER BY tl.LINE ASC";
        try (PreparedStatement ps = conn.prepareStatement(linesSql)) {
            ps.setString(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getInt("LINE")).append(":")
                            .append(rs.getString("PROD")).append(":")
                            .append(formatDec(rs.getBigDecimal("UNITS"))).append(":")
                            .append(formatDec(rs.getBigDecimal("PRICE"))).append(":")
                            .append(rs.getString("TAXID")).append(":")
                            .append(formatDec(rs.getBigDecimal("RATE"))).append(";");
                }
            }
        }
        sb.append("#TAXES:");
        String taxSql = "SELECT TAXID, BASE, AMOUNT FROM TAXLINES WHERE RECEIPT = ? ORDER BY TAXID ASC, ID ASC";
        try (PreparedStatement ps = conn.prepareStatement(taxSql)) {
            ps.setString(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getString("TAXID")).append(":")
                            .append(formatDec(rs.getBigDecimal("BASE"))).append(":")
                            .append(formatDec(rs.getBigDecimal("AMOUNT"))).append(";");
                }
            }
        }
        sb.append("#PAYMENTS:");
        String paySql = "SELECT PAYMENT, TOTAL FROM PAYMENTS WHERE RECEIPT = ? ORDER BY ID ASC";
        try (PreparedStatement ps = conn.prepareStatement(paySql)) {
            ps.setString(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getString("PAYMENT")).append(":")
                            .append(formatDec(rs.getBigDecimal("TOTAL"))).append(";");
                }
            }
        }
        return sb.toString();
    }

    private static BigDecimal computeTicketTotalTTC(Connection conn, String receiptId) throws SQLException {
        String sql = "SELECT tl.UNITS, tl.PRICE, t.RATE FROM TICKETLINES tl JOIN TAXES t ON tl.TAXID = t.ID WHERE tl.TICKET = ?";
        BigDecimal total = BigDecimal.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, receiptId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    BigDecimal units = rs.getBigDecimal("UNITS");
                    BigDecimal priceHt = rs.getBigDecimal("PRICE");
                    BigDecimal rate = rs.getBigDecimal("RATE");
                    BigDecimal lineTtc = units.multiply(priceHt).multiply(BigDecimal.ONE.add(rate));
                    total = total.add(lineTtc);
                }
            }
        }
        return total.setScale(4, RoundingMode.HALF_UP);
    }

    private static BigDecimal computePaymentsTotal(Connection conn, String receiptId) throws SQLException {
        String sql = "SELECT COALESCE(SUM(TOTAL), 0) FROM PAYMENTS WHERE RECEIPT = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, receiptId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next())
                    return rs.getBigDecimal(1).setScale(4, RoundingMode.HALF_UP);
            }
        }
        return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
    }

    private static Timestamp getReceiptDate(Connection conn, String receiptId) throws SQLException {
        String sql = "SELECT DATENEW FROM RECEIPTS WHERE ID = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, receiptId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next())
                    return rs.getTimestamp("DATENEW");
            }
        }
        return null;
    }

    private static String formatDec(BigDecimal val) {
        if (val == null)
            return "0.0000";
        return String.format(Locale.US, "%.4f", val.setScale(4, RoundingMode.HALF_UP));
    }

    private String hmacSha256(String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        SecretKeySpec secretKeySpec = new SecretKeySpec(this.secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        mac.init(secretKeySpec);
        byte[] hashBytes = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(64);
        for (byte b : hashBytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public static class AuditResult {
        public final boolean valid;
        public final String message;

        public AuditResult(boolean valid, String message) {
            this.valid = valid;
            this.message = message;
        }
    }
}