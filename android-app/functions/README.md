# Fonctions serveur Firebase

| Fonction | Déclencheur | Rôle |
|---|---|---|
| `notifyGroupMessage` | nouveau message dans `groups/{id}/messages` | Notification aux autres membres, sauf ceux qui ont coupé le groupe ou bloqué l'expéditeur. Supprime les appareils dont le token n'est plus valide. |
| `notifyLike`, `notifyComment`, `notifyFollow` | J'aime, commentaire, nouvel abonné | Notification « Activité » à l'auteur de la publication (ou à la personne suivie), sauf à soi-même, si elle a coupé ces notifications (`users/{uid}.notifyActivity == false`) ou bloqué l'auteur. |
| `syncAvatar` | photo de profil changée ou retirée (`users/{uid}.avatarUrl`) | Recopie la nouvelle photo sur les publications et commentaires du membre et efface l'ancienne de Storage. |
| `notifyCall` | nouvel appel (`calls/{id}`, état « ringing ») | Fait sonner les téléphones Android de la personne appelée (notification prioritaire, valable 45 s), sauf si elle a bloqué l'appelant. |
| `updateCall` | appel décroché, refusé, annulé ou terminé | Arrête la sonnerie sur les autres téléphones et écrit l'historique dans la conversation (« 📞 Appel vocal · 2:31 », « appel manqué »…). |
| `iceServers` | appelée par le site et l'appli au début d'un appel | Renvoie les serveurs réseau de l'appel : relais TURN Cloudflare si `TURN_KEY_ID` et `TURN_API_TOKEN` sont définis dans `functions/.env`, sinon serveurs STUN publics. |
| `cleanupDeletedUser` | compte supprimé dans Firebase Authentication | Supprime profil, publications (et leurs photos), commentaires, « J'aime », appareils, abonnements (y compris chez les autres membres) ; quitte les groupes (un admin est toujours conservé) ; supprime ses conversations privées et ses appels ; efface le contenu des messages envoyés, photos et vocaux compris. |
| `cleanupDeletedPost` | publication supprimée | Supprime ses commentaires, ses « J'aime » et sa photo. |
| `cleanupMessageMedia` | message « supprimé pour tout le monde » | Supprime la photo ou le message vocal du stockage. |
| `cleanupDeletedGroup` | groupe supprimé | Supprime toutes les photos et tous les vocaux du groupe. |

## Mise en service (une seule fois)

1. Passer le projet Firebase au forfait **Blaze** (paiement à l'usage). Les fonctions sont
   gratuites jusqu'à 2 millions d'appels par mois ; un budget d'alerte de 1 € est conseillé.
2. Vérifier la région de la base Firestore (Console → Firestore) et l'indiquer dans
   `REGION` en haut de `index.js` (par défaut `europe-west1`).
3. Activer **Storage** (Console Firebase → Storage → Commencer), dans la même région que
   Firestore si possible. Noter le nom du bucket affiché (`gs://…`) pour le site web.
4. Déployer depuis le dossier `android-app/` :

```bash
npm install -g firebase-tools
firebase login
firebase use --add            # choisir le projet SocialFeed
cd functions && npm install && cd ..
firebase deploy --only firestore,storage,functions
```

`firestore` publie les règles de sécurité et les index ; `storage` publie `storage.rules`
(photos et vocaux : membres du groupe seulement).

## Tests

```bash
cd functions && npm install && npm test   # Java 11+ requis (émulateurs Firestore et Storage)
```
