#!/bin/bash
# Parcours de bout en bout : de vraies actions dans l'appli (compte démo Aminata).
# Le résultat est vérifié ensuite dans la base par e2e-check.mjs. Sortie : captures/e2e-*.png, captures/e2e.txt
set -u
OUT=captures; mkdir -p $OUT
UI="python3 android-app/tools/ui.py"
LOG=$OUT/e2e.txt; : > $LOG
exec > >(tee -a $LOG) 2>&1   # tout est noté, y compris « introuvable : … »
step() { echo "▶ $1"; }
check() { if $UI has "$1"; then echo "  ✓ à l'écran : $1"; else echo "  ✗ absent de l'écran : $1"; fi; }
shot() { sleep "${2:-2}"; adb exec-out screencap -p > "$OUT/e2e-$1.png"; }
home() { adb shell am start -W -f 0x10008000 -n com.socialfeed.app/.ui.feed.MainActivity >/dev/null; $UI wait btnNavFeed 15; sleep 3; }
read W H < <(adb shell wm size | tail -1 | sed 's/.*: //; s/x/ /' | tr -d '\r')
scroll() { adb shell input swipe $((W/2)) $((H*7/10)) $((W/2)) $((H*3/10)) 700; sleep 2; }

step "1. Publier un texte"
home; $UI tap btnCreatePost; $UI field 0; $UI type "Test E2E bonjour Conakry"; $UI tap "Publier"; sleep 4
home; check "Test E2E bonjour Conakry"; shot publication

step "2. Aimer la publication du haut"
$UI tap btnLike; sleep 2

step "3. Commenter"
$UI tap btnComment; $UI field 0; $UI type "Commentaire E2E"; $UI tap "Envoyer le commentaire"; sleep 3
check "Commentaire E2E"; shot commentaire; $UI back; $UI back

step "4. Changer son vote au sondage (Samedi matin → Dimanche)"
# « Samedi après-midi » n'existe que dans le sondage (un événement peut aussi tomber un dimanche)
home; for i in 1 2 3 4 5; do $UI has "Samedi après-midi" && break; scroll; done
$UI tap "Dimanche, "; sleep 3; shot sondage

step "5. Participer à l'événement"
home; for i in 1 2 3 4; do $UI has "Je participe" && break; scroll; done
$UI tap "Je participe"; sleep 3; check "✓ Je participe"; shot evenement

step "6. Rejoindre un groupe public"
home; $UI tap btnNavGroups; $UI tap "Découvrir"; $UI tap "Étudiants de Conakry"; $UI tap "Rejoindre"; sleep 4
check "a rejoint le groupe"; shot groupe-public

step "7. Écrire dans le groupe"
$UI tap etMessage; $UI type "Salut E2E"; $UI tap btnSend; sleep 3; check "Salut E2E"

step "8. Hors connexion : écrire, puis reconnecter"
adb shell "svc wifi disable; svc data disable"; sleep 6
check "Hors connexion"; shot hors-connexion 1
$UI tap etMessage; $UI type "Message hors ligne E2E"; $UI tap btnSend; sleep 3
adb shell "svc wifi enable; svc data enable"; sleep 15
check "Message hors ligne E2E"

step "9. Rechercher"
home; adb shell am start -W -n com.socialfeed.app/.ui.feed.SearchActivity >/dev/null; sleep 2; $UI type cuisine; sleep 5
check "Cuisine guinéenne"; shot recherche

step "10. Tournoi : accepter l'invitation de Dixinn Stars"
home; $UI tap "Tournois"; sleep 3; check "Dixinn Stars"; shot tournois
$UI tap "Accepter"; sleep 4

step "11. Tournoi : l'organisatrice valide Kaloum FC (5 joueurs)"
$UI tap "Tournoi 5×5 des quartiers"; sleep 3; check "Vous êtes joueur"; shot tournoi
for i in 1 2 3; do $UI has "Kaloum FC" && break; scroll; done
$UI tap "Kaloum FC"; sleep 2; shot fiche-equipe
$UI tap "Valider l'équipe"; sleep 3; check "Validée"

step "12. Tirage au sort (3 équipes validées → 1 poule, Dixinn Stars non validée exclue)"
$UI back; sleep 2; check "Qui peut créer des tournois"; shot tournois-admin
$UI tap "Tournoi 5×5 des quartiers"; sleep 3
$UI tap "tirer au sort"; sleep 2; $UI tap "Lancer le tirage"; sleep 5
check "POULE A"; check "Aucun match joué"; shot poules
$UI tap "Onglet Matchs"; sleep 2; check "journée 1"; shot matchs

step "13. Match en direct : coup d'envoi, but à domicile, fin du match"
$UI tap "contre"; sleep 2; $UI tap "Coup d'envoi"; sleep 4; check "EN DIRECT"
$UI tap "But pour"; sleep 2; $UI pick 0; sleep 4; check "Score 1 à 0"; shot feuille-de-match
$UI tap "Fin du match"; sleep 2; $UI tap "Terminer"; sleep 4; check "Match terminé"
$UI back; sleep 1
$UI tap "Onglet Poules"; sleep 2; check "3 pts"; check "en position de qualification"; shot classement
$UI tap "Onglet Buteurs"; sleep 2; check "MEILLEURS BUTEURS"; check ", 1 but"; shot buteurs

step "14. Fin des poules : les 2 autres matchs (0 – 0)"
$UI tap "Onglet Matchs"; sleep 2
for k in 1 2; do
  for i in 1 2 3 4; do $UI has "à jouer" && break; scroll; done
  $UI tap "à jouer"; sleep 2; $UI tap "Coup d'envoi"; sleep 3; $UI tap "Fin du match"; sleep 2; $UI tap "Terminer"; sleep 3; $UI back; sleep 1
done

step "15. Phase finale (1 poule → finale entre les 2 premiers), finale jouée 1 – 0"
$UI back; sleep 2; $UI tap "Tournoi 5×5 des quartiers"; sleep 3
$UI tap "Lancer la phase finale"; sleep 4
for i in 1 2 3 4; do $UI has "Finale" && break; scroll; done; check "Finale"; shot phase-finale
for i in 1 2 3 4; do $UI has "à jouer" && break; scroll; done
$UI tap "à jouer"; sleep 2; $UI tap "Coup d'envoi"; sleep 3
check "EN DIRECT"
# But saisi sans réseau : l'arbitre voit qu'il partira au retour de la connexion
adb shell "svc wifi disable; svc data disable"; sleep 6
$UI tap "But pour"; sleep 2; $UI pick 0; sleep 3; check "En attente de réseau"; shot but-hors-connexion
adb shell "svc wifi enable; svc data enable"; sleep 20
if $UI has "En attente de réseau"; then echo "  ✗ toujours en attente après le retour du réseau"; else echo "  ✓ but envoyé au retour du réseau"; fi
$UI tap "Fin du match"; sleep 2; $UI tap "Terminer"; sleep 3; $UI back; sleep 1

step "16. Clôture : champion annoncé et publié dans le fil"
$UI back; sleep 2; $UI tap "Tournoi 5×5 des quartiers"; sleep 3
$UI tap "Clôturer et annoncer le champion"; sleep 2; $UI tap "Clôturer et publier"; sleep 5
check "Champion :"; shot palmares

step "17. Affiche du tournoi à partager"
$UI tap "Plus d'actions"; sleep 1; $UI tap "Partager le suivi en direct"; sleep 4; shot partage-lien; $UI back; sleep 2
$UI tap "Plus d'actions"; sleep 1; $UI tap "Partager l'affiche du tournoi"; sleep 4; shot partage-affiche; $UI back; sleep 2
adb exec-out run-as com.socialfeed.app cat cache/affiche-tournoi.png > $OUT/e2e-affiche.png || true

step "18. Arbitres : nommer Ibrahima, puis le retirer (avec confirmation)"
$UI tap "Plus d'actions"; sleep 1; $UI tap "Arbitres (0)"; sleep 2; $UI tap "Nommer un arbitre"; sleep 2
$UI field 0; $UI type "ibra"; sleep 4; $UI tap "Ibrahima Sow"; sleep 3
shot clavier-ferme
$UI tap "Plus d'actions"; sleep 1; check "Arbitres (1)"; $UI tap "Arbitres (1)"; sleep 3; check "Ibrahima Sow"; shot arbitres
$UI tap "Retirer Ibrahima Sow des arbitres"; sleep 1; check "Il ne pourra plus saisir"; $UI tap "Retirer"; sleep 3
$UI tap "Plus d'actions"; sleep 1; check "Arbitres (0)"; $UI back; sleep 1

step "19. Mode sombre : contraste du tournoi"
adb shell cmd uimode night yes; sleep 5; shot tournoi-sombre
$UI tap "Onglet Matchs"; sleep 2; $UI tap "Terminé"; sleep 2; shot feuille-sombre; $UI back; sleep 1
adb shell cmd uimode night no; sleep 3

step "20a. Accueil façon Facebook : cartes des stories, barre qui se cache"
home; check "Créer une story"; shot accueil-stories
scroll; shot accueil-defile; $UI tap btnNavFeed; sleep 2; check "Créer une story"

step "20c. Publication à plusieurs photos : grille et visionneuse"
home; for i in 1 2 3 4 5 6; do $UI has "Photo 2 sur 4" && break; scroll; sleep 1; done
check "Photo 2 sur 4"; shot publication-4-photos
$UI tap "Photo 2 sur 4"; sleep 3; check "2 / 4"; check "Belle journée à Conakry"; shot visionneuse-photos
adb shell input swipe $((W*8/10)) $((H/2)) $((W/10)) $((H/2)) 250; sleep 2; check "3 / 4"; $UI tap "Fermer"; sleep 2

step "20b. Story : ajouter une musique (Sélection, Plus de sons, Deezer)"
$UI tap btnNavFeed; sleep 3; $UI tap "Créer une story"; sleep 2; check "Prendre une photo"; check "Galerie"; check "Musique"; shot story-creer
$UI tap "Texte"; sleep 2; $UI field 0; $UI type "Bonne fete a tous"; sleep 1
$UI tap "Ajouter une musique"; sleep 6; check "Titres du moment"; shot story-musique-deezer
$UI tap "Sélection"; sleep 2; check "licences vérifiées"; check "Accompagnement djembé"; shot story-musique-selection
$UI tap "Crédits"; sleep 2; check "Crédits musicaux"; check "Michi Henning"; shot story-musique-credits; $UI back; sleep 1
$UI tap "Plus de sons"; sleep 8; shot story-musique-sons-libres
$UI tap "Sélection"; sleep 2; $UI tap "Afro"; sleep 2; check "Balafon sénoufo"; $UI tap "Accompagnement djembé"; sleep 3; check "Régler la musique"; check "Passage : de 0:00 à 0:15"; check "Volume : 100 %"; shot story-musique-reglage; $UI tap "OK"; sleep 2; check "Publier"; check "faites glisser l'autocollant"; shot story-musique-choisie
adb shell input swipe $((W/2)) $((H*45/100)) $((W/4)) $((H*35/100)) 600; sleep 1; $UI tap "Autocollant musique : Accompagnement djembé · Michi Henning"; sleep 2; sleep 4; check "Accompagnement djembé"; shot story-autocollant
adb logcat -c
$UI tap "Publier"; sleep 6; $UI tap "Votre story"; shot story-musique-lecture 2
if adb logcat -d -s StoryMusic:I | grep -q "autocollant : .* style 1"; then echo "  ✓ autocollant affiché à sa place, style verre sombre"; else echo "  ✗ autocollant non affiché"; fi
if adb logcat -d -s StoryMusic:I | grep -q "lecture"; then echo "  ✓ musique de la story jouée"; else echo "  ✗ musique de la story non jouée"; fi
adb logcat -d -s StoryMusic:* | grep StoryMusic | tail -5 | sed 's/^/    /'
$UI back; sleep 2

step "20d. Appel de groupe avec un 2e participant (Mamadou, via le relais TURN)"
adb shell pm grant com.socialfeed.app android.permission.RECORD_AUDIO 2>/dev/null
adb shell pm grant com.socialfeed.app android.permission.CAMERA 2>/dev/null
adb logcat -c
home; $UI tap btnNavGroups; sleep 2; $UI tap "Football Guinée"; sleep 3
check "Appel de groupe"; $UI tap "Appel de groupe"; sleep 15
check "Football Guinée"; check "Vous"; check "Mamadou Bah"; check "2 participants"; shot appel-groupe
if adb logcat -d -s Calls:I | grep -q "appel de groupe connecté"; then echo "  ✓ appel de groupe connecté à Mamadou (son direct par le relais)"; else echo "  ✗ appel de groupe non connecté"; fi
$UI tap "Quitter l'appel"; sleep 3; check "Football Guinée"
adb logcat -d -s Calls:* | tail -12 | sed 's/^/    /'
adb logcat -d -b crash | grep -E "Fatal signal|Abort message|name: |#0[0-9] |#1[0-5] " | head -22 | cut -c1-230 | sed 's/^/    /'

step "20e. Appel privé : Mamadou décroche"
adb logcat -c
home; adb shell am start -W -n com.socialfeed.app/.ui.feed.SearchActivity >/dev/null; sleep 2; $UI type Mamadou; sleep 5
$UI tap "Mamadou Bah"; sleep 4; $UI tap "Appel vocal"; sleep 15; shot appel-prive
if adb logcat -d -s Calls:I | grep -q "appel connecté"; then echo "  ✓ appel privé connecté (Mamadou a décroché)"; else echo "  ✗ appel privé non connecté"; fi
if adb shell dumpsys activity services com.socialfeed.app | grep -q "CallService"; then echo "  ✓ appel en cours gardé actif hors de l'écran (service au premier plan)"; else echo "  ✗ pas de service d'appel en cours"; fi
$UI tap "Passer en vidéo"; sleep 5; shot appel-passe-en-video
adb logcat -d -s Calls:* | grep -iE "vidéo|caméra" | tail -6
if adb logcat -d -s Calls:I | grep -qE "Calls *: passage en vidéo$"; then echo "  ✓ appel vocal passé en vidéo pendant l'appel"; else echo "  ✗ passage en vidéo impossible"; fi
$UI tap "Raccrocher"; sleep 3

step "20h. Appel entrant : le téléphone sonne, refus avec un message"
adb logcat -c
home; sleep 2
CID=$(cd "$(dirname "$0")" && FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 node e2e-ring.mjs "$PROJECT" 2>/dev/null | tail -1)
echo "  appel de Mamadou : $CID"; sleep 8
if adb logcat -d -s Calls:I | grep -q "sonnerie : mode du téléphone"; then echo "  ✓ le téléphone sonne (sonnerie jouée par l'appli)"; else echo "  ✗ pas de sonnerie"; fi
adb logcat -d -s Calls:W | grep -E "refusé|impossible" | head -3
adb shell cmd statusbar expand-notifications; sleep 2
$UI tap "Mamadou Bah"; sleep 4; shot appel-entrant
$UI tap "Refuser avec un message"; sleep 2; $UI tap "Je te rappelle tout de suite."; sleep 6
if adb logcat -d -s Calls:I | grep -q "refus avec message envoyé"; then echo "  ✓ appel refusé avec le message « Je te rappelle tout de suite. »"; else echo "  ✗ refus avec message non envoyé"; fi
if adb shell dumpsys activity services com.socialfeed.app | grep -q "CallService"; then echo "  ✗ la sonnerie continue après le refus"; else echo "  ✓ sonnerie arrêtée après le refus"; fi
adb shell cmd statusbar collapse

step "20i. Journal des appels : sortant, refusé, rappeler"
adb logcat -c
adb shell am start -W -n com.socialfeed.app/.groups.GroupsActivity >/dev/null; sleep 3
$UI tap "Journal des appels"; sleep 5; shot journal-appels
check "Appels"; check "Mamadou Bah"
if adb logcat -d -s Calls:I | grep -qE "journal des appels : [1-9]"; then echo "  ✓ appels affichés : $(adb logcat -d -s Calls:I | grep -oE 'journal des appels : [0-9]+' | tail -1)"; else echo "  ✗ journal des appels vide"; fi
$UI has "Refusé" && echo "  ✓ l'appel refusé apparaît" || echo "  ✗ l'appel refusé n'apparaît pas"
$UI back; sleep 1

step "20f. Économies : photos gardées sur le téléphone après redémarrage"
adb shell am force-stop com.socialfeed.app; adb logcat -c
home; for i in 1 2 3 4 5 6; do $UI has "Photo 2 sur 4" && break; scroll; sleep 1; done
check "Photo 2 sur 4"
if adb logcat -d -s Economies:I | grep -q "depuis le téléphone"; then echo "  ✓ photos relues depuis le téléphone (aucune lecture Firestore, aucune donnée mobile)"; else echo "  ✗ photos retéléchargées"; fi

step "20g. Économies : onglet revu sans relecture, discussion limitée aux derniers messages"
adb logcat -c
home; $UI tap "Abonnements"; sleep 4; $UI tap "Pour vous"; sleep 3
if adb logcat -d -s Economies:I | grep -q "repris de la mémoire"; then echo "  ✓ onglet « Pour vous » repris de la mémoire (aucune lecture)"; else echo "  ✗ onglet rechargé"; fi
check "Pour vous"

step "20. Profil et réglages"
home; $UI tap "Mon profil"; sleep 4; check "Modifier le profil"; check "Voir les abonnés"; shot profil
$UI back; sleep 2; $UI tap btnNavLogout; sleep 3; check "Préférences"; check "Apparence"; check "Comme le téléphone"; shot reglages
$UI tap "Apparence"; sleep 1; $UI tap "Sombre"; sleep 4; check "Sombre"; shot reglages-sombre
$UI tap "Apparence"; sleep 1; $UI tap "Comme le téléphone"; sleep 4
scroll; scroll; check "Inviter des amis"; check "Supprimer mon compte"; shot reglages-bas
$UI tap "À propos et mises à jour"; sleep 8; check "À propos de SocialFeed"; shot a-propos; $UI back; sleep 1

adb logcat -d -b crash > $OUT/e2e-plantages.txt || true
echo "Plantages : $(grep -c FATAL $OUT/e2e-plantages.txt)"
