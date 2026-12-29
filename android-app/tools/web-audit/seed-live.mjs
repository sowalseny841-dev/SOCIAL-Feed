// Données de démonstration pour analyser la page publique (émulateur Firestore uniquement).
// Un tournoi en cours : 1 poule de 4, un match terminé, un en direct, les autres à jouer.
import { initializeApp } from 'firebase-admin/app';
import { getFirestore, Timestamp } from 'firebase-admin/firestore';

if (!process.env.FIRESTORE_EMULATOR_HOST) { console.error('FIRESTORE_EMULATOR_HOST manquant : ce script ne touche que l\'émulateur.'); process.exit(1); }
const project = process.argv[2] || 'demo-web';
initializeApp({ projectId: project });
const db = getFirestore();

const T = 'demo5x5';
const day = new Date(); day.setHours(9, 0, 0, 0);
const at = (k) => Timestamp.fromDate(new Date(day.getTime() + k * 25 * 60000));
const teams = { kaloum: 'Kaloum FC', dixinn: 'Dixinn Stars', matam: 'Matam United', ratoma: 'Ratoma City' };
await db.doc(`tournaments/${T}`).set({
  name: 'Tournoi 5×5 des quartiers', place: 'Terrain de Kaloum, Conakry', status: 'en_cours',
  startAt: Timestamp.fromDate(day), regDeadline: Timestamp.fromDate(new Date(day.getTime() - 5 * 86400000)),
  ownerId: 'org', organizerIds: ['org'], refereeIds: [], minPlayers: 5, maxPlayers: 10,
  pools: { A: Object.keys(teams) }, createdAt: Timestamp.now(),
});
const ev = (id, type, teamId, playerId, playerName, minute) => ({ id, type, teamId, playerId, playerName, minute });
const ms = [
  ['kaloum', 'dixinn', 'termine', 2, 1, [ev('e1', 'but', 'kaloum', 'p1', 'Mamadou Bah', 4), ev('e2', 'jaune', 'dixinn', 'p5', 'Ousmane Diallo', 9),
    ev('e3', 'but', 'dixinn', 'p6', 'Fatoumata Camara', 12), ev('e4', 'but', 'kaloum', 'p1', 'Mamadou Bah', 21)]],
  ['matam', 'ratoma', 'en_direct', 1, 0, [ev('e5', 'but', 'matam', 'p9', 'Alpha Condé', 7)]],
  ['kaloum', 'matam', 'prevu', null, null, []], ['dixinn', 'ratoma', 'prevu', null, null, []],
  ['kaloum', 'ratoma', 'prevu', null, null, []], ['dixinn', 'matam', 'prevu', null, null, []],
];
for (const [k, [h, a, status, hs, as, events]] of ms.entries()) {
  await db.doc(`tournaments/${T}/matches/m${k + 1}`).set({
    phase: 'poule', pool: 'A', round: Math.floor(k / 2) + 1, order: k, homeId: h, awayId: a, homeName: teams[h], awayName: teams[a],
    at: at(k), field: 'Terrain 1', status, homeScore: hs, awayScore: as, events,
    ...(status === 'en_direct' ? { startedAt: Timestamp.fromDate(new Date(Date.now() - 11 * 60000)) } : {}),
  });
}
console.log(`Tournoi de démonstration prêt : ${T}`);
