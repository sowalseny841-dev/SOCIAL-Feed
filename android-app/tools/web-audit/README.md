# Analyse de la page publique des tournois

Outils pour vérifier les pages web (`web-public/`) avant publication :

| Outil | Ce qu'il vérifie |
|---|---|
| **Playwright** | Captures à la taille d'un téléphone (390 × 844), clair et sombre ; polices et tailles de texte réellement affichées ; icônes (émojis, images, SVG) ; cibles tactiles sous 48 px ; erreurs de la console ; fichiers chargés |
| **axe-core** | Accessibilité WCAG A/AA : contrastes, noms des boutons et liens, structure des titres, tableaux |
| **Lighthouse** | Notes sur 100 (performance en 3G lente, accessibilité, bonnes pratiques, référencement), temps d'affichage, poids de la page |
| **Impeccable** (`.claude/skills/impeccable`) | Détecteur de motifs de design : polices et couleurs incohérentes, icônes mélangées, tics de mise en page « générés » ; aussi utilisable comme skill (`/impeccable critique`, `/impeccable audit`) |

## Lancer l'analyse

```bash
cd android-app/tools/web-audit
npm install
# Navigateur : Chromium de Playwright (npx playwright install chromium) ou CHROME_PATH=/chemin/vers/chrome
cd ../..   # dossier android-app (firebase.json)
npx firebase-tools emulators:exec --only firestore --project demo-web \
  "cd tools/web-audit && node seed-live.mjs demo-web && node audit.mjs"
```

Le rapport est écrit dans `android-app/docs/audit-web/` (`rapport.md`, `rapport.json`, captures).
Pour analyser la page en ligne : `node audit.mjs --url https://social-feed-60bab.web.app/t/<identifiant>`.

`seed-live.mjs` ne fonctionne qu'avec l'émulateur (il refuse de démarrer sans `FIRESTORE_EMULATOR_HOST`).
