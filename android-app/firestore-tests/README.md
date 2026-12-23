# Tests des règles Firestore

Rejoue dans l'émulateur Firestore les écritures exactes de l'application
(création de groupe, adhésion par code, messages, mode annonces, départ, suppression…)
et vérifie que les accès interdits sont bien refusés.

```bash
cd android-app/firestore-tests
npm install
npm test        # nécessite Java 11+
```

Ces tests et ceux des fonctions serveur (`android-app/functions`) tournent automatiquement
sur GitHub à chaque modification (workflow « Tests Firebase »).
