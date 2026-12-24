package com.openbravo.pos.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Moteur de scellement et de vérification d'intégrité fiscale (Critères ISCA /
 * BOFiP).
 * Utilise un chaînage cryptographique HMAC-SHA256 sur les tickets et clôtures
 * Z.
 */
public final class FiscalSigner {

    private static final String HMAC_ALGO = "HmacSHA256";
    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC);

    private final byte[] secretKeyBytes;
    private final String keyVersion;

    /**
     * @param secretKeyHex Clé secrète en hexadécimal (64 caractères = 256 bits)
     *                     chargée depuis un coffre ou variable d'environnement.
     * @param keyVersion   Identifiant de version de la clé (ex: "V1").
     */
    public FiscalSigner(String secretKeyHex, String keyVersion) {
        if (secretKeyHex == null || secretKeyHex.length() < 64) {
            throw new IllegalArgumentException(
                    "La clé fiscale doit faire au moins 256 bits (64 caractères hexadécimaux).");
        }
        this.secretKeyBytes = HexFormat.of().parseHex(secretKeyHex);
        this.keyVersion = (keyVersion == null || keyVersion.isBlank()) ? "V1" : keyVersion;
    }

    /**
     * Calcule l'empreinte HMAC-SHA256 chaînée d'un enregistrement fiscal.
     */
    public String computeHash(
            String docType,
            String docId,
            Timestamp docDate,
            BigDecimal totalTtc,
            BigDecimal grandTotalTtc,
            String prevHash) {

        String canonicalPayload = buildCanonicalString(docType, docId, docDate, totalTtc, grandTotalTtc, prevHash);

        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            SecretKeySpec keySpec = new SecretKeySpec(this.secretKeyBytes, HMAC_ALGO);
            mac.init(keySpec);
            byte[] rawHmac = mac.doFinal(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(rawHmac);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Erreur critique d'initialisation cryptographique HMAC-SHA256", e);
        }
    }

    /**
     * Scelle un nouveau ticket ou une clôture Z dans la transaction SQL en cours.
     * Verrouille la dernière ligne (FOR UPDATE) pour garantir la séquentialité
     * stricte.
     */
    public String signAndInsert(
            Connection conn,
            String docType,
            String docId,
            Timestamp docDate,
            BigDecimal totalTtc) throws SQLException {

        String prevHash = getGenesisHash();
        BigDecimal prevGrandTotal = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        
        Timestamp normalizedDate = new Timestamp((docDate.getTime() / 1000L) * 1000L + (docDate.getNanos() / 1_000_000L));
        
        // 1. Verrouillage séquentiel de la dernière signature
        String selectLastSql = "SELECT CURR_HASH, GRAND_TOTAL_TTC FROM FISCAL_SIGNATURES ORDER BY ID DESC LIMIT 1 FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(selectLastSql);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                prevHash = rs.getString("CURR_HASH");
                prevGrandTotal = rs.getBigDecimal("GRAND_TOTAL_TTC");
            }
        }

        // 2. Calcul du cumul perpétuel (Grand Total)
        BigDecimal normalizedTotal = totalTtc.setScale(4, RoundingMode.HALF_UP);
        BigDecimal newGrandTotal = prevGrandTotal.add(normalizedTotal).setScale(4, RoundingMode.HALF_UP);

        // 3. Calcul du hash chaîné
        String currHash = computeHash(docType, docId, normalizedDate, normalizedTotal, newGrandTotal, prevHash);

        // 4. Insertion immuable
        String insertSql = "INSERT INTO FISCAL_SIGNATURES "
                + "(DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH, KEY_VERSION) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, docType);
            ps.setString(2, docId);
            ps.setTimestamp(3, normalizedDate);
            ps.setBigDecimal(4, normalizedTotal);
            ps.setBigDecimal(5, newGrandTotal);
            ps.setString(6, prevHash);
            ps.setString(7, currHash);
            ps.setString(8, this.keyVersion);
            ps.executeUpdate();
        }

        return currHash;
    }

    /**
     * Audite l'intégralité de la chaîne fiscale en base de données.
     * Retourne un rapport indiquant si la chaîne est intacte ou l'ID exact de la
     * rupture.
     */
    public AuditResult verifyFullChain(Connection conn) throws SQLException {
        String expectedPrevHash = getGenesisHash();
        BigDecimal expectedGrandTotal = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        long verifiedCount = 0;

        String query = "SELECT ID, DOC_TYPE, DOC_ID, DOC_DATE, TOTAL_TTC, GRAND_TOTAL_TTC, PREV_HASH, CURR_HASH "
                + "FROM FISCAL_SIGNATURES ORDER BY ID ASC";

        try (PreparedStatement ps = conn.prepareStatement(query);
                ResultSet rs = ps.executeQuery()) {

            while (rs.next()) {
                long id = rs.getLong("ID");
                String docType = rs.getString("DOC_TYPE");
                String docId = rs.getString("DOC_ID");
                Timestamp docDate = rs.getTimestamp("DOC_DATE");
                BigDecimal totalTtc = rs.getBigDecimal("TOTAL_TTC").setScale(4, RoundingMode.HALF_UP);
                BigDecimal grandTotalTtc = rs.getBigDecimal("GRAND_TOTAL_TTC").setScale(4, RoundingMode.HALF_UP);
                String storedPrevHash = rs.getString("PREV_HASH");
                String storedCurrHash = rs.getString("CURR_HASH");

                // Vérification 1 : continuité du chaînage
                if (!constantTimeEquals(expectedPrevHash, storedPrevHash)) {
                    return new AuditResult(false, verifiedCount, id, "Rupture de chaînage PREV_HASH à l'ID " + id);
                }

                // Vérification 2 : cohérence du cumul perpétuel
                expectedGrandTotal = expectedGrandTotal.add(totalTtc).setScale(4, RoundingMode.HALF_UP);
                if (expectedGrandTotal.compareTo(grandTotalTtc) != 0) {
                    return new AuditResult(false, verifiedCount, id, "Altération du GRAND_TOTAL_TTC à l'ID " + id);
                }

                // Vérification 3 : authenticité cryptographique de la signature
                String recomputedHash = computeHash(docType, docId, docDate, totalTtc, grandTotalTtc, storedPrevHash);
                if (!constantTimeEquals(recomputedHash, storedCurrHash)) {
                    return new AuditResult(false, verifiedCount, id, "Signature HMAC invalide à l'ID " + id);
                }

                expectedPrevHash = storedCurrHash;
                verifiedCount++;
            }
        }

        return new AuditResult(true, verifiedCount, -1L,
                "Intégrité validée (" + verifiedCount + " enregistrements vérifiés).");
    }

    /**
     * Génère le hash d'amorçage (Genesis) dérivé de la clé secrète pour le tout
     * premier enregistrement.
     */
    public String getGenesisHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] genesis = digest.digest(this.secretKeyBytes);
            return HexFormat.of().formatHex(genesis);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponible", e);
        }
    }

    private String buildCanonicalString(
            String docType,
            String docId,
            Timestamp docDate,
            BigDecimal totalTtc,
            BigDecimal grandTotalTtc,
            String prevHash) {

        String formattedDate = String.valueOf(docDate.getTime());

        String formattedTotal = totalTtc.setScale(4, RoundingMode.HALF_UP).toPlainString();
        String formattedGrandTotal = grandTotalTtc.setScale(4, RoundingMode.HALF_UP).toPlainString();

        return String.join("|",
                docType.trim(),
                docId.trim(),
                formattedDate,
                formattedTotal,
                formattedGrandTotal,
                prevHash.trim());
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    public record AuditResult(boolean valid, long verifiedRecords, long brokenId, String message) {
    }
}