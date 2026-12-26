package com.openbravo.pos.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class FiscalSigner {

    private static final String GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000";
    private static final String ENV_PREFIX = "OPENBRAVO_FISCAL_KEY_V";

    private final String secretKey;
    private final String keyVersion;

    public FiscalSigner(String secretKey, String keyVersion) {
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalArgumentException("La clé secrète fiscale ne peut pas être vide.");
        }
        if (keyVersion == null || !keyVersion.matches("^V\\d+$")) {
            throw new IllegalArgumentException("Format de version invalide (attendu V1, V2, ...) : " + keyVersion);
        }
        this.secretKey = secretKey;
        this.keyVersion = keyVersion;
    }

    public String getGenesisHash() {
        return GENESIS_HASH;
    }

    /**
     * Détecte automatiquement la version la plus élevée parmi les variables
     * OPENBRAVO_FISCAL_KEY_Vx
     */
    public static FiscalSigner getActiveSigner() {
        int maxVersion = -1;
        String activeSecret = null;

        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            String envName = entry.getKey();
            if (envName.startsWith(ENV_PREFIX)) {
                String numPart = envName.substring(ENV_PREFIX.length());
                if (numPart.matches("\\d+") && entry.getValue() != null && !entry.getValue().isBlank()) {
                    int verNum = Integer.parseInt(numPart);
                    if (verNum > maxVersion) {
                        maxVersion = verNum;
                        activeSecret = entry.getValue().trim();
                    }
                }
            }
        }

        if (maxVersion == -1 || activeSecret == null) {
            throw new IllegalStateException(
                    "Aucune clé fiscale trouvée dans l'environnement (attendu : OPENBRAVO_FISCAL_KEY_V1, V2, ...).");
        }

        return new FiscalSigner(activeSecret, "V" + maxVersion);
    }

    /**
     * Signe et insère une clôture périodique (Z_DAY, Z_MONTH, Z_YEAR).
     * Note : Une clôture Z scelle le total de la période et conserve le
     * GRAND_TOTAL_TTC perpétuel sans le doubler.
     */
    public String signAndInsertClosure(Connection conn, String docType, String docId,
            Timestamp docDate, BigDecimal periodTotalTtc) throws Exception {

        // 0. AUDIT PRÉALABLE OBLIGATOIRE : Interdire toute clôture si la chaîne est
        // corrompue
        AuditResult preCheck = verifyFiscalChain(conn);
        if (!preCheck.valid) {
            // Extraire uniquement la cause de l'échec sans tout le journal des lignes "OK"
            String errorSummary = preCheck.message;
            int failIdx = errorSummary.indexOf("[ÉCHEC");
            if (failIdx == -1) {
                failIdx = errorSummary.indexOf("[ERREUR");
            }
            if (failIdx != -1) {
                errorSummary = errorSummary.substring(failIdx);
            }
            throw new IllegalStateException(
                    "Clôture impossible : la chaîne fiscale présente une anomalie d'intégrité.\n\n" + errorSummary);
        }

        String prevHash = GENESIS_HASH;
        BigDecimal currentGrandTotal = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        
        String dbProduct = conn.getMetaData().getDatabaseProductName();
        boolean isSQLite = "SQLite".equalsIgnoreCase(dbProduct);
        
        String lastSigSql = "SELECT CURR_HASH, GRAND_TOTAL_TTC FROM FISCAL_SIGNATURES ORDER BY ID DESC LIMIT 1 " + (isSQLite ? "" : " FOR UPDATE");
        try (PreparedStatement ps = conn.prepareStatement(lastSigSql);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                prevHash = rs.getString("CURR_HASH");
                currentGrandTotal = rs.getBigDecimal("GRAND_TOTAL_TTC").setScale(4, RoundingMode.HALF_UP);
            }
        }

        BigDecimal cleanPeriodTotal = (periodTotalTtc != null ? periodTotalTtc : BigDecimal.ZERO)
                .setScale(4, RoundingMode.HALF_UP);

        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String payload = docType + "|" + docId + "|" + sdf.format(docDate) + "|" +
                formatDec(cleanPeriodTotal) + "|" + formatDec(currentGrandTotal) + "|" + prevHash;
        String currHash = hmacSha256(payload);

        String insertSql = "INSERT INTO FISCAL_SIGNATURES " +
                "(DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH, KEY_VERSION) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, docType);
            ps.setString(2, docId);
            ps.setTimestamp(3, docDate);
            ps.setBigDecimal(4, cleanPeriodTotal);
            ps.setBigDecimal(5, currentGrandTotal);
            ps.setString(6, prevHash);
            ps.setString(7, currHash);
            ps.setString(8, this.keyVersion);
            ps.executeUpdate();
        }

        return currHash;
    }

    /**
     * Charge strictement la variable OPENBRAVO_FISCAL_KEY_Vx correspondant à la
     * version stockée en base
     */
    private static FiscalSigner getVerifierForVersion(String keyVersion) {
        if (keyVersion == null || !keyVersion.matches("^V\\d+$")) {
            throw new IllegalStateException("Version de clé invalide en base : " + keyVersion);
        }

        String envName = "OPENBRAVO_FISCAL_KEY_" + keyVersion;
        String secret = System.getenv(envName);

        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("Variable d'environnement manquante pour l'audit : " + envName);
        }

        return new FiscalSigner(secret.trim(), keyVersion);
    }

    public String getKeyVersion() {
        return this.keyVersion;
    }

    /**
     * Signe et insère un ticket ou un avoir (CREDIT_NOTE) en incluant toutes ses
     * lignes, taxes et paiements.
     */
    public String signAndInsertTicket(Connection conn, String docType, String receiptId) throws Exception {
        String prevHash = GENESIS_HASH;
        BigDecimal prevGrandTotal = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        
        String dbProduct = conn.getMetaData().getDatabaseProductName();
        boolean isSQLite = "SQLite".equalsIgnoreCase(dbProduct);
        
        String lastSigSql = "SELECT CURR_HASH, GRAND_TOTAL_TTC FROM FISCAL_SIGNATURES ORDER BY ID DESC LIMIT 1 " + (isSQLite ? "" : " FOR UPDATE");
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
     * Audit fiscal complet avec diagnostic verbeux
     */
    public static AuditResult verifyFiscalChain(Connection conn) {
        StringBuilder traceLog = new StringBuilder();
        traceLog.append("=== DÉBUT DU DIAGNOSTIC D'AUDIT FISCAL ===\n");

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

                FiscalSigner verifier = getVerifierForVersion(keyVer);

                String ticketHumanNum = getHumanTicketNumber(conn, docId);
                String contextHeader = String.format("[Sig ID=%d | Type=%s | Ticket N°=%s | UUID=%s | Key=%s]",
                        sigId, docType, ticketHumanNum, docId, keyVer);

                // ÉTAPE 1 : Chaînage
                if (!expectedPrevHash.equals(storedPrevHash)) {
                    return new AuditResult(false, traceLog.toString() +
                            "\n[ÉCHEC ÉTAPE 1 - RUPTURE DE CHAÎNAGE] " + contextHeader +
                            "\n -> PREV_HASH attendu : " + expectedPrevHash +
                            "\n -> PREV_HASH en base  : " + storedPrevHash);
                }

                if ("TICKET".equals(docType) || "CREDIT_NOTE".equals(docType)) {
                    // ÉTAPE 2 : Horodatage & existence
                    Timestamp actualDate = getReceiptDate(conn, docId);
                    if (actualDate == null) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 2 - DOCUMENT SUPPRIMÉ] " + contextHeader +
                                "\n -> Le reçu n'existe plus dans la table RECEIPTS !");
                    }
                    if (!actualDate.equals(storedDate)) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 2 - HORODATAGE ALTÉRÉ] " + contextHeader +
                                "\n -> Date signée : " + storedDate +
                                "\n -> Date réelle : " + actualDate);
                    }

                    // ÉTAPE 3 : Montant TTC depuis TICKETLINES + TAXES
                    BigDecimal actualTotalTtc = computeTicketTotalTTC(conn, docId);
                    if (actualTotalTtc.compareTo(storedTotal) != 0) {
                        BigDecimal diff = actualTotalTtc.subtract(storedTotal);
                        String linesDump = dumpTicketLinesDetail(conn, docId);
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 3 - MONTANT TICKET ALTÉRÉ] " + contextHeader +
                                "\n -> Total TTC signé     : " + storedTotal +
                                "\n -> Total TTC recalculé : " + actualTotalTtc +
                                "\n -> Écart (DIFF)        : " + diff +
                                "\n -> Détail des lignes   :\n" + linesDump);
                    }

                    // ÉTAPE 4 : Paiements

                    BigDecimal paidTotal = computePaymentsTotal(conn, docId);
                    if (paidTotal.compareTo(actualTotalTtc) != 0) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 4 - PAIEMENTS INCOHÉRENTS] " + contextHeader +
                                "\n -> Total lignes    : " + actualTotalTtc +
                                "\n -> Total paiements : " + paidTotal);
                    }
                    // ÉTAPE 5 : Grand Total perpétuel
                    runningGrandTotal = runningGrandTotal.add(actualTotalTtc).setScale(4, RoundingMode.HALF_UP);
                    if (runningGrandTotal.compareTo(storedGrandTotal) != 0) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 5 - GRAND TOTAL PERPÉTUEL ALTÉRÉ] " + contextHeader +
                                "\n -> Grand Total calculé : " + runningGrandTotal +
                                "\n -> Grand Total en base : " + storedGrandTotal);
                    }
                    // ÉTAPE 6 : Empreinte HMAC complète
                    String recalculatedPayload = buildCanonicalPayload(
                            conn, docType, docId, actualDate, actualTotalTtc, runningGrandTotal, storedPrevHash);
                    String recalculatedHash = verifier.hmacSha256(recalculatedPayload);
                    if (!recalculatedHash.equals(storedCurrHash)) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC ÉTAPE 6 - SIGNATURE HMAC INVALIDE] " + contextHeader +
                                "\n -> Hash stocké    : " + storedCurrHash +
                                "\n -> Hash recalculé : " + recalculatedHash +
                                "\n -> Payload        :\n    " + recalculatedPayload);
                    }
                } else if ("Z_DAY".equals(docType) || "Z_MONTH".equals(docType) || "Z_YEAR".equals(docType)) {
                    // ÉTAPE Z1 : Vérifier que le Grand Total perpétuel n'a pas été altéré lors de
                    // la clôture
                    if (runningGrandTotal.compareTo(storedGrandTotal) != 0) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC CLÔTURE Z - GRAND TOTAL ALTÉRÉ] " + contextHeader +
                                "\n -> Grand Total attendu : " + runningGrandTotal +
                                "\n -> Grand Total en base : " + storedGrandTotal);
                    }

                    // ÉTAPE Z2 : Recalculer et vérifier l'empreinte HMAC de la clôture Z
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
                    String zPayload = docType + "|" + docId + "|" + sdf.format(storedDate) + "|" +
                            formatDec(storedTotal) + "|" + formatDec(storedGrandTotal) + "|" + storedPrevHash;
                    String recalculatedZHash = verifier.hmacSha256(zPayload);

                    if (!recalculatedZHash.equals(storedCurrHash)) {
                        return new AuditResult(false, traceLog.toString() +
                                "\n[ÉCHEC CLÔTURE Z - SIGNATURE HMAC INVALIDE] " + contextHeader +
                                "\n -> Hash stocké    : " + storedCurrHash +
                                "\n -> Hash recalculé : " + recalculatedZHash);
                    }
                }

                traceLog.append("OK -> ").append(contextHeader)
                        .append(" | TTC=").append(storedTotal)
                        .append(" | GrandTotal=").append(storedGrandTotal).append("\n");
                expectedPrevHash = storedCurrHash;
            }

            // =========================================================================
            // ÉTAPE 7 : CONTRÔLE D'EXHAUSTIVITÉ (Détecte la suppression des dernières
            // lignes)
            // =========================================================================

            // 7A. Vérifier qu'aucun reçu (RECEIPTS / TICKETS) n'est absent de
            // FISCAL_SIGNATURES
            String missingTicketsSql = "SELECT t.TICKETID, t.TICKETTYPE, r.ID, r.DATENEW " +
                    "FROM RECEIPTS r " +
                    "JOIN TICKETS t ON r.ID = t.ID " +
                    "WHERE NOT EXISTS (" +
                    "    SELECT 1 FROM FISCAL_SIGNATURES fs " +
                    "    WHERE fs.DOC_ID = r.ID AND fs.DOC_TYPE IN ('TICKET', 'CREDIT_NOTE')" +
                    ") ORDER BY r.DATENEW ASC";

            try (PreparedStatement psMissing = conn.prepareStatement(missingTicketsSql);
                    ResultSet rsMissing = psMissing.executeQuery()) {
                if (rsMissing.next()) {
                    return new AuditResult(false, traceLog.toString() +
                            "\n[ÉCHEC ÉTAPE 7A - SIGNATURE(S) DE TICKET SUPPRIMÉE(S)]" +
                            "\n -> Le ticket N°=" + rsMissing.getInt("TICKETID") +
                            " (UUID=" + rsMissing.getString("ID") + ", Date=" + rsMissing.getTimestamp("DATENEW") + ")"
                            +
                            " existe dans RECEIPTS mais sa signature est absente de FISCAL_SIGNATURES !");
                }
            }

            // 7B. Vérifier qu'aucune clôture de caisse (CLOSEDCASH.DATEEND IS NOT NULL)
            // n'est absente de FISCAL_SIGNATURES
            String missingClosuresSql = "SELECT MONEY, HOSTSEQUENCE, DATEEND " +
                    "FROM CLOSEDCASH " +
                    "WHERE DATEEND IS NOT NULL " +
                    "AND NOT EXISTS (" +
                    "    SELECT 1 FROM FISCAL_SIGNATURES fs " +
                    "    WHERE fs.DOC_ID = CLOSEDCASH.MONEY AND fs.DOC_TYPE = 'Z_DAY'" +
                    ") ORDER BY DATEEND ASC";

            try (PreparedStatement psZMissing = conn.prepareStatement(missingClosuresSql);
                    ResultSet rsZMissing = psZMissing.executeQuery()) {
                if (rsZMissing.next()) {
                    return new AuditResult(false, traceLog.toString() +
                            "\n[ÉCHEC ÉTAPE 7B - SIGNATURE DE CLÔTURE Z SUPPRIMÉE]" +
                            "\n -> La clôture de caisse Séquence N°=" + rsZMissing.getInt("HOSTSEQUENCE") +
                            " (MONEY=" + rsZMissing.getString("MONEY") + ", Clôturée le="
                            + rsZMissing.getTimestamp("DATEEND") + ")" +
                            " n'a plus de signature Z_DAY dans FISCAL_SIGNATURES !");
                }
            }

            // 7C. Contrôle croisé avec JET_EVENTS (la dernière signature connue du JET doit
            // exister dans FISCAL_SIGNATURES)
            String lastJetSigSql = "SELECT ID, EVENT_CODE, DETAILS FROM JET_EVENTS " +
                    "WHERE DETAILS LIKE '%| SIG=%' ORDER BY ID DESC LIMIT 1";

            try (PreparedStatement psJet = conn.prepareStatement(lastJetSigSql);
                    ResultSet rsJet = psJet.executeQuery()) {
                if (rsJet.next()) {
                    String details = rsJet.getString("DETAILS");
                    int sigPos = details.indexOf("SIG=");
                    if (sigPos != -1) {
                        String jetSigPrefix = details.substring(sigPos + 4).trim();
                        if (!expectedPrevHash.startsWith(jetSigPrefix)) {
                            return new AuditResult(false, traceLog.toString() +
                                    "\n[ÉCHEC ÉTAPE 7C - DÉSYNCHRONISATION ENTRE JET_EVENTS ET FISCAL_SIGNATURES]" +
                                    "\n -> Le journal JET (ID=" + rsJet.getInt("ID") + ", "
                                    + rsJet.getString("EVENT_CODE") + ")" +
                                    " atteste une signature commençant par '" + jetSigPrefix + "'," +
                                    "\n -> Mais la dernière signature trouvée dans FISCAL_SIGNATURES est '"
                                    + expectedPrevHash + "'." +
                                    "\n -> Cause : Suppression des derniers enregistrements de FISCAL_SIGNATURES !");
                        }
                    }
                }
            }

            traceLog.append("=== RÉSULTAT : 100% INTÈGRE (").append(checkedCount)
                    .append(" enregistrements vérifiés) ===");
            return new AuditResult(true, traceLog.toString());
        } catch (Exception e) {
            return new AuditResult(false, traceLog.toString() +
                    "\n[ERREUR TECHNIQUE] Exception à l'enregistrement #" + checkedCount +
                    "\n -> Type    : " + e.getClass().getName() +
                    "\n -> Message : " + e.getMessage());
        }
    }

    private static String dumpTicketLinesDetail(Connection conn, String receiptId) {
        StringBuilder sb = new StringBuilder();
        String sql = "SELECT tl.LINE, COALESCE(p.NAME, tl.PRODUCT, 'SANS_NOM') AS PNAME, tl.UNITS, tl.PRICE, t.NAME AS TAXNAME, t.RATE "
                +
                "FROM TICKETLINES tl LEFT JOIN PRODUCTS p ON tl.PRODUCT = p.ID JOIN TAXES t ON tl.TAXID = t.ID " +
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
            sb.append("    (Erreur lecture lignes : ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
    }

    private static String getHumanTicketNumber(Connection conn, String receiptId) {
        String sql = "SELECT TICKETTYPE, TICKETID FROM TICKETS WHERE ID = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, receiptId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next())
                    return rs.getInt("TICKETID") + " (Type=" + rs.getInt("TICKETTYPE") + ")";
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

    /**
     * Vérifie et génère automatiquement les clôtures Z_MONTH et Z_YEAR manquantes
     * dès que l'on change de mois ou d'année (évite les oublis si fermé le 31/12).
     */
    public void checkAndGeneratePeriodicClosures(Connection conn, Timestamp closeTimestamp) throws Exception {
        java.time.LocalDate currentCloseDate = closeTimestamp.toLocalDateTime().toLocalDate();

        // Chercher la date de la précédente clôture Z_DAY (avant celle qu'on vient de
        // faire)
        String prevZSql = "SELECT DOC_DATE FROM FISCAL_SIGNATURES " +
                "WHERE DOC_TYPE = 'Z_DAY' ORDER BY ID DESC OFFSET 1 LIMIT 1";
        Timestamp prevZDate = null;
        try (PreparedStatement ps = conn.prepareStatement(prevZSql);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                prevZDate = rs.getTimestamp("DOC_DATE");
            }
        }

        if (prevZDate == null) {
            return; // Première clôture de l'historique, rien à clôturer avant
        }

        java.time.LocalDate prevDate = prevZDate.toLocalDateTime().toLocalDate();

        // 1. Changement de MOIS détecté -> Clôturer le mois précédent (ex: "2026-11")
        if (prevDate.getYear() != currentCloseDate.getYear()
                || prevDate.getMonthValue() != currentCloseDate.getMonthValue()) {
            String monthDocId = String.format("%04d-%02d", prevDate.getYear(), prevDate.getMonthValue());
            if (!closureExists(conn, "Z_MONTH", monthDocId)) {
                BigDecimal monthTotal = computePeriodTotal(conn, prevDate.getYear(), prevDate.getMonthValue());
                signAndInsertClosure(conn, "Z_MONTH", monthDocId, closeTimestamp, monthTotal);
            }
        }

        // 2. Changement d'ANNÉE détecté -> Clôturer l'année précédente (ex: "2026")
        if (prevDate.getYear() != currentCloseDate.getYear()) {
            String yearDocId = String.valueOf(prevDate.getYear());
            if (!closureExists(conn, "Z_YEAR", yearDocId)) {
                BigDecimal yearTotal = computePeriodTotal(conn, prevDate.getYear(), null);
                signAndInsertClosure(conn, "Z_YEAR", yearDocId, closeTimestamp, yearTotal);
            }
        }
    }

    private boolean closureExists(Connection conn, String docType, String docId) throws SQLException {
        String sql = "SELECT 1 FROM FISCAL_SIGNATURES WHERE DOC_TYPE = ? AND DOC_ID = ? LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, docType);
            ps.setString(2, docId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private BigDecimal computePeriodTotal(Connection conn, int year, Integer month) throws SQLException {
        String sql = (month != null)
                ? "SELECT COALESCE(SUM(TOTAL_TTC), 0) FROM FISCAL_SIGNATURES " +
                        "WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') AND EXTRACT(YEAR FROM DOC_DATE) = ? AND EXTRACT(MONTH FROM DOC_DATE) = ?"
                : "SELECT COALESCE(SUM(TOTAL_TTC), 0) FROM FISCAL_SIGNATURES " +
                        "WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') AND EXTRACT(YEAR FROM DOC_DATE) = ?";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, year);
            if (month != null) {
                ps.setInt(2, month);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getBigDecimal(1).setScale(4, RoundingMode.HALF_UP);
                }
            }
        }
        return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
    }

    /**
     * Permet de déclencher manuellement une clôture Z_MONTH (ex: "2026-12") ou
     * Z_YEAR (ex: "2026").
     * Lève une exception si la période est déjà clôturée ou invalide.
     */
    public String forcePeriodicClosure(Connection conn, String docType, String periodId,
            String userId, String hostName) throws Exception {
        int year;
        Integer month = null;

        if ("Z_MONTH".equals(docType)) {
            if (periodId == null || !periodId.matches("^\\d{4}-(0[1-9]|1[0-2])$")) {
                throw new IllegalArgumentException(
                        "Format de mois invalide (attendu AAAA-MM, ex: 2026-12) : " + periodId);
            }
            String[] parts = periodId.split("-");
            year = Integer.parseInt(parts[0]);
            month = Integer.parseInt(parts[1]);
        } else if ("Z_YEAR".equals(docType)) {
            if (periodId == null || !periodId.matches("^\\d{4}$")) {
                throw new IllegalArgumentException("Format d'année invalide (attendu AAAA, ex: 2026) : " + periodId);
            }
            year = Integer.parseInt(periodId);
        } else {
            throw new IllegalArgumentException("Type de clôture non supporté : " + docType);
        }

        // 1. Empêcher tout doublon de clôture sur la même période
        if (closureExists(conn, docType, periodId)) {
            throw new IllegalStateException(
                    "La clôture " + docType + " pour la période '" + periodId + "' existe déjà !");
        }

        // 1 bis. Vérifier qu'il existe bien des opérations (tickets/avoirs) sur cette
        // période
        if (!hasTransactionsInPeriod(conn, year, month)) {
            throw new IllegalStateException(
                    "Clôture impossible : aucune vente ni aucun avoir enregistré sur la période '" + periodId + "'.");
        }

        // 1 bis. Vérifier qu'aucun ticket n'a été encaissé sans clôture Z_DAY préalable
        String unclosedTicketsSql = "SELECT COUNT(*) FROM FISCAL_SIGNATURES " +
                "WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') " +
                "AND ID > COALESCE((SELECT MAX(ID) FROM FISCAL_SIGNATURES WHERE DOC_TYPE = 'Z_DAY'), 0)";

        try (PreparedStatement ps = conn.prepareStatement(unclosedTicketsSql);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next() && rs.getInt(1) > 0) {
                throw new IllegalStateException(
                        "Clôture impossible : " + rs.getInt(1)
                                + " ticket(s) n'ont pas encore fait l'objet d'une clôture journalière (Fermer la caisse / Z_DAY).");
            }
        }

        // 2. Calculer le total TTC cumulé de la période
        BigDecimal periodTotal = computePeriodTotal(conn, year, month);
        Timestamp now = new Timestamp(System.currentTimeMillis());

        // 3. Sceller la clôture dans FISCAL_SIGNATURES
        String zSignature = signAndInsertClosure(conn, docType, periodId, now, periodTotal);

        // 4. Tracer l'action manuelle dans le Journal d'Événements Techniques (JET)
        String details = String.format("Clôture manuelle %s | Période=%s | Total_TTC=%s | SIG=%s",
                docType, periodId, formatDec(periodTotal), zSignature.substring(0, 12));
        FiscalArchiver.logJetEvent(conn, "MANUAL_" + docType, userId, hostName, details);

        return zSignature;
    }

    private boolean hasTransactionsInPeriod(Connection conn, int year, Integer month) throws SQLException {
        String sql = (month != null)
                ? "SELECT 1 FROM FISCAL_SIGNATURES WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') AND EXTRACT(YEAR FROM DOC_DATE) = ? AND EXTRACT(MONTH FROM DOC_DATE) = ? LIMIT 1"
                : "SELECT 1 FROM FISCAL_SIGNATURES WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') AND EXTRACT(YEAR FROM DOC_DATE) = ? LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, year);
            if (month != null)
                ps.setInt(2, month);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Retourne uniquement les périodes (AAAA-MM ou AAAA) ayant des ventes réelles
     * et non encore clôturées
     */
    public static java.util.List<String> getAvailablePeriodsToClose(Connection conn, String docType)
            throws SQLException {
        java.util.List<String> periods = new java.util.ArrayList<>();
        String sql = "Z_MONTH".equals(docType)
                ? "SELECT DISTINCT TO_CHAR(DOC_DATE, 'YYYY-MM') AS P FROM FISCAL_SIGNATURES " +
                        "WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') " +
                        "AND TO_CHAR(DOC_DATE, 'YYYY-MM') NOT IN (SELECT DOC_ID FROM FISCAL_SIGNATURES WHERE DOC_TYPE = 'Z_MONTH') "
                        +
                        "ORDER BY P ASC"
                : "SELECT DISTINCT TO_CHAR(DOC_DATE, 'YYYY') AS P FROM FISCAL_SIGNATURES " +
                        "WHERE DOC_TYPE IN ('TICKET', 'CREDIT_NOTE') " +
                        "AND TO_CHAR(DOC_DATE, 'YYYY') NOT IN (SELECT DOC_ID FROM FISCAL_SIGNATURES WHERE DOC_TYPE = 'Z_YEAR') "
                        +
                        "ORDER BY P ASC";

        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                periods.add(rs.getString("P"));
            }
        }
        return periods;
    }
}