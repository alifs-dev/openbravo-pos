package com.openbravo.pos.util;

import java.io.File;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

public class FiscalComplianceTest {

    public static void main(String[] args) throws Exception {
        // 1. Paramètres de connexion PostgreSQL (à adapter à votre base de test)
        String dbUrl = "jdbc:postgresql://localhost:5432/openbravo_test";
        String dbUser = "openbravo_user";
        String dbPass = "test_pass_123";

        // Clé de test 256 bits (64 caractères hexadécimaux)
        String testKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        FiscalSigner signer = new FiscalSigner(testKey, "V1");

        try (Connection conn = DriverManager.getConnection(dbUrl, dbUser, dbPass)) {
            conn.setAutoCommit(false);

            System.out.println("=== ÉTAPE 1 : Encaissement d'un ticket de 45,50 € ===");
            String ticketId = UUID.randomUUID().toString();
            String sig1 = signer.signAndInsert(conn, "TICKET", ticketId, Timestamp.from(Instant.now()), new BigDecimal("45.50"));
            System.out.println("Signature Ticket 1 : " + sig1.substring(0, 16) + "...");

            System.out.println("=== ÉTAPE 2 : Annulation partielle par avoir de -10,00 € ===");
            String refundId = UUID.randomUUID().toString();
            String sig2 = signer.signAndInsert(conn, "CREDIT_NOTE", refundId, Timestamp.from(Instant.now()), new BigDecimal("-10.00"));
            System.out.println("Signature Avoir 2  : " + sig2.substring(0, 16) + "...");

            System.out.println("=== ÉTAPE 3 : Clôture Z journalière (35,50 €) ===");
            String zId = UUID.randomUUID().toString();
            String sig3 = signer.signAndInsert(conn, "Z_DAY", zId, Timestamp.from(Instant.now()), new BigDecimal("35.50"));
            System.out.println("Signature Z_DAY 3  : " + sig3.substring(0, 16) + "...");

            conn.commit();

            System.out.println("=== ÉTAPE 4 : Vérification de l'intégrité de la chaîne ===");
            FiscalSigner.AuditResult auditOk = signer.verifyFullChain(conn);
            System.out.println("Résultat audit : " + auditOk.valid() + " -> " + auditOk.message());
            if (!auditOk.valid()) {
                throw new AssertionError("La chaîne devrait être valide !");
            }

            System.out.println("=== ÉTAPE 5 : Export de l'archive fiscale XML + SHA-256 ===");
            FiscalArchiver archiver = new FiscalArchiver(signer);
            File archive = archiver.exportFiscalArchive(
                    conn,
                    new File("/tmp/openbravo_fiscal_test"),
                    Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)),
                    Timestamp.from(Instant.now().plus(1, ChronoUnit.MINUTES))
            );
            System.out.println("Archive générée : " + archive.getAbsolutePath());

            System.out.println("=== ÉTAPE 6 : Test de sécurité (tentative de fraude SQL) ===");
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("UPDATE FISCAL_SIGNATURES SET TOTAL_TTC = 10.00 WHERE ID = 1");
                conn.commit();
                System.err.println("ALERTE : openbravo_user a pu exécuter UPDATE ! Vérifiez vos droits REVOKE.");
            } catch (Exception expected) {
                conn.rollback();
                System.out.println("SUCCÈS : PostgreSQL a bloqué la tentative de modification (" + expected.getMessage() + ")");
            }
        }
    }
}