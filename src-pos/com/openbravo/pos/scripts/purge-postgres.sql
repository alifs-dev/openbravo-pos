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