# DOSSIER D'ARCHITECTURE TECHNIQUE ET DE CONFORMITÉ FISCALE (ISCA)
**Logiciel :** Openbravo POS — Édition Fiscale France (`alifs-dev/openbravo-pos`)  
**Version majeure :** `2.30.2-FR1`  
**Référence légale :** Article 286-I-3° bis du Code général des impôts (CGI) & Doctrine BOFiP `BOI-TVA-DECLA-30-10-30`

---

## 1. Objet du document
Le présent dossier décrit l'architecture technique mise en œuvre au sein du logiciel **Openbravo POS (version `2.30.2-FR1`)** afin de garantir le respect des quatre conditions légales d'encaissement : **Inaltérabilité**, **Sécurisation**, **Conservation** et **Archivage** (critères ISCA).

---

## 2. Architecture générale et environnement
* **Langage & Runtime :** Java 17 LTS (`OpenJDK 17`).
* **SGBD de production :** PostgreSQL (transactions ACID strictes).
* **Séparation des privilèges SQL :**
  * L'administrateur système (`postgres`) détient la propriété exclusive du schéma et des tables fiscales.
  * L'utilisateur applicatif de la caisse (`openbravo_user`) dispose uniquement des droits d'insertion et de lecture sur les données d'encaissement (`REVOKE UPDATE, DELETE` sur `RECEIPTS`, `TICKETS`, `TICKETLINES`, `PAYMENTS`, `CLOSEDCASH`, `FISCAL_SIGNATURES`, `JET_EVENTS`, avec restriction stricte aux seules colonnes techniques nécessaires au verrouillage transactionnel et à l'horodatage de clôture).

---

## 3. Critère 1 : Inaltérabilité des données

### 3.1 Chaînage cryptographique (`FISCAL_SIGNATURES`)
Chaque opération financière validée (ticket de vente `TICKET`, avoir/remboursement `CREDIT_NOTE`, clôture journalière `Z_DAY`, clôture mensuelle `Z_MONTH` et clôture annuelle `Z_YEAR`) est enregistrée de manière atomique dans la table `FISCAL_SIGNATURES` au sein de la même transaction SQL que le document comptable (`DataLogicSales.saveTicket` et `JPanelCloseMoney`).

* **Algorithme de signature :** `HMAC-SHA256` (empreinte hexadécimale sur 256 bits / 64 caractères).
* **Chaîne canonique signée :**
  ```text
  DOC_TYPE | DOC_ID | EPOCH_MILLIS(DOC_DATE) | TOTAL_TTC(4 déc.) | GRAND_TOTAL_TTC(4 déc.) | PREV_HASH
  ```
* **Continuité de la chaîne :**
  * Le premier enregistrement (`ID = 1`) est amorcé par un hash initial (`Genesis Hash`) dérivé par `SHA-256` de la clé secrète.
  * Chaque enregistrement `N` intègre dans son calcul l'empreinte `CURR_HASH` de l'enregistrement `N-1` (`PREV_HASH`), précédemment verrouillé par `SELECT ... FOR UPDATE`.
  * Toute modification, insertion intercalaire ou suppression d'une ligne rompt immédiatement la continuité mathématique de la chaîne.

### 3.2 Journal d'Événements Techniques (`JET_EVENTS`)
Un journal dédié trace chronologiquement tous les événements sensibles du système :
* Validation de tickets (`TICKET_VALIDATED`) et d'avoirs (`CREDIT_NOTE_VALIDATED`).
* Annulation d'un ticket par émission d'un avoir (`TICKET_VOID_BY_CREDIT_NOTE`).
* Exécution des clôtures Z (`CLOSE_Z_DAY`).
* Contrôles d'intégrité (`FISCAL_AUDIT_CHECK`) et exports d'archives (`FISCAL_ARCHIVE_EXPORT`).

Chaque entrée du `JET_EVENTS` est également chaînée par `HMAC-SHA256` (`PREV_HASH` → `CURR_HASH`).

---

## 4. Critère 2 : Sécurisation des données et des accès
* **Interdiction des suppressions et modifications rétroactives :** La méthode historique de suppression (`DataLogicSales.deleteTicket`) a été neutralisée au profit de la génération systématique d'un **ticket d'avoir négatif** (`RECEIPT_REFUND`) référençant le ticket d'origine et scellé dans la chaîne fiscale.
* **Gestion des duplicatas :** Toute réimpression d'un justificatif via `Printer.TicketPreview` porte explicitement la mention `*** DUPLICATA - NE PAS ENCAISSER ***`.
* **Protection de la clé cryptographique :** La clé secrète `HMAC-SHA256` (256 bits) n'est jamais inscrite en clair dans le code source ni stockée dans la base de données PostgreSQL ; elle est injectée au démarrage du processus via la variable d'environnement sécurisée `OPENBRAVO_FISCAL_KEY`.
* **Mentions sur justificatifs :** Chaque ticket client imprime les 12 premiers caractères de sa signature fiscale (`Signature ISCA`) ainsi que le numéro de version majeure du logiciel (`2.30.2-FR1`).

---

## 5. Critère 3 : Conservation et clôtures périodiques
* **Cumul perpétuel (Grand Total) :** La table `FISCAL_SIGNATURES` maintient un compteur cumulatif perpétuel `GRAND_TOTAL_TTC` (précision à 4 décimales) qui s'incrémente à chaque ticket et se décrémente uniquement par avoir scellé, sans remise à zéro possible.
* **Clôtures obligatoires :**
  * **Clôture journalière (`Z_DAY`) :** déclenchée lors de la fermeture de caisse (`JPanelCloseMoney`), figeant le total de la période et imprimant le `GRAND_TOTAL_TTC` perpétuel ainsi que la signature Z sur `Printer.CloseCash`.
  * **Clôtures mensuelle (`Z_MONTH`) et annuelle (`Z_YEAR`) :** générées et scellées automatiquement aux dates de fin de période.
* **Durée de conservation :** L'ensemble des tables d'encaissement, de signatures et le `JET_EVENTS` sont conservés en base active et sauvegardés quotidiennement pour une durée minimale de **6 ans** conformément à l'article L. 102 B du Livre des procédures fiscales.

---

## 6. Critère 4 : Archivage fiscal et audit d'intégrité
Un module dédié (`Administration > Archivage & Audit Fiscal` — classes `JPanelFiscalAudit` et `FiscalArchiver`) permet à tout moment et à chaque clôture périodique :
1. **De contrôler l'intégralité de la chaîne (`FiscalSigner.verifyFullChain`) :** recalcul complet des empreintes `HMAC-SHA256`, vérification du chaînage `PREV_HASH` et contrôle arithmétique du `GRAND_TOTAL_TTC` depuis l'origine.
2. **D'exporter une archive fiscale normalisée :** génération d'un fichier structuré lisible (`archive_fiscale_YYYYMMDD_HHMMSS.xml`) regroupant les signatures fiscales et le journal `JET_EVENTS` sur la période sélectionnée, accompagné de son fichier d'empreinte d'intégrité (`archive_fiscale_YYYYMMDD_HHMMSS.xml.sha256`).
3. **Stockage externe :** Les fichiers `.xml` et `.sha256` générés sont exportés sur un support externe pérenne (disque dédié / stockage WORM / coffre de sauvegarde) pour présentation immédiate à l'administration fiscale.

---

## 7. Registre des versions (Changelog fiscal)

| Version | Date | Description des évolutions impactant les critères ISCA |
| :--- | :--- | :--- |
| `2.30.2-FR1` | Décembre 2026 | Implémentation initiale du scellement `HMAC-SHA256` (`FiscalSigner`), du journal `JET_EVENTS`, des avoirs chaînés, des clôtures Z avec Grand Total perpétuel et de l'export d'archives XML/SHA-256 (`FiscalArchiver`). |