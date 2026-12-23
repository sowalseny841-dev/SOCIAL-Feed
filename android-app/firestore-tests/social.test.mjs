// Tests des règles : abonnements, jours d'activité, administrateurs, modération des signalements
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import {
  doc, collection, collectionGroup, setDoc, getDoc, getDocs, deleteDoc, updateDoc, writeBatch, query, where,
  serverTimestamp, arrayUnion, getCountFromServer,
} from 'firebase/firestore';
import { readFileSync } from 'node:fs';

const env = await initializeTestEnvironment({
  projectId: 'socialfeed-social-test',
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8080 },
});
let fails = 0;
async function t(name, p, expectOk) {
  try { await (expectOk ? assertSucceeds(p) : assertFails(p)); console.log('PASS', name); }
  catch (e) { fails++; console.log('FAIL', name, '-', String(e.message).split('\n')[0]); }
}
const ok = (n, p) => t(n, p, true);
const ko = (n, p) => t(n, p, false);
const dbs = {};
const db = (uid) => (dbs[uid || ''] ||= (uid ? env.authenticatedContext(uid) : env.unauthenticatedContext()).firestore());
const A = db('alice'), B = db('bob'), C = db('charlie'), ADM = db('admin1');

await env.clearFirestore();
await env.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore();
  for (const u of ['alice', 'bob', 'charlie', 'admin1']) await setDoc(doc(f, 'users', u), { uid: u, username: u, displayName: u });
  await setDoc(doc(f, 'admins', 'admin1'), { note: 'créé dans la console' });
  await setDoc(doc(f, 'users', 'charlie', 'blocked', 'alice'), { name: 'alice' }); // charlie a bloqué alice
  await setDoc(doc(f, 'reports', 'r1'), { reporterId: 'bob', type: 'post', targetId: 'p1', reason: 'spam', status: 'open' });
});

const follow = (d, me, other) => {
  const b = writeBatch(d);
  b.set(doc(d, 'users', me, 'following', other), { userId: other, username: other, displayName: other, createdAt: serverTimestamp() });
  b.set(doc(d, 'users', other, 'followers', me), { userId: me, username: me, displayName: me, createdAt: serverTimestamp() });
  return b.commit();
};

// ── Abonnements ──
await ok('alice s\'abonne à bob (les deux documents)', follow(A, 'alice', 'bob'));
await ok('tout membre voit les abonnés de bob', getDocs(collection(B, 'users', 'bob', 'followers')));
await ok('compter les abonnés (agrégation)', getCountFromServer(collection(C, 'users', 'bob', 'followers')));
await ko('non connecté : liste des abonnés refusée', getDocs(collection(db(null), 'users', 'bob', 'followers')));
await ko('un seul des deux documents : refusé', setDoc(doc(B, 'users', 'bob', 'following', 'charlie'), { userId: 'charlie' }));
await ko('s\'abonner à soi-même', follow(A, 'alice', 'alice'));
await ko('abonner quelqu\'un d\'autre à sa place', follow(A, 'bob', 'charlie'));
await ko('s\'abonner à une personne qui vous a bloqué', follow(A, 'alice', 'charlie'));
await ko('s\'abonner à un compte inexistant', follow(A, 'alice', 'fantome'));
await ok('bob retire alice de ses abonnés', deleteDoc(doc(B, 'users', 'bob', 'followers', 'alice')));
await ko('charlie ne touche pas aux abonnements d\'alice', deleteDoc(doc(C, 'users', 'alice', 'following', 'bob')));
{
  const b = writeBatch(A);
  b.delete(doc(A, 'users', 'alice', 'following', 'bob'));
  b.delete(doc(A, 'users', 'bob', 'followers', 'alice'));
  await ok('alice se désabonne (batch)', b.commit());
}

// ── Jours d'activité ──
const act = (d, u, day, extra = {}) => setDoc(doc(d, 'users', u, 'activity', day), { day, at: serverTimestamp(), platforms: arrayUnion('web'), ...extra }, { merge: true });
await ok('activité : alice enregistre sa journée', act(A, 'alice', '2026-12-23'));
await ok('activité : 2e plateforme le même jour', setDoc(doc(A, 'users', 'alice', 'activity', '2026-12-23'), { day: '2026-12-23', platforms: arrayUnion('android') }, { merge: true }));
await ko('activité : pas pour un autre membre', act(A, 'bob', '2026-12-23'));
await ko('activité : date mal formée', act(A, 'alice', 'hier'));
await ko('activité : champ inattendu', act(A, 'alice', '2026-12-22', { email: 'x@y.fr' }));
await ok('activité : chacun lit la sienne', getDoc(doc(A, 'users', 'alice', 'activity', '2026-12-23')));
await ko('activité : bob ne lit pas celle d\'alice', getDoc(doc(B, 'users', 'alice', 'activity', '2026-12-23')));
await ok('activité : supprimée avec le compte', deleteDoc(doc(A, 'users', 'alice', 'activity', '2026-12-22')));
await ko('activité : bob ne supprime pas celle d\'alice', deleteDoc(doc(B, 'users', 'alice', 'activity', '2026-12-23')));
await ok('admin : lit l\'activité de tous (collection group)', getDocs(query(collectionGroup(ADM, 'activity'), where('day', '>=', '2026-11-01'))));
await ko('membre : pas d\'accès à l\'activité de tous', getDocs(query(collectionGroup(B, 'activity'), where('day', '>=', '2026-11-01'))));

// ── Administrateurs et signalements ──
await ok('admin : vérifie son statut', getDoc(doc(ADM, 'admins', 'admin1')));
await ok('membre : vérifie son statut (absent)', getDoc(doc(B, 'admins', 'bob')));
await ko('membre : ne lit pas le statut des autres', getDoc(doc(B, 'admins', 'admin1')));
await ko('membre : ne peut pas se nommer admin', setDoc(doc(B, 'admins', 'bob'), { x: 1 }));
await ko('membre : ne lit pas les signalements', getDocs(collection(B, 'reports')));
await ok('admin : lit les signalements', getDocs(query(collection(ADM, 'reports'), where('status', '==', 'open'))));
await ko('admin : ne modifie pas le contenu d\'un signalement', updateDoc(doc(ADM, 'reports', 'r1'), { reason: 'autre' }));
await ok('admin : marque un signalement traité', updateDoc(doc(ADM, 'reports', 'r1'), { status: 'resolved', resolvedBy: 'admin1', resolvedAt: serverTimestamp() }));
await ko('membre : ne traite pas un signalement', updateDoc(doc(B, 'reports', 'r1'), { status: 'dismissed', resolvedBy: 'bob' }));

// ── Préférences ──
await ok('préférence : couper les notifications d\'activité', updateDoc(doc(A, 'users', 'alice'), { notifyActivity: false, notificationsSeenAt: serverTimestamp() }));

await env.cleanup();
console.log(fails ? `\n${fails} ÉCHEC(S)` : '\nTOUS LES TESTS SOCIAUX PASSENT');
process.exit(fails ? 1 : 0);
