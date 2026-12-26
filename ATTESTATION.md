ATTESTATION INDIVIDUELLE DE CONFORMITÉ D'UN LOGICIEL OU SYSTÈME DE CAISSE
(Article 286-I-3° bis du Code général des impôts — Modèle BOI-LETTRE-000242)

Je soussigné(e) : [Nom et Prénom du dirigeant / représentant légal]
Agissant en qualité de : [Fonction, ex. Gérant / Président]
De l'entreprise éditeur / développeur : [Raison sociale, adresse, n° SIREN]

Atteste que le logiciel ou système de caisse désigné ci-après :
- Nom du logiciel : Openbravo POS (Édition fiscale France - alifs-dev)
- Version majeure : 2.30.2-FR1 (Date de mise en production : [JJ/MM/AAAA])

Satisfait aux conditions d'inaltérabilité, de sécurisation, de conservation et d'archivage des données en vue du contrôle de l'administration fiscale prévues au 3° bis du I de l'article 286 du Code général des impôts, selon les modalités techniques suivantes :
1. Inaltérabilité : Scellement cryptographique (HMAC-SHA256) chaîné de chaque ticket, avoir et clôture périodique, interdiction des requêtes UPDATE/DELETE sur les tables fiscales PostgreSQL et traçabilité dans un Journal d'Événements Techniques (JET).
2. Sécurisation : Signature atomique transactionnelle, gestion des annulations exclusivement par avoirs négatifs chaînés et protection de la clé secrète hors de la base de données.
3. Conservation : Clôtures journalières, mensuelles et annuelles avec cumul perpétuel (Grand Total) et conservation intégrale des données pendant six ans.
4. Archivage : Procédure d'export périodique horodaté et signé (format XML + empreinte SHA-256) permettant la lecture et la vérification d'intégrité par l'administration fiscale.

Entreprise utilisatrice (si distincte ou identique) :
- Raison sociale : [Raison sociale du point de vente]
- Adresse de l'établissement : [Adresse complète]
- Numéro SIREN / SIRET : [Numéro SIRET]

Fait à [Ville], le [Date]
Signature et cachet de l'entreprise :