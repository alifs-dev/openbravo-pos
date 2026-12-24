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

                String userId = (m_App.getAppUserView() != null)
                        ? m_App.getAppUserView().getUser().getId()
                        : "ADMIN";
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
}