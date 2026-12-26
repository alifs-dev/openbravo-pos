# Rapport Technique d'Implémentation — Conformité Fiscale & Sécurité (Openbravo POS)

**Référentiel réglementaire :** Norme ISCA (Inaltérabilité, Sécurisation, Conservation, Archivage) — Article 286-I-3° bis du CGI / BOI-TVA-DECLA-30-10-30 / NF525.

---

## 1. Synthèse des fonctionnalités implémentées

| Domaine | Composant | Ce que cela fait |
|---|---|---|
| **Inaltérabilité BDD** | PostgreSQL (`Triggers` + SQL) | Bloque physiquement tout `UPDATE` ou `DELETE` sur les tables fiscales (`RECEIPTS`, `TICKETS`, `TICKETLINES`, `PAYMENTS`, `TAXLINES`, `FISCAL_SIGNATURES`, `JET_EVENTS`) et verrouille `CLOSEDCASH` après clôture. |
| **Sécurisation des accès** | `Hashcypher.java` | Remplace le hachage obsolète SHA-1 sans sel par **PBKDF2WithHmacSHA256** (100 000 itérations + sel aléatoire de 16 octets), tout en gardant la rétrocompatibilité avec les anciens comptes `sha1:`. |
| **Chaînage Cryptographique** | `FiscalSigner.java` | Signe chaque ticket, avoir (`CREDIT_NOTE`) et clôture Z (`Z_DAY`, `Z_MONTH`, `Z_YEAR`) en **HMAC-SHA256** chaîné (`PREV_HASH` -> `CURR_HASH`) en incluant l'exhaustivité des lignes, taxes et paiements. |
| **Rotation de Clés** | `FiscalSigner.java` | Détecte automatiquement la clé active la plus récente (`OPENBRAVO_FISCAL_KEY_V1`, `V2`...) pour signer, et utilise dynamiquement la clé enregistrée (`KEY_VERSION`) lors de l'audit. |
| **Clôtures Périodiques** | `JPanelCloseMoney.java` & `JPanelFiscalAudit.java` | Génère automatiquement les clôtures `Z_MONTH` et `Z_YEAR` au changement de période, et offre un bouton manuel sécurisé (liste déroulante sans saisie libre + audit préalable obligatoire). |
| **Traçabilité (JET)** | `DataLogicSales.java` & `FiscalArchiver.java` | Interdit toute opération sans utilisateur authentifié (`ID (Nom)`) et inscrit chaque événement critique dans la table chaînée `JET_EVENTS`. |
| **Archivage Scellé** | `FiscalArchiver.java` | Exporte les données fiscales sur période au format CSV accompagné d'un fichier sceau `.sha256` et trace l'export dans `JET_EVENTS`. |
| **Audit & Mentions Ticket** | `JPanelFiscalAudit.java`, `AppLocal.java`, `Printer.Ticket.xml` | Vérifie la chaîne complète (hash, lignes, taxes, paiements, grand total perpétuel) avec rapport diagnostic détaillé, et imprime le nom dynamique de l'application (`APP_NAME`), la version de clé et la signature sur le ticket client. |

---

## 2. Architecture et Guide d'Implémentation Pas-à-Pas

### Étape 1 : Configuration de l'environnement et de la Base de Données PostgreSQL

#### 1.1. Variables d'environnement système (à injecter au démarrage)
Configurez les variables suivantes dans votre système ou dans la configuration *Run* de votre IDE (redémarrez l'IDE après modification) :

```bash
APP_NAME="Openbravo POS"
APP_ID="alifs-dev"
APP_VERSION="1.0"

# openssl rand -hex 32 pour générer la clef OPENBRAVO_FISCAL_KEY
OPENBRAVO_FISCAL_KEY_V1="votre_cle_secrete_tres_longue_et_aleatoire_v1"
OPENBRAVO_FISCAL_KEY_V2="votre_cle_secrete_tres_longue_et_aleatoire_v2"

DATABASE_URL="jdbc:postgresql://localhost:5432/database_name"
DATABASE_DRIVER_LIB="./lib/postgresql-42.7.15.jar"
DATABASE_DRIVER="org.postgresql.Driver"
DATABASE_USER="database_user"
DATABASE_PASSWORD="mot_de_passe"
```

*(Pour une future rotation de clé, ajoutez simplement `OPENBRAVO_FISCAL_KEY_V2="..."` sans supprimer `V1`).*

#### 1.2. Script SQL d'initialisation (`PostgreSQL-create.sql`)

* Assurez-vous de partir d'une base vierge (`DROP DATABASE` / `CREATE DATABASE`).

#### 1.3. Triggers PostgreSQL d'inaltérabilité
Une fois la base créée par Openbravo POS, exécutez ce script directement dans **pgAdmin** ou **`psql`** :

```sql
-- Fonction de blocage strict sur les tables fiscales
CREATE OR REPLACE FUNCTION prevent_fiscal_modification()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'OPÉRATION INTERDITE (Norme Fiscale ISCA) : Modification ou suppression interdite sur la table %.', TG_TABLE_NAME;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_immutable_receipts BEFORE UPDATE OR DELETE ON RECEIPTS FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();
CREATE TRIGGER trg_immutable_tickets BEFORE UPDATE OR DELETE ON TICKETS FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();
CREATE TRIGGER trg_immutable_ticketlines BEFORE UPDATE OR DELETE ON TICKETLINES FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();
CREATE TRIGGER trg_immutable_payments BEFORE UPDATE OR DELETE ON PAYMENTS FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();
CREATE TRIGGER trg_immutable_taxlines BEFORE UPDATE OR DELETE ON TAXLINES FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();
CREATE TRIGGER trg_immutable_fiscal_signatures BEFORE UPDATE OR DELETE ON FISCAL_SIGNATURES FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();
CREATE TRIGGER trg_immutable_jet_events BEFORE UPDATE OR DELETE ON JET_EVENTS FOR EACH ROW EXECUTE FUNCTION prevent_fiscal_modification();

-- Verrouillage spécifique de CLOSEDCASH (autorise uniquement la fermeture initiale DATEEND)
CREATE OR REPLACE FUNCTION prevent_closedcash_tampering()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'OPÉRATION INTERDITE : Suppression de session de caisse interdite.';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF OLD.DATEEND IS NOT NULL THEN
            RAISE EXCEPTION 'OPÉRATION INTERDITE : Session de caisse déjà clôturée et verrouillée.';
        END IF;
        IF NEW.MONEY <> OLD.MONEY OR NEW.HOST <> OLD.HOST OR NEW.HOSTSEQUENCE <> OLD.HOSTSEQUENCE OR NEW.DATESTART <> OLD.DATESTART THEN
            RAISE EXCEPTION 'OPÉRATION INTERDITE : Seule la date de fin (DATEEND) peut être renseignée.';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_immutable_closedcash BEFORE UPDATE OR DELETE ON CLOSEDCASH FOR EACH ROW EXECUTE FUNCTION prevent_closedcash_tampering();
```

---

### Étape 2 : Sécurisation des Mots de Passe et Configuration Dynamique

#### 2.1. `com.openbravo.pos.util.Hashcypher.java`
* Remplace `SHA-1` par **`PBKDF2WithHmacSHA256`** (100 000 itérations, sel `SecureRandom` de 16 octets, format `pbkdf2:100000:selBase64:hashBase64`).
* Utilise `MessageDigest.isEqual(...)` pour comparer les empreintes en temps constant.
* Supprime le repli dangereux `"plain:"` en cas d'exception.

#### 2.2. `com.openbravo.pos.forms.AppLocal.java`
* Charge dynamiquement `APP_NAME`, `APP_ID` et `APP_VERSION` via `System.getenv(...)` au démarrage de l'application.

---

### Étape 3 : Moteur Cryptographique, Archivage et Interface d'Audit (`com.openbravo.pos.admin`)

#### 3.1. `FiscalSigner.java`
* **Amorçage :** Utilise `GENESIS_HASH` (64 zéros) comme `PREV_HASH` initial pour empêcher la suppression du premier enregistrement.
* **Signature des tickets (`signAndInsertTicket`) :** Construit une chaîne canonique complète incluant l'en-tête, chaque ligne de `TICKETLINES` (produit, quantité, prix HT, taux TVA), `TAXLINES` et `PAYMENTS`, calcule le **HMAC-SHA256** avec la clé active (`OPENBRAVO_FISCAL_KEY_Vx`), met à jour le `GRAND_TOTAL_TTC` perpétuel et insère dans `FISCAL_SIGNATURES`.
* **Signature des clôtures (`signAndInsertClosure`, `checkAndGeneratePeriodicClosures`, `forcePeriodicClosure`) :**
  * Scelle les clôtures `Z_DAY`, `Z_MONTH` et `Z_YEAR` sans doubler le `GRAND_TOTAL_TTC`.
  * Déclenche automatiquement les clôtures `Z_MONTH` et `Z_YEAR` manquantes lors du passage à un nouveau mois/année (même si le commerce était fermé le 31 décembre).
  * Exécute un **audit préalable obligatoire** avant toute clôture et bloque l'opération si la chaîne est corrompue.
  * Liste uniquement les périodes clôturables ayant une activité réelle (`getAvailablePeriodsToClose`).
* **Audit diagnostic (`verifyFiscalChain`) :** Vérifie en 6 étapes chaque enregistrement (chaînage `PREV_HASH`, horodatage `RECEIPTS`, recalcul TTC depuis `TICKETLINES + TAXES`, cohérence `PAYMENTS`, `GRAND_TOTAL_TTC` cumulé, et empreinte HMAC complète) et affiche le détail ligne par ligne en cas d'écart.

#### 3.2. `FiscalArchiver.java`
* Exporte `FISCAL_SIGNATURES` sur une période donnée dans un fichier `ARCHIVE_FISCALE_AAAAMMJJ_HHMMSS.csv`.
* Génère un fichier compagnon `.sha256` contenant l'empreinte du fichier exporté.
* Enregistre l'événement chaîné `ARCHIVE` dans `JET_EVENTS`.

#### 3.3. `JPanelFiscalAudit.java`
* Panneau Swing intégré à Openbravo POS proposant trois actions :
  1. **Lancer l'Audit Fiscal** (exécution asynchrone via `SwingWorker`, badge vert `AUDIT VALIDE (OK)` ou rouge `ALERTE : DONNÉES ALTÉRÉES`).
  2. **Exporter Archive Scellée** (sélection de répertoire, génération CSV + SHA-256).
  3. **Clôture Mensuelle / Annuelle** (audit immédiat avant ouverture de la boîte de dialogue, sélection dans une liste fermée des périodes clôturables, confirmation irréversible).

---

### Étape 4 : Intégration dans le Flux de Caisse (`DataLogicSales.java` & `JPanelCloseMoney.java`)

1. **`DataLogicSales.java` :**
   * Dans `saveTicket` : Appelle `FiscalSigner.getActiveSigner().signAndInsertTicket(conn, docType, ticket.getId())` dans la même transaction SQL, renseigne la signature et la version de clé sur `TicketInfo`, et journalise dans `JET_EVENTS`.
   * Dans `deleteTicket` : Transforme toute suppression en **avoir / remboursement (`CREDIT_NOTE`)** négatif scellé, et journalise `TICKET_VOID_BY_CREDIT_NOTE`.
   * **Traçabilité stricte :** Lève une exception si l'utilisateur connecté est absent (`userId` enregistré au format `ID (Nom)`).
2. **`JPanelCloseMoney.java` :**
   * Vérifie la session utilisateur avant la clôture.
   * Appelle `signAndInsertClosure` pour `Z_DAY`, transmet le `GRAND_TOTAL_TTC` et la signature à `PaymentsModel` pour l'impression, puis appelle `checkAndGeneratePeriodicClosures` et journalise `CLOSE_Z_DAY`.

---

### Étape 5 : Impression des Mentions Légales (`TicketInfo.java` & `Printer.Ticket.xml`)

1. **`TicketInfo.java` :** Ajoute `getAppName()`, `getAppVersion()`, `getFiscalKeyVersion()` et `printFiscalSignatureShort()` (extrait de 16 caractères).
2. **`Printer.Ticket.xml` (dans *Maintenance > Ressources*) :**

```xml
<!-- MENTIONS DE CONFORMITÉ FISCALE (ISCA / BOI-TVA-DECLA-30-10-30) -->
<line></line>
<line>
    <text align="center" length="42">------------------------------------------</text>
</line>
<line>
    <text align="center" length="42">${ticket.getAppName()} v${ticket.getAppVersion()}</text>
</line>
<line>
    <text align="left" length="14">Clé / Sig.  :</text>
    <text align="right" length="28">${ticket.getFiscalKeyVersion()} - ${ticket.printFiscalSignatureShort()}</text>
</line>
#if ($ticket.getTicketType() == 1)
<line>
    <text align="center" length="42">*** AVOIR / REMBOURSEMENT ***</text>
</line>
#end
<line>
    <text align="center" length="42">------------------------------------------</text>
</line>
```

---

## 3. Procédure de Recette (Tests de Validation avant Production)

1. **Test d'encaissement et d'impression :** Encaisser un ticket -> vérifier que la ligne est ajoutée dans `FISCAL_SIGNATURES` et `JET_EVENTS`, et que le nom de l'application, la version de clé (`V1`) et la signature s'impriment sur le ticket.
2. **Test d'inaltérabilité SQL :** Exécuter `UPDATE TICKETLINES SET PRICE = 0;` dans pgAdmin -> vérifier que PostgreSQL rejette la requête via le trigger `trg_immutable_ticketlines`.
3. **Test de détection de fraude (Audit) :** Désactiver temporairement le trigger (`ALTER TABLE TICKETLINES DISABLE TRIGGER trg_immutable_ticketlines;`), modifier un prix, lancer l'audit dans `JPanelFiscalAudit` -> vérifier que le badge passe au **rouge** avec l'écart exact, puis réactiver le trigger (`ENABLE TRIGGER`) et purger la base de test avant la mise en service réelle.
4. **Hygiène Git :** Exécuter `git rm --cached config/*.properties` pour retirer les fichiers de configuration locaux déjà suivis avant de commiter.

---

## 4. Annexe : Script SQL de Purge des Données de Test (Avant Mise en Production)

> **Important :** Exécutez ce script une seule fois dans **pgAdmin** ou **`psql`** juste avant la mise en service réelle afin de vider les données de test tout en conservant vos produits, taxes, utilisateurs, rôles et modèles d'impression. Ne conservez jamais ce script sur le poste de caisse en production.

```sql
BEGIN;

-- 1. Désactiver temporairement les triggers d'inaltérabilité sur les tables fiscales
ALTER TABLE FISCAL_SIGNATURES DISABLE TRIGGER trg_immutable_fiscal_signatures;
ALTER TABLE JET_EVENTS DISABLE TRIGGER trg_immutable_jet_events;
ALTER TABLE TAXLINES DISABLE TRIGGER trg_immutable_taxlines;
ALTER TABLE PAYMENTS DISABLE TRIGGER trg_immutable_payments;
ALTER TABLE TICKETLINES DISABLE TRIGGER trg_immutable_ticketlines;
ALTER TABLE TICKETS DISABLE TRIGGER trg_immutable_tickets;
ALTER TABLE RECEIPTS DISABLE TRIGGER trg_immutable_receipts;
ALTER TABLE CLOSEDCASH DISABLE TRIGGER trg_immutable_closedcash;

-- 2. Vider toutes les données transactionnelles et réinitialiser les ID auto-incrémentés (SERIAL)
TRUNCATE TABLE 
    FISCAL_SIGNATURES,
    JET_EVENTS,
    TAXLINES,
    PAYMENTS,
    TICKETLINES,
    TICKETS,
    RECEIPTS,
    CLOSEDCASH,
    SHAREDTICKETS,
    STOCKDIARY
RESTART IDENTITY CASCADE;

-- 3. Réinitialiser les séquences de numérotation des tickets à 1
ALTER SEQUENCE TICKETSNUM RESTART WITH 1;
ALTER SEQUENCE TICKETSNUM_REFUND RESTART WITH 1;
ALTER SEQUENCE TICKETSNUM_PAYMENT RESTART WITH 1;

-- 4. Remettre à zéro les soldes clients et stocks courants si des tests ont été faits (optionnel)
UPDATE CUSTOMERS SET CURDEBT = 0, CURDATE = NULL;
UPDATE STOCKCURRENT SET UNITS = 0;

-- 5. Réactiver immédiatement tous les triggers d'inaltérabilité
ALTER TABLE FISCAL_SIGNATURES ENABLE TRIGGER trg_immutable_fiscal_signatures;
ALTER TABLE JET_EVENTS ENABLE TRIGGER trg_immutable_jet_events;
ALTER TABLE TAXLINES ENABLE TRIGGER trg_immutable_taxlines;
ALTER TABLE PAYMENTS ENABLE TRIGGER trg_immutable_payments;
ALTER TABLE TICKETLINES ENABLE TRIGGER trg_immutable_ticketlines;
ALTER TABLE TICKETS ENABLE TRIGGER trg_immutable_tickets;
ALTER TABLE RECEIPTS ENABLE TRIGGER trg_immutable_receipts;
ALTER TABLE CLOSEDCASH ENABLE TRIGGER trg_immutable_closedcash;

COMMIT;
```

**Après exécution :** Redémarrez Openbravo POS pour ouvrir automatiquement une session de caisse vierge N° 1 et amorcer la chaîne fiscale sur `GENESIS_HASH`.
