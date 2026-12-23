# Fonctions serveur Firebase

| Fonction | Déclencheur | Rôle |
|---|---|---|
| `notifyGroupMessage` | nouveau message dans `groups/{id}/messages` | Notification aux autres membres, sauf ceux qui ont coupé le groupe ou bloqué l'expéditeur. Supprime les appareils dont le token n'est plus valide. |
| `cleanupDeletedUser` | compte supprimé dans Firebase Authentication | Supprime profil, publications, commentaires, « J'aime », appareils ; quitte les groupes (un admin est toujours conservé) ; efface le contenu des messages envoyés. |

## Mise en service (une seule fois)

1. Passer le projet Firebase au forfait **Blaze** (paiement à l'usage). Les fonctions sont
   gratuites jusqu'à 2 millions d'appels par mois ; un budget d'alerte de 1 € est conseillé.
2. Vérifier la région de la base Firestore (Console → Firestore) et l'indiquer dans
   `REGION` en haut de `index.js` (par défaut `europe-west1`).
3. Déployer depuis le dossier `android-app/` :

```bash
npm install -g firebase-tools
firebase login
firebase use --add            # choisir le projet SocialFeed
cd functions && npm install && cd ..
firebase deploy --only firestore,functions
```

`firestore` publie aussi les règles de sécurité et les index.

## Tests

```bash
cd functions && npm install && npm test   # Java 11+ requis (émulateur Firestore)
```
