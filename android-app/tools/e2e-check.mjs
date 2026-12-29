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
const tt = (await db.doc('tournaments/t5x5').get()).data();
const drawn = Object.values(tt.pools || {}).flat();
ok('tirage : inscriptions closes, tournoi lancé', ['en_cours', 'termine'].includes(tt.status));
ok('tirage : les 3 équipes validées sont dans les poules, pas Dixinn', drawn.length === 3 && !drawn.includes('dixinn') && drawn.includes('kaloum'));
const ms = (await db.collection('tournaments/t5x5/matches').get()).docs.map((d) => d.data()).filter((m) => m.phase === 'poule');
const pairs = new Set(ms.map((m) => [m.homeId, m.awayId].sort().join('-')));
ok('calendrier : 3 matchs, chacun contre chacun une fois', ms.length === 3 && pairs.size === 3);
const first = ms.map((m) => m.at.toDate()).sort((x, y) => x - y)[0];
ok('calendrier : premier match à 9 h, puis toutes les 25 min', first && first.getHours() === 9 && first.getMinutes() === 0
  && ms.map((m) => m.at.toMillis()).sort().every((v, i, a) => i === 0 || v - a[i - 1] === 25 * 60000));
const ended = ms.filter((m) => m.status === 'termine' && (m.homeScore ?? 0) + (m.awayScore ?? 0) > 0);
const fin = ended[0];
ok('match : un match terminé sur 1 – 0', ended.length === 1 && fin.homeScore === 1 && fin.awayScore === 0);
const homeTeam = fin && (await db.doc(`tournaments/t5x5/teams/${fin.homeId}`).get()).data();
ok('match : le but est attribué à un joueur de l\'équipe à domicile', fin && fin.events?.length === 1 && fin.events[0].type === 'but'
  && fin.events[0].teamId === fin.homeId && homeTeam.playerIds.includes(fin.events[0].playerId));
const all = (await db.collection('tournaments/t5x5/matches').get()).docs.map((d) => d.data());
const pool = all.filter((m) => m.phase === 'poule');
ok('poules : les 3 matchs terminés', pool.length === 3 && pool.every((m) => m.status === 'termine'));
const pts = {};
for (const m of pool) {
  for (const id of [m.homeId, m.awayId]) pts[id] ??= { p: 0, d: 0, g: 0 };
  const h = m.homeScore ?? 0, a = m.awayScore ?? 0;
  pts[m.homeId].d += h - a; pts[m.awayId].d += a - h; pts[m.homeId].g += h; pts[m.awayId].g += a;
  if (h > a) pts[m.homeId].p += 3; else if (h < a) pts[m.awayId].p += 3; else { pts[m.homeId].p++; pts[m.awayId].p++; }
}
const top2 = Object.entries(pts).sort((x, y) => y[1].p - x[1].p || y[1].d - x[1].d || y[1].g - x[1].g).slice(0, 2).map((e) => e[0]).sort();
const finals = all.filter((m) => m.phase === 'finale');
ok('phase finale : une finale entre les 2 premiers de la poule', finals.length === 1 && [finals[0].homeId, finals[0].awayId].sort().join() === top2.join());
const fm = finals[0];
ok('finale : terminée, vainqueur enregistré', fm && fm.status === 'termine' && fm.winnerId === fm.homeId && fm.homeScore === 1);
const tf = (await db.doc('tournaments/t5x5').get()).data();
const champ = fm && (await db.doc(`tournaments/t5x5/teams/${fm.winnerId}`).get()).data().name;
ok('palmarès : tournoi terminé, champion = vainqueur de la finale', tf.status === 'termine' && tf.championName === champ);
const myPosts = (await db.collection('posts').where('userId', '==', me).get()).docs.map((d) => d.data().content || '');
ok('fil : le champion est annoncé dans une publication', myPosts.some((c) => c.includes(`${champ} remporte le Tournoi 5×5 des quartiers`)));
console.log(bad ? `ÉCHEC : ${bad} vérification(s)` : 'PARCOURS COMPLET VÉRIFIÉ');
process.exit(bad ? 1 : 0);
