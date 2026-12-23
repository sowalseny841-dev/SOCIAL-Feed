// Tests des règles : conversations privées (groupes « direct ») et appels
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import { doc, collection, setDoc, getDoc, getDocs, updateDoc, deleteDoc, addDoc, query, where, serverTimestamp, arrayUnion, writeBatch, increment } from 'firebase/firestore';
import { readFileSync } from 'node:fs';

const env = await initializeTestEnvironment({
  projectId: 'socialfeed-dm-test',
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8080 },
});
let fails = 0;
async function t(name, p, expectOk) {
  try { await (expectOk ? assertSucceeds(p) : assertFails(p)); console.log('PASS', name); }
  catch (e) { fails++; console.log('FAIL', name, '-', String(e.message).split('\n')[0]); }
}
const ok = (n, p) => t(n, p, true), ko = (n, p) => t(n, p, false);
const dbs = {};
const db = (u) => (dbs[u || ''] ||= (u ? env.authenticatedContext(u) : env.unauthenticatedContext()).firestore());
// uid triés : alice < bob < charlie < dina
const A = db('alice'), B = db('bob'), C = db('charlie'), D = db('dina');

await env.clearFirestore();
await env.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore();
  for (const u of ['alice', 'bob', 'charlie', 'dina']) await setDoc(doc(f, 'users', u), { uid: u, username: u, displayName: u });
  await setDoc(doc(f, 'users', 'dina', 'blocked', 'alice'), { name: 'alice' }); // dina a bloqué alice
  await setDoc(doc(f, 'users', 'charlie', 'blocked', 'bob'), { name: 'bob' });  // charlie a bloqué bob (après la conversation)
  await setDoc(doc(f, 'groups', 'g1'), { name: 'Normal', ownerId: 'alice', memberIds: ['alice', 'bob'], adminIds: ['alice'], memberNames: {}, unread: {}, inviteCode: 'ABCD2345' });
});

const dmDoc = (ids, extra = {}) => ({
  direct: true, name: '', emoji: '', ownerId: '', adminIds: [], memberIds: ids,
  memberNames: Object.fromEntries(ids.map((i) => [i, i])), unread: Object.fromEntries(ids.map((i) => [i, 0])),
  onlyAdminsPost: false, createdAt: serverTimestamp(), updatedAt: serverTimestamp(), ...extra,
});

// ── Création ──
await ok('alice ouvre une conversation avec bob', setDoc(doc(A, 'groups', 'dm_alice_bob'), dmDoc(['alice', 'bob'])));
await ok('charlie ouvre une conversation avec bob', setDoc(doc(C, 'groups', 'dm_bob_charlie'), dmDoc(['bob', 'charlie'])));
await ko('bob ne peut pas ouvrir de conversation avec charlie qui l\'a bloqué', setDoc(doc(B, 'groups', 'dm_bob_charlie2'), dmDoc(['bob', 'charlie'])));
await ko('mauvais identifiant', setDoc(doc(A, 'groups', 'dm_x'), dmDoc(['alice', 'charlie'])));
await ko('ordre non trié', setDoc(doc(C, 'groups', 'dm_charlie_alice'), dmDoc(['charlie', 'alice'])));
await ko('conversation entre deux autres personnes', setDoc(doc(A, 'groups', 'dm_bob_dina'), dmDoc(['bob', 'dina'])));
await ko('trois personnes', setDoc(doc(A, 'groups', 'dm_alice_bob_charlie'), dmDoc(['alice', 'bob', 'charlie'])));
await ko('avec soi-même', setDoc(doc(A, 'groups', 'dm_alice_alice'), dmDoc(['alice', 'alice'])));
await ko('avec un admin', setDoc(doc(A, 'groups', 'dm_alice_charlie'), dmDoc(['alice', 'charlie'], { adminIds: ['alice'] })));
await ko('avec une personne qui vous a bloqué', setDoc(doc(A, 'groups', 'dm_alice_dina'), dmDoc(['alice', 'dina'])));
await ko('avec un compte inexistant', setDoc(doc(A, 'groups', 'dm_alice_zed'), dmDoc(['alice', 'zed'])));
await ko('groupe normal marqué « direct » détourné', setDoc(doc(A, 'groups', 'g2'), { ...dmDoc(['alice']), direct: true, ownerId: 'alice', adminIds: ['alice'], name: 'x', inviteCode: 'ZZZZ2345' }));

// ── Lecture et verrouillage ──
await ok('bob lit la conversation', getDoc(doc(B, 'groups', 'dm_alice_bob')));
await ko('charlie ne lit pas la conversation d\'alice et bob', getDoc(doc(C, 'groups', 'dm_alice_bob')));
await ok('liste de mes discussions (groupes + privées)', getDocs(query(collection(B, 'groups'), where('memberIds', 'array-contains', 'bob'))));
await ko('ajouter un 3e membre', updateDoc(doc(A, 'groups', 'dm_alice_bob'), { memberIds: arrayUnion('charlie') }));
await ko('quitter la conversation (retire un membre)', updateDoc(doc(B, 'groups', 'dm_alice_bob'), { memberIds: ['alice'] }));
await ko('charlie s\'invite', updateDoc(doc(C, 'groups', 'dm_alice_bob'), { memberIds: ['alice', 'bob', 'charlie'], joinCode: '' }));
await ko('se nommer admin', updateDoc(doc(A, 'groups', 'dm_alice_bob'), { adminIds: ['alice'] }));
await ko('supprimer la conversation', deleteDoc(doc(A, 'groups', 'dm_alice_bob')));
await ok('couper les notifications pour soi', updateDoc(doc(A, 'groups', 'dm_alice_bob'), { mutedBy: ['alice'] }));

// ── Messages ──
const send = (d, gid, me, other, text = 'Salut') => {
  const b = writeBatch(d);
  b.set(doc(collection(d, 'groups', gid, 'messages')), { senderId: me, senderName: me, text, system: false, deleted: false, type: 'text', createdAt: serverTimestamp() });
  b.update(doc(d, 'groups', gid), { lastMessage: { text, senderId: me, senderName: me, system: false, at: serverTimestamp() }, updatedAt: serverTimestamp(), [`unread.${other}`]: increment(1) });
  return b.commit();
};
await ok('alice écrit à bob', send(A, 'dm_alice_bob', 'alice', 'bob'));
await ok('bob répond', send(B, 'dm_alice_bob', 'bob', 'alice'));
await ok('bob lit les messages', getDocs(collection(B, 'groups', 'dm_alice_bob', 'messages')));
await ko('charlie ne lit pas les messages', getDocs(collection(C, 'groups', 'dm_alice_bob', 'messages')));
await ko('bob n\'écrit plus à charlie qui l\'a bloqué', send(B, 'dm_bob_charlie', 'bob', 'charlie'));
await ok('charlie peut toujours écrire à bob', send(C, 'dm_bob_charlie', 'charlie', 'bob'));
await ok('groupe normal : inchangé', send(A, 'g1', 'alice', 'bob'));

// ── Appels ──
const offer = { type: 'offer', sdp: 'v=0 offre' }, answer = { type: 'answer', sdp: 'v=0 réponse' };
const call = (from, to, gid, extra = {}) => ({ callerId: from, calleeId: to, callerName: from, calleeName: to, groupId: gid, video: false, status: 'ringing', offer, answer: null, createdAt: serverTimestamp(), ...extra });
await ok('alice appelle bob', setDoc(doc(A, 'calls', 'c1'), call('alice', 'bob', 'dm_alice_bob')));
await ok('bob voit l\'appel entrant', getDocs(query(collection(B, 'calls'), where('calleeId', '==', 'bob'), where('status', '==', 'ringing'))));
await ko('charlie ne voit pas l\'appel', getDoc(doc(C, 'calls', 'c1')));
await ko('appeler hors conversation privée (groupe normal)', setDoc(doc(A, 'calls', 'c2'), call('alice', 'bob', 'g1')));
await ko('appeler quelqu\'un qui n\'est pas dans la conversation', setDoc(doc(A, 'calls', 'c3'), call('alice', 'charlie', 'dm_alice_bob')));
await ko('appeler au nom d\'un autre', setDoc(doc(A, 'calls', 'c4'), call('bob', 'alice', 'dm_alice_bob')));
await ko('bob appelle charlie qui l\'a bloqué', setDoc(doc(B, 'calls', 'c5'), call('bob', 'charlie', 'dm_bob_charlie')));
await ko('champ inattendu', setDoc(doc(A, 'calls', 'c6'), call('alice', 'bob', 'dm_alice_bob', { extra: 1 })));
await ko('déjà accepté à la création', setDoc(doc(A, 'calls', 'c7'), call('alice', 'bob', 'dm_alice_bob', { status: 'accepted' })));
await ko('l\'appelant ne peut pas « décrocher »', updateDoc(doc(A, 'calls', 'c1'), { status: 'accepted', answer }));
await ko('décrocher sans réponse', updateDoc(doc(B, 'calls', 'c1'), { status: 'accepted' }));
await ko('modifier l\'offre', updateDoc(doc(B, 'calls', 'c1'), { offer: answer }));
await ok('bob décroche', updateDoc(doc(B, 'calls', 'c1'), { status: 'accepted', answer, answeredAt: serverTimestamp() }));
await ko('changer la réponse en cours d\'appel', updateDoc(doc(A, 'calls', 'c1'), { status: 'ended', answer: offer }));
await ok('alice raccroche', updateDoc(doc(A, 'calls', 'c1'), { status: 'ended', endedAt: serverTimestamp() }));
await ko('appel terminé : plus de changement', updateDoc(doc(B, 'calls', 'c1'), { status: 'accepted', answer }));
await ko('suppression interdite', deleteDoc(doc(A, 'calls', 'c1')));
await ok('appel 2', setDoc(doc(A, 'calls', 'c8'), call('alice', 'bob', 'dm_alice_bob', { video: true })));
await ok('bob refuse', updateDoc(doc(B, 'calls', 'c8'), { status: 'declined', endedAt: serverTimestamp() }));
await ok('appel 3', setDoc(doc(A, 'calls', 'c9'), call('alice', 'bob', 'dm_alice_bob')));
await ko('l\'appelant ne peut pas « refuser »', updateDoc(doc(A, 'calls', 'c9'), { status: 'declined' }));
await ok('sans réponse : appel manqué', updateDoc(doc(A, 'calls', 'c9'), { status: 'missed', endedAt: serverTimestamp() }));

await env.cleanup();
console.log(fails ? `\n${fails} ÉCHEC(S)` : '\nTOUS LES TESTS MESSAGERIE PASSENT');
process.exit(fails ? 1 : 0);
