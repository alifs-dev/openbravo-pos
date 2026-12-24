package com.openbravo.pos.admin;

import com.openbravo.basic.BasicException;
import com.openbravo.data.gui.MessageInf;
import com.openbravo.pos.forms.AppView;
import com.openbravo.pos.forms.BeanFactoryApp;
import com.openbravo.pos.forms.BeanFactoryException;
import com.openbravo.pos.forms.DataLogicSales;
import com.openbravo.pos.forms.JPanelView;
import com.openbravo.pos.util.FiscalArchiver;
import com.openbravo.pos.util.FiscalSigner;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Font;
import java.io.File;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;

public class JPanelFiscalAudit extends JPanel implements JPanelView, BeanFactoryApp {

    private AppView m_App;
    private DataLogicSales m_dlSales;
    private JTextArea m_txtLog;

    @Override
    public void init(AppView app) throws BeanFactoryException {
        this.m_App = app;
        this.m_dlSales = (DataLogicSales) app.getBean("com.openbravo.pos.forms.DataLogicSales");
        initComponents();
    }

    private void initComponents() {
        setLayout(new BorderLayout(10, 10));
        setBorder(BorderFactory.createEmptyBorder(15, 15, 15, 15));

        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 5));
        JButton btnVerify = new JButton("1. Vérifier l'intégrité de la chaîne (ISCA)");
        JButton btnArchive = new JButton("2. Exporter l'archive fiscale (XML + SHA-256)");

        btnVerify.addActionListener(e -> runIntegrityCheck());
        btnArchive.addActionListener(e -> runFiscalArchive());

        topPanel.add(btnVerify);
        topPanel.add(btnArchive);

        m_txtLog = new JTextArea();
        m_txtLog.setEditable(false);
        m_txtLog.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));

        add(topPanel, BorderLayout.NORTH);
        add(new JScrollPane(m_txtLog), BorderLayout.CENTER);
    }

    private FiscalSigner getSigner() {
        String key = System.getenv("OPENBRAVO_FISCAL_KEY");
        return new FiscalSigner(key, "V1");
    }

    private void runIntegrityCheck() {
        try {
            Connection conn = m_App.getSession().getConnection();
            FiscalSigner signer = getSigner();
            FiscalSigner.AuditResult res = signer.verifyFullChain(conn);

            m_txtLog.append("=== AUDIT D'INTÉGRITÉ FISCALE ===\n");
            m_txtLog.append("Statut : " + (res.valid() ? "VALIDE (OK)" : "CORROMPU (ALERTE)") + "\n");
            m_txtLog.append("Détail : " + res.message() + "\n\n");

            String userId = m_App.getAppUserView().getUser().getId();
            m_dlSales.logJetEvent(conn, "FISCAL_AUDIT_CHECK", userId, res.message());
        } catch (Exception ex) {
            new MessageInf(MessageInf.SGN_DANGER, "Erreur lors de l'audit fiscal", ex).show(this);
        }
    }

    private void runFiscalArchive() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Choisir le dossier de destination de l'archive fiscale");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);

        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            File targetDir = chooser.getSelectedFile();
            try {
                Connection conn = m_App.getSession().getConnection();
                FiscalSigner signer = getSigner();
                FiscalArchiver archiver = new FiscalArchiver(signer);

                // Exporte tout l'historique jusqu'à maintenant (adaptable avec des sélecteurs de dates)
                Timestamp start = Timestamp.from(Instant.now().minus(3650, ChronoUnit.DAYS));
                Timestamp end = Timestamp.from(Instant.now());

                File xmlFile = archiver.exportFiscalArchive(conn, targetDir, start, end);

                String msg = "Archive générée : " + xmlFile.getAbsolutePath() + " (+ .sha256)";
                m_txtLog.append("=== EXPORT ARCHIVE FISCALE ===\n" + msg + "\n\n");

                String userId = m_App.getAppUserView().getUser().getId();
                m_dlSales.logJetEvent(conn, "FISCAL_ARCHIVE_EXPORT", userId, msg);
            } catch (Exception ex) {
                new MessageInf(MessageInf.SGN_DANGER, "Échec de l'export de l'archive fiscale", ex).show(this);
            }
        }
    }

    @Override
    public Object getBean() { return this; }

    @Override
    public String getTitle() { return "Archivage & Audit Fiscal"; }

    @Override
    public void activate() throws BasicException {
        m_txtLog.setText("Prêt pour le contrôle d'intégrité ou l'archivage fiscal.\n\n");
    }

    @Override
    public boolean deactivate() { return true; }

    @Override
    public JComponent getComponent() { return this; }
}