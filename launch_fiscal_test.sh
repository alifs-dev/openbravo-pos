#!/usr/bin/env bash
set -euo pipefail

DB_NAME="openbravo_test"
DB_USER="openbravo_user"
DB_PASS="test_pass_123"

echo "1. Création de la base et de l'utilisateur restreint..."
sudo -u postgres psql -c "DROP DATABASE IF EXISTS $DB_NAME;"
sudo -u postgres psql -c "DROP USER IF EXISTS $DB_USER;"
sudo -u postgres psql -c "CREATE USER $DB_USER WITH PASSWORD '$DB_PASS';"
sudo -u postgres psql -c "CREATE DATABASE $DB_NAME OWNER $DB_USER;"

echo "2. Création des tables fiscales et verrouillage UPDATE/DELETE..."
sudo -u postgres psql -d "$DB_NAME" <<'SQL'
CREATE TABLE JET_EVENTS (
    ID SERIAL PRIMARY KEY,
    EVENT_DATE TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    EVENT_CODE VARCHAR(32) NOT NULL,
    USER_ID VARCHAR(255) NOT NULL,
    HOST_NAME VARCHAR(255) NOT NULL,
    DETAILS TEXT NOT NULL,
    PREV_HASH VARCHAR(64) NOT NULL,
    CURR_HASH VARCHAR(64) NOT NULL
);

CREATE TABLE FISCAL_SIGNATURES (
    ID SERIAL PRIMARY KEY,
    DOC_TYPE VARCHAR(16) NOT NULL,
    DOC_ID VARCHAR(255) NOT NULL,
    DOC_DATE TIMESTAMP NOT NULL,
    TOTAL_TTC NUMERIC(15,4) NOT NULL,
    GRAND_TOTAL_TTC NUMERIC(18,4) NOT NULL,
    PREV_HASH VARCHAR(64) NOT NULL,
    CURR_HASH VARCHAR(64) NOT NULL,
    KEY_VERSION VARCHAR(16) NOT NULL DEFAULT 'V1'
);

GRANT SELECT, INSERT ON JET_EVENTS, FISCAL_SIGNATURES TO openbravo_user;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO openbravo_user;
REVOKE UPDATE, DELETE ON JET_EVENTS, FISCAL_SIGNATURES FROM openbravo_user;
SQL

sudo -u postgres psql -d openbravo_test <<'SQL'
GRANT SELECT, INSERT ON JET_EVENTS, FISCAL_SIGNATURES TO openbravo_user;
GRANT UPDATE (KEY_VERSION) ON FISCAL_SIGNATURES TO openbravo_user;
GRANT UPDATE (HOST_NAME) ON JET_EVENTS TO openbravo_user;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO openbravo_user;
SQL

echo "3. Base de test prête. Lancez FiscalComplianceTest puis vérifiez l'archive :"
echo "   cd /tmp/openbravo_fiscal_test && sha256sum -c *.sha256"

# 1. Créer un dossier temporaire de compilation
mkdir -p /tmp/test_classes

# 2. Compiler FiscalSigner, FiscalArchiver et FiscalComplianceTest avec JDK 17
/usr/lib/jvm/java-17-openjdk-amd64/bin/javac \
  -d /tmp/test_classes \
  src-pos/com/openbravo/pos/util/FiscalSigner.java \
  src-pos/com/openbravo/pos/util/FiscalArchiver.java \
  src-pos/com/openbravo/pos/util/FiscalComplianceTest.java

# 3. Exécuter le test en incluant le pilote JDBC PostgreSQL présent dans lib/
/usr/lib/jvm/java-17-openjdk-amd64/bin/java \
  -cp "/tmp/test_classes:lib/*" \
  com.openbravo.pos.util.FiscalComplianceTest

rm -rf /tmp/openbravo_fiscal_test /tmp/test_classes
sudo -u postgres psql -c "DROP DATABASE IF EXISTS openbravo_test;"
sudo -u postgres psql -c "DROP USER IF EXISTS openbravo_user;"