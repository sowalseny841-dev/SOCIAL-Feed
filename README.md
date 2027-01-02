# 📱 SOCIAL-Feed

Réseau social avec une **application Android** (Kotlin) et un **site web** (Hono sur Cloudflare Pages),
qui partagent **la même base Firebase** : un seul compte, les mêmes publications et les mêmes groupes
sur le téléphone et sur le site.

## ✅ Fonctionnalités implémentées

- **Authentification** : Email/mot de passe, inscription, mot de passe oublié
- **Fil d'actualité** : Publications texte + images, pull-to-refresh
- **Likes** : Mise à jour instantanée (optimistic UI)
- **Commentaires** : Ajout de commentaires sur les posts
- **Profils** : Création automatique du profil à l'inscription
- **Notifications FCM** : Push notifications Firebase
- **Navigation** : Barre de navigation inférieure
- **Site web branché sur Firebase** : comptes, fil, J'aime, commentaires, profils, notifications,
  statistiques et groupes lus et écrits dans Firestore avec le jeton de l'utilisateur (mêmes règles de
  sécurité que l'appli) — `src/firebase.ts`, `src/index.tsx`, `src/groups.ts`
- **Groupes (web + Android, partagés)** : un groupe créé sur le téléphone apparaît sur le site et
  inversement ; rejoindre avec le code ABCD-2345 ou le lien `/g/ABCD2345`
- **Groupes (Android)** : onglet Groupes avec badge de non-lus, rejoindre avec un code lisible (ABCD-2345,
  rempli automatiquement depuis le presse-papiers), messages en temps réel (Firestore), glisser pour répondre,
  épinglage, mode annonces, rôles admin — code dans `android-app/app/src/main/java/com/socialfeed/app/groups/`,
  règles de sécurité dans `android-app/firestore.rules` (tests : `android-app/firestore-tests/`)
- **Notifications (Android)** : notification à chaque message de groupe (regroupée par groupe, ouvre
  la discussion), groupes en sourdine — fonctions serveur dans `android-app/functions/` (voir son README)
- **Sécurité des utilisateurs (Android)** : signaler une publication, un message ou une personne ; bloquer
  (publications et messages masqués, plus de notifications) ; écran « Mon compte » avec suppression du compte
- **Statistiques (web)** : page `/analytics` (engagement, audience, top publications)
- **Photos et messages vocaux (web + Android)** : photo dans les publications et les groupes (réduite
  à 1600 px avant l'envoi, légende facultative, affichage plein écran), message vocal dans les groupes
  (🎤 → parler → ➤, 5 min max, lecteur intégré). Fichiers dans Firebase Storage, visibles des seuls
  membres du groupe (`android-app/storage.rules`), effacés quand le message, la publication, le groupe
  ou le compte est supprimé
- **Abonnements et fidélisation (web + Android)** : s'abonner à un membre, fil « Pour vous » /
  « Abonnements », personnes à suivre (membres de vos groupes, auteurs récents), profils avec compteurs
  et listes d'abonnés, écran Notifications (J'aime, commentaires, nouveaux abonnés) avec pastille 🔔,
  notifications push d'activité désactivables (Mon compte / Paramètres) — `src/social.ts`,
  `android-app/.../social/`, fonctions `notifyLike`, `notifyComment`, `notifyFollow`
- **Photo de profil (web + Android)** : choisie depuis le téléphone ou l'ordinateur, recadrée en carré
  (512 px) avant l'envoi, affichée sur le profil, les publications et les commentaires (y compris les
  anciens, grâce à la fonction `syncAvatar`), retirable à tout moment — Android : toucher sa photo sur
  son profil ; site : Paramètres
- **Messages privés (web + Android)** : bouton « 💬 Message » sur chaque profil ou « ✉️ Message » dans
  Discussions ; mêmes possibilités que les groupes (photos, vocaux, réponses, non-lus, notifications).
  Une personne bloquée ne peut plus vous écrire ni vous appeler — `src/groups.ts`, conversations
  `groups/dm_{uidA}_{uidB}`
- **Appels vocaux et vidéo (web + Android, WebRTC)** : 📞 / 📹 dans une conversation privée ou sur un
  profil ; sonnerie plein écran sur Android (même téléphone verrouillé), bandeau « Décrocher / Refuser »
  sur le site ; micro, caméra, haut-parleur, chronomètre ; appels manqués, refusés et durées notés dans
  la conversation. Le son et l'image vont directement d'un appareil à l'autre — `src/calls.ts`,
  `public/static/call.js`, `android-app/.../calls/`, fonctions `notifyCall`, `updateCall`, `iceServers`
- **Tableau de bord administrateur (web, `/admin`)** : membres actifs par jour (DAU / WAU / MAU),
  fidélité DAU/MAU, rétention par semaine d'inscription (J1, semaines 1, 2 et 4), inscriptions,
  publications, traitement des signalements. Le contenu des groupes n'y est jamais visible

## 🔧 Stack technique

| Composant | Technologie |
|-----------|-------------|
| Langage | Kotlin (Android), TypeScript (site) |
| Architecture | MVVM (sans Hilt) |
| Site web | Hono sur Vercel (fonction Edge, région Paris), API REST Firebase |
| Base de données | Firebase Firestore |
| Auth | Firebase Authentication |
| Storage | Firebase Storage |
| Images | Glide |
| Notifications | Firebase Cloud Messaging |
| Build | Gradle 8.4 + AGP 8.2.2 |
| CI/CD | GitHub Actions |

## 📦 Télécharger l'APK

Les APK sont disponibles dans [GitHub Releases](https://github.com/sowalseny841-dev/SocialFeed-telechargements/releases) :

- **v1.2.0** — Correctif crash démarrage (version stable)
- **v1.1.0** — Correctifs stabilité et performances
- **v1.0.0** — Version initiale

## 🏗️ Structure du projet

```
android-app/
├── app/
│   └── src/main/
│       ├── java/com/socialfeed/app/
│       │   ├── SocialFeedApp.kt          # Application class + Hilt
│       │   ├── di/AppModule.kt           # Injection de dépendances
│       │   ├── services/FCMService.kt    # Push notifications
│       │   └── ui/
│       │       ├── auth/AuthActivity.kt  # Login / Inscription
│       │       └── feed/MainActivity.kt  # Fil d'actualité
│       └── res/
│           ├── layout/                   # Fichiers XML UI
│           └── values/                   # Couleurs, strings, thèmes
├── build.gradle                          # Config Gradle racine
├── settings.gradle                       # Modules
└── gradle.properties                     # Options JVM
```

## 🌐 Site web

Le site utilise le **même projet Firebase** que l'application. Il est hébergé sur **Vercel**
(`vercel.json` + `api/index.ts` : une seule fonction sert les pages, `public/` les fichiers statiques).

**Mise en ligne sur Vercel** (une seule fois) :

1. [vercel.com](https://vercel.com) → *Add New… → Project* → importez le dépôt GitHub `SOCIAL-Feed`.
   *Framework Preset* : **Other** ; ne changez rien d'autre (tout est dans `vercel.json`).
2. Avant de cliquer sur *Deploy*, ouvrez *Environment Variables* et ajoutez :
   - `FIREBASE_PROJECT_ID` : Console Firebase → Paramètres du projet → ID du projet
   - `FIREBASE_API_KEY` : même page, « Clé API Web » (valeur publique, comme dans google-services.json)
   - `FIREBASE_STORAGE_BUCKET` : Console Firebase → Storage, nom affiché après `gs://`
3. *Deploy*. Ensuite, chaque push sur la branche principale met le site à jour tout seul
   (les autres branches donnent une adresse d'aperçu).

Activez la connexion **E-mail/Mot de passe** dans Firebase Authentication (déjà fait pour l'appli) et
déployez les règles, index et fonctions : `cd android-app && firebase deploy --only firestore,storage,functions`.

Bon à savoir : Vercel limite chaque envoi à 4,5 Mo. Les photos sont réduites dans le navigateur avant
l'envoi (environ 0,3 à 1 Mo) et un message vocal de 5 minutes pèse moins de 2 Mo : pas de souci en pratique.
Cloudflare Pages reste possible (`wrangler.jsonc`, `npm run deploy`).

**Devenir administrateur** (accès à `/admin`) : Console Firebase → Authentication → copiez votre UID ;
puis Firestore → créez la collection `admins` avec un document dont l'identifiant est cet UID
(contenu libre, par ex. `note: "moi"`). Personne ne peut se nommer administrateur depuis l'appli ou le site.
Les index nécessaires (activité, abonnés, signalements) sont dans `android-app/firestore.indexes.json` :
pensez à `firebase deploy --only firestore` après la mise à jour.

**Appels fiables sur tous les réseaux (recommandé)** : sans relais, environ 1 appel sur 5 échoue
(réseaux mobiles, box d'entreprise). Créez une clé TURN gratuite (1 000 Go/mois) sur Cloudflare :
tableau de bord → *Realtime* → *TURN Server* → *Create*, puis dans `android-app/functions/.env`
(fichier jamais publié sur GitHub) :

```
TURN_KEY_ID=identifiant-de-la-cle
TURN_API_TOKEN=jeton-api
```

et `firebase deploy --only functions`. Le site et l'appli l'utilisent automatiquement.

**Développement local, sans toucher à la vraie base** (émulateurs Firebase, Java 11+ requis) :

```bash
npm run emulators          # terminal 1 : émulateurs Auth + Firestore + Storage avec les règles
npm run build && npm run dev:emulators   # terminal 2 : site sur http://localhost:8788
```

## ⚙️ Configuration CI/CD

Le projet utilise GitHub Actions pour builder automatiquement l'APK et l'AAB à chaque push.

### Secrets requis dans GitHub :
- `KEYSTORE_BASE64` — Keystore encodé en base64
- `KEYSTORE_PASSWORD` — Mot de passe du keystore
- `KEY_ALIAS` — Alias de la clé
- `KEY_PASSWORD` — Mot de passe de la clé
- `GOOGLE_SERVICES_JSON` — Contenu du fichier google-services.json

## 🚀 Prochaines étapes

- [x] Messagerie privée
- [x] Appels audio/vidéo WebRTC
- [ ] Appels de groupe
- [ ] Reels / vidéos courtes
- [ ] Système de monétisation
- [ ] Marketplace

## 📄 Licence

Projet privé — Tous droits réservés.
