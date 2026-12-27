// Vérifie dans la base (émulateur) que le parcours e2e.sh a vraiment enregistré ses actions.
import admin from 'firebase-admin';
admin.initializeApp({ projectId: process.argv[2] });
const db = admin.firestore();
const me = 'aminata';
let bad = 0;
const ok = (label, cond) => { console.log((cond ? '  ✓ ' : '  ✗ ') + label); if (!cond) bad++; };

const posts = await db.collection('posts').where('content', '==', 'Test E2E bonjour Conakry').get();
ok('publication enregistrée', posts.size === 1 && posts.docs[0].data().userId === me);
const top = posts.docs[0];
ok('mention J\'aime enregistrée', top && (await top.ref.collection('likes').doc(me).get()).exists);
// Le commentaire va sur la publication du haut du fil (celle que l'on vient de publier)
const com = await db.collectionGroup('comments').where('content', '==', 'Commentaire E2E').get();
ok('commentaire enregistré', com.size === 1);
ok('commentaire sur la nouvelle publication', top && com.size === 1 && com.docs[0].ref.parent.parent.id === top.id);
ok('compteur de commentaires à 1', top && (await top.ref.get()).data().commentsCount === 1);
const poll = (await db.collection('posts').where('kind', '==', 'poll').get()).docs[0];
const vote = poll && await poll.ref.collection('votes').doc(me).get();
ok('vote changé pour « Dimanche »', vote?.exists && vote.data().option === 2);
const ev = (await db.collection('posts').where('kind', '==', 'event').get()).docs[0];
ok('participation à l\'événement', ev && (await ev.ref.collection('going').doc(me).get()).exists);
const g = (await db.doc('groups/etud').get()).data();
ok('membre du groupe public', g.memberIds.includes(me));
const msgs = (await db.collection('groups/etud/messages').get()).docs.map((d) => d.data().text);
ok('message dans le groupe', msgs.includes('Salut E2E'));
ok('message écrit hors connexion envoyé au retour du réseau', msgs.includes('Message hors ligne E2E'));
const dix = (await db.doc('tournaments/t5x5/teams/dixinn').get()).data();
ok('tournoi : Aminata est joueuse de Dixinn Stars', dix.playerIds.includes(me) && !dix.invited.includes(me));
const ent = await db.doc(`tournaments/t5x5/entries/${me}`).get();
ok('tournoi : sa place est réservée (une seule équipe)', ent.exists && ent.data().teamId === 'dixinn' && ent.data().role === 'player');
ok('tournoi : Kaloum FC validée par l\'organisatrice', (await db.doc('tournaments/t5x5/teams/kaloum').get()).data().status === 'validated');
console.log(bad ? `ÉCHEC : ${bad} vérification(s)` : 'PARCOURS COMPLET VÉRIFIÉ');
process.exit(bad ? 1 : 0);
