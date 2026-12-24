package com.openbravo.pos.admin;

import com.openbravo.basic.BasicException;
import com.openbravo.data.loader.Session;
import com.openbravo.pos.forms.*;
import java.awt.*;
import java.io.File;
import java.sql.Connection;
import java.util.Calendar;
import java.util.Date;
import javax.swing.*;
import com.openbravo.pos.util.FiscalSigner;
import com.openbravo.pos.util.FiscalArchiver;

public class JPanelFiscalAudit extends JPanel implements JPanelView, BeanFactoryApp {

    private AppView m_App;
    private Session m_Session;

    private JButton btnRunAudit;
    private JButton btnExportArchive;
    private JLabel lblStatusBadge;
    private JTextArea txtReport;

    private JButton btnManualClosure;

    public JPanelFiscalAudit() {
        initComponents();
    }

    @Override
    public void init(AppView app) throws BeanFactoryException {
        m_App = app;
        m_Session = app.getSession();
    }

    @Override
    public Object getBean() {
        return this;
    }

    @Override
    public String getTitle() {
        return "Audit Fiscal & Archivage (ISCA / NF525)";
    }

    @Override
    public void activate() throws BasicException {
        lblStatusBadge.setText("En attente de contrôle...");
        lblStatusBadge.setBackground(Color.LIGHT_GRAY);
        lblStatusBadge.setForeground(Color.BLACK);
    }

    @Override
    public boolean deactivate() {
        return true;
    }

    @Override
    public JComponent getComponent() {
        return this;
    }

    private void initComponents() {
        setLayout(new BorderLayout(10, 10));
        setBorder(BorderFactory.createEmptyBorder(15, 15, 15, 15));

        // Barre supérieure avec boutons et badge de statut
        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 15, 10));

        btnRunAudit = new JButton("Lancer l'Audit Fiscal");
        btnRunAudit.setFont(new Font("SansSerif", Font.BOLD, 14));
        btnRunAudit.setPreferredSize(new Dimension(200, 45));
        btnRunAudit.addActionListener(e -> executeAudit());

        btnExportArchive = new JButton("Exporter Archive Scellée");
        btnExportArchive.setFont(new Font("SansSerif", Font.BOLD, 14));
        btnExportArchive.setPreferredSize(new Dimension(220, 45));
        btnExportArchive.addActionListener(e -> executeArchive());

        lblStatusBadge = new JLabel(" PRÊT ", SwingConstants.CENTER);
        lblStatusBadge.setOpaque(true);
        lblStatusBadge.setFont(new Font("SansSerif", Font.BOLD, 15));
        lblStatusBadge.setPreferredSize(new Dimension(280, 45));
        lblStatusBadge.setBorder(BorderFactory.createLineBorder(Color.DARK_GRAY));

        topPanel.add(btnRunAudit);
        topPanel.add(btnExportArchive);
        topPanel.add(lblStatusBadge);

        // Zone de rapport détaillé
        txtReport = new JTextArea();
        txtReport.setEditable(false);
        txtReport.setFont(new Font("Monospaced", Font.PLAIN, 13));
        txtReport.setMargin(new Insets(10, 10, 10, 10));
        JScrollPane scrollPane = new JScrollPane(txtReport);

        btnManualClosure = new JButton("Clôture Mensuelle / Annuelle");
        btnManualClosure.setFont(new Font("SansSerif", Font.BOLD, 14));
        btnManualClosure.setPreferredSize(new Dimension(240, 45));
        btnManualClosure.addActionListener(e -> executeManualClosure());

        topPanel.add(btnRunAudit);
        topPanel.add(btnExportArchive);
        topPanel.add(btnManualClosure);
        topPanel.add(lblStatusBadge);

        add(topPanel, BorderLayout.NORTH);
        add(scrollPane, BorderLayout.CENTER);
    }

    private void executeAudit() {
        btnRunAudit.setEnabled(false);
        txtReport.setText("Vérification de l'intégrité cryptographique en cours...\n");

        SwingWorker<FiscalSigner.AuditResult, Void> worker = new SwingWorker<FiscalSigner.AuditResult, Void>() {
            @Override
            protected FiscalSigner.AuditResult doInBackground() throws Exception {
                Connection conn = m_Session.getConnection();
                return FiscalSigner.verifyFiscalChain(conn);
            }

            @Override
            protected void done() {
                try {
                    FiscalSigner.AuditResult res = get();
                    if (res.valid) {
                        lblStatusBadge.setText("AUDIT VALIDE (OK)");
                        lblStatusBadge.setBackground(new Color(34, 139, 34));
                        lblStatusBadge.setForeground(Color.WHITE);
                        txtReport.append("[SUCCÈS] " + res.message + "\n");
                        txtReport.append("Toutes les lignes, taxes, paiements et signatures chaînées sont intègres.\n");
                    } else {
                        lblStatusBadge.setText("ALERTE : DONNÉES ALTÉRÉES");
                        lblStatusBadge.setBackground(new Color(178, 34, 34));
                        lblStatusBadge.setForeground(Color.WHITE);
                        txtReport.append("[ÉCHEC CRITIQUE] " + res.message + "\n");
                    }
                } catch (Exception ex) {
                    lblStatusBadge.setText("ERREUR SYSTÈME");
                    lblStatusBadge.setBackground(Color.ORANGE);
                    txtReport.append("[ERREUR] " + ex.getMessage() + "\n");
                } finally {
                    btnRunAudit.setEnabled(true);
                }
            }
        };
        worker.execute();
    }

    private void executeArchive() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Sélectionner le répertoire d'export de l'archive fiscale");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);

        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            File targetDir = chooser.getSelectedFile();
            btnExportArchive.setEnabled(false);

            try {
                Connection conn = m_Session.getConnection();

                // Période par défaut : depuis l'an 2000 jusqu'à maintenant (ou filtrable)
                Calendar cal = Calendar.getInstance();
                cal.set(2000, Calendar.JANUARY, 1, 0, 0, 0);
                Date startDate = cal.getTime();
                Date endDate = new Date();

                if (m_App.getAppUserView() == null || m_App.getAppUserView().getUser() == null) {
                    throw new IllegalStateException(
                            "Session utilisateur invalide : opération fiscale interdite sans utilisateur authentifié.");
                }
                String userId = m_App.getAppUserView().getUser().getId() + " ("
                        + m_App.getAppUserView().getUser().getName() + ")";
                        
                String hostName = m_App.getProperties().getHost();

                FiscalArchiver.ArchiveResult result = FiscalArchiver.exportFiscalArchive(
                        conn, targetDir, startDate, endDate, userId, hostName);

                txtReport.append("\n--- EXPORT ARCHIVE FISCALE TERMINÉ ---\n");
                txtReport.append("Fichier CSV  : " + result.archiveFile.getAbsolutePath() + "\n");
                txtReport.append("Fichier Sceau: " + result.sealFile.getAbsolutePath() + "\n");
                txtReport.append("Enregistrements : " + result.recordCount + "\n");
                txtReport.append("Empreinte SHA-256 : " + result.sha256 + "\n");
                txtReport.append("Événement ARCHIVE inscrit dans JET_EVENTS.\n");

            } catch (Exception ex) {
                JOptionPane.showMessageDialog(this,
                        "Erreur lors de l'archivage : " + ex.getMessage(),
                        "Erreur Archive", JOptionPane.ERROR_MESSAGE);
            } finally {
                btnExportArchive.setEnabled(true);
            }
        }
    }

    // private void executeManualClosure() {
    // String[] options = { "Clôture Mensuelle (Z_MONTH)", "Clôture Annuelle
    // (Z_YEAR)" };
    // int choice = JOptionPane.showOptionDialog(
    // this,
    // "Quel type de clôture périodique souhaitez-vous sceller ?",
    // "Clôture Fiscale Périodique",
    // JOptionPane.DEFAULT_OPTION,
    // JOptionPane.QUESTION_MESSAGE,
    // null,
    // options,
    // options[0]);

    // if (choice != 0 && choice != 1) {
    // return; // Annulé par l'utilisateur
    // }

    // boolean isMonth = (choice == 0);
    // String docType = isMonth ? "Z_MONTH" : "Z_YEAR";

    // java.time.LocalDate now = java.time.LocalDate.now();
    // String defaultPeriod = isMonth
    // ? String.format("%04d-%02d", now.getYear(), now.getMonthValue())
    // : String.valueOf(now.getYear());

    // String prompt = isMonth
    // ? "Entrez le mois à clôturer (format AAAA-MM) :"
    // : "Entrez l'année à clôturer (format AAAA) :";

    // try {
    // Connection conn = m_Session.getConnection();
    // java.util.List<String> availablePeriods =
    // FiscalSigner.getAvailablePeriodsToClose(conn, docType);

    // if (availablePeriods.isEmpty()) {
    // JOptionPane.showMessageDialog(this,
    // "Aucune période en attente de clôture pour " + docType + ".\n(Toutes les
    // périodes ayant des ventes sont déjà clôturées.)",
    // "Aucune clôture requise", JOptionPane.INFORMATION_MESSAGE);
    // return;
    // }

    // String[] periodsArray = availablePeriods.toArray(new String[0]);
    // String periodId = (String) JOptionPane.showInputDialog(
    // this,
    // "Sélectionnez la période à clôturer :",
    // "Période clôturable (" + docType + ")",
    // JOptionPane.PLAIN_MESSAGE,
    // null,
    // periodsArray,
    // periodsArray[0]);

    // if (periodId == null) {
    // return;
    // }

    // int confirm = JOptionPane.showConfirmDialog(
    // this,
    // "ATTENTION : Vous allez sceller définitivement la clôture " + docType + "
    // pour la période " + periodId + ".\n" +
    // "Cette opération est irréversible.\n\nConfirmer ?",
    // "Confirmation de scellement",
    // JOptionPane.YES_NO_OPTION,
    // JOptionPane.WARNING_MESSAGE);

    // if (confirm != JOptionPane.YES_OPTION) {
    // return;
    // }

    // btnManualClosure.setEnabled(false);
    // FiscalSigner signer = FiscalSigner.getActiveSigner();

    // String userId = (m_App.getAppUserView() != null)
    // ? m_App.getAppUserView().getUser().getId()
    // : "ADMIN";
    // String hostName = m_App.getProperties().getHost();

    // String signature = signer.forcePeriodicClosure(conn, docType, periodId,
    // userId, hostName);

    // txtReport.append("\n--- CLÔTURE PÉRIODIQUE SCELLÉE ---\n");
    // txtReport.append("Type : " + docType + "\n");
    // txtReport.append("Période : " + periodId + "\n");
    // txtReport.append("Signature : " + signature + "\n");

    // JOptionPane.showMessageDialog(this,
    // "Clôture " + docType + " (" + periodId + ") scellée avec succès.",
    // "Clôture terminée", JOptionPane.INFORMATION_MESSAGE);

    // } catch (Exception ex) {
    // JOptionPane.showMessageDialog(this,
    // "Impossible de générer la clôture : " + ex.getMessage(),
    // "Erreur de clôture", JOptionPane.ERROR_MESSAGE);
    // txtReport.append("\n[ERREUR CLÔTURE] " + ex.getMessage() + "\n");
    // } finally {
    // btnManualClosure.setEnabled(true);
    // }

    // if (periodId == null || periodId.isBlank()) {
    // return;
    // }
    // periodId = periodId.trim();

    // int confirm = JOptionPane.showConfirmDialog(
    // this,
    // "ATTENTION : Vous allez sceller définitivement la clôture " + docType + "
    // pour la période " + periodId + ".\n" +
    // "Cette opération est irréversible et sera inscrite dans le journal
    // fiscal.\n\nConfirmer ?",
    // "Confirmation de scellement",
    // JOptionPane.YES_NO_OPTION,
    // JOptionPane.WARNING_MESSAGE);

    // if (confirm != JOptionPane.YES_OPTION) {
    // return;
    // }

    // btnManualClosure.setEnabled(false);
    // try {
    // Connection conn = m_Session.getConnection();
    // FiscalSigner signer = FiscalSigner.getActiveSigner();

    // String userId = (m_App.getAppUserView() != null)
    // ? m_App.getAppUserView().getUser().getId()
    // : "ADMIN";
    // String hostName = m_App.getProperties().getHost();

    // String signature = signer.forcePeriodicClosure(conn, docType, periodId,
    // userId, hostName);

    // txtReport.append("\n--- CLÔTURE PÉRIODIQUE MANUELLE SCELLÉE ---\n");
    // txtReport.append("Type : " + docType + "\n");
    // txtReport.append("Période : " + periodId + "\n");
    // txtReport.append("Signature : " + signature + "\n");
    // txtReport.append("Journalisé dans JET_EVENTS (MANUAL_" + docType + ").\n");

    // JOptionPane.showMessageDialog(this,
    // "Clôture " + docType + " (" + periodId + ") scellée avec succès.",
    // "Clôture terminée", JOptionPane.INFORMATION_MESSAGE);

    // } catch (Exception ex) {
    // JOptionPane.showMessageDialog(this,
    // "Impossible de générer la clôture : " + ex.getMessage(),
    // "Erreur de clôture", JOptionPane.ERROR_MESSAGE);
    // txtReport.append("\n[ERREUR CLÔTURE MANUELLE] " + ex.getMessage() + "\n");
    // } finally {
    // btnManualClosure.setEnabled(true);
    // }
    // }

    private void executeManualClosure() {
        btnManualClosure.setEnabled(false);
        try {
            Connection conn = m_Session.getConnection();

            // 1. AUDIT PRÉALABLE IMMÉDIAT (avant toute boîte de dialogue)
            FiscalSigner.AuditResult preCheck = FiscalSigner.verifyFiscalChain(conn);
            if (!preCheck.valid) {
                lblStatusBadge.setText("ALERTE : DONNÉES ALTÉRÉES");
                lblStatusBadge.setBackground(new Color(178, 34, 34));
                lblStatusBadge.setForeground(Color.WHITE);
                txtReport.setText(preCheck.message + "\n");

                JOptionPane.showMessageDialog(this,
                        "Clôture bloquée : une anomalie d'intégrité fiscale a été détectée.\nConsultez le rapport ci-dessous pour le détail.",
                        "Clôture impossible", JOptionPane.ERROR_MESSAGE);
                return;
            }

            // 2. Choix du type de clôture (uniquement si l'audit est 100% valide)
            String[] options = { "Clôture Mensuelle (Z_MONTH)", "Clôture Annuelle (Z_YEAR)" };
            int choice = JOptionPane.showOptionDialog(
                    this,
                    "Quel type de clôture périodique souhaitez-vous sceller ?",
                    "Clôture Fiscale Périodique",
                    JOptionPane.DEFAULT_OPTION,
                    JOptionPane.QUESTION_MESSAGE,
                    null,
                    options,
                    options[0]);

            if (choice != 0 && choice != 1) {
                return;
            }

            String docType = (choice == 0) ? "Z_MONTH" : "Z_YEAR";
            java.util.List<String> availablePeriods = FiscalSigner.getAvailablePeriodsToClose(conn, docType);

            if (availablePeriods.isEmpty()) {
                JOptionPane.showMessageDialog(this,
                        "Aucune période en attente de clôture pour " + docType + ".\n" +
                                "(Toutes les périodes ayant des ventes sont déjà clôturées.)",
                        "Aucune clôture requise", JOptionPane.INFORMATION_MESSAGE);
                return;
            }

            String[] periodsArray = availablePeriods.toArray(new String[0]);
            String selectedPeriod = (String) JOptionPane.showInputDialog(
                    this,
                    "Sélectionnez la période à clôturer :",
                    "Période clôturable (" + docType + ")",
                    JOptionPane.PLAIN_MESSAGE,
                    null,
                    periodsArray,
                    periodsArray[0]);

            if (selectedPeriod == null) {
                return;
            }

            int confirm = JOptionPane.showConfirmDialog(
                    this,
                    "ATTENTION : Vous allez sceller définitivement la clôture " + docType + " pour la période "
                            + selectedPeriod + ".\n" +
                            "Cette opération est irréversible et sera inscrite dans le journal fiscal.\n\nConfirmer ?",
                    "Confirmation de scellement",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);

            if (confirm != JOptionPane.YES_OPTION) {
                return;
            }

            FiscalSigner signer = FiscalSigner.getActiveSigner();
            if (m_App.getAppUserView() == null || m_App.getAppUserView().getUser() == null) {
                throw new IllegalStateException(
                        "Session utilisateur invalide : opération fiscale interdite sans utilisateur authentifié.");
            }
            String userId = m_App.getAppUserView().getUser().getId() + " (" + m_App.getAppUserView().getUser().getName()
                    + ")";

            String hostName = m_App.getProperties().getHost();

            String signature = signer.forcePeriodicClosure(conn, docType, selectedPeriod, userId, hostName);

            txtReport.append("\n--- CLÔTURE PÉRIODIQUE MANUELLE SCELLÉE ---\n");
            txtReport.append("Type      : " + docType + "\n");
            txtReport.append("Période   : " + selectedPeriod + "\n");
            txtReport.append("Signature : " + signature + "\n");
            txtReport.append("Journalisé dans JET_EVENTS (MANUAL_" + docType + ").\n");

            JOptionPane.showMessageDialog(this,
                    "Clôture " + docType + " (" + selectedPeriod + ") scellée avec succès.",
                    "Clôture terminée", JOptionPane.INFORMATION_MESSAGE);

        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this,
                    "Impossible de générer la clôture : " + ex.getMessage(),
                    "Clôture impossible", JOptionPane.ERROR_MESSAGE);
            txtReport.append("\n[ERREUR CLÔTURE] " + ex.getMessage() + "\n");
        } finally {
            btnManualClosure.setEnabled(true);
        }
    }
}