// Tests des règles : accusés de lecture (readAt) et réactions aux messages
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import { doc, setDoc, getDoc, updateDoc, deleteDoc, serverTimestamp, deleteField, Timestamp } from 'firebase/firestore';
import { readFileSync } from 'node:fs';

const env = await initializeTestEnvironment({
  projectId: 'socialfeed-receipts-test',
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8080 },
});
let fails = 0;
async function t(name, p, expectOk) {
  try { await (expectOk ? assertSucceeds(p) : assertFails(p)); console.log('PASS', name); }
  catch (e) { fails++; console.log('FAIL', name, '-', String(e.message).split('\n')[0]); }
}
const ok = (n, p) => t(n, p, true), ko = (n, p) => t(n, p, false);
const db = (u) => env.authenticatedContext(u).firestore();
const A = db('alice'), B = db('bob'), C = db('charlie');

await env.clearFirestore();
await env.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore();
  for (const u of ['alice', 'bob', 'charlie']) await setDoc(doc(f, 'users', u), { uid: u, username: u, displayName: u });
  await setDoc(doc(f, 'users', 'bob', 'blocked', 'alice'), { name: 'alice' });
  await setDoc(doc(f, 'groups', 'g1'), { name: 'G', ownerId: 'alice', memberIds: ['alice', 'bob'], adminIds: ['alice'], memberNames: {}, unread: { alice: 0, bob: 3 }, readAt: {}, inviteCode: 'ABCD2345' });
  await setDoc(doc(f, 'groups', 'dm_alice_bob'), { direct: true, ownerId: '', memberIds: ['alice', 'bob'], adminIds: [], memberNames: {}, unread: {} });
  const m = { senderId: 'alice', senderName: 'alice', text: 'Salut', system: false, deleted: false, createdAt: Timestamp.now() };
  await setDoc(doc(f, 'groups', 'g1', 'messages', 'm1'), m);
  await setDoc(doc(f, 'groups', 'g1', 'messages', 'm2'), { ...m, deleted: true, text: '' });
  await setDoc(doc(f, 'groups', 'g1', 'messages', 's1'), { ...m, system: true });
  await setDoc(doc(f, 'groups', 'dm_alice_bob', 'messages', 'd1'), m);
});
const g = (d) => doc(d, 'groups', 'g1');
const m1 = (d) => doc(d, 'groups', 'g1', 'messages', 'm1');

// ── Accusés de lecture ──
await ok('bob marque la discussion comme lue', updateDoc(g(B), { 'readAt.bob': serverTimestamp(), 'unread.bob': 0 }));
await ko('bob marque « lu » pour alice', updateDoc(g(B), { 'readAt.alice': serverTimestamp() }));
await ko('heure de lecture inventée (pas celle du serveur)', updateDoc(g(B), { 'readAt.bob': Timestamp.fromMillis(Date.now() + 86400000) }));
await ko('lecture + modification des non-lus d\'alice', updateDoc(g(B), { 'readAt.bob': serverTimestamp(), 'unread.alice': 2 }));
await ko('lecture qui augmente ses non-lus', updateDoc(g(B), { 'readAt.bob': serverTimestamp(), 'unread.bob': 5 }));
await ko('lecture + changement de nom', updateDoc(g(B), { 'readAt.bob': serverTimestamp(), name: 'X' }));
await ko('charlie (non membre) marque lu', updateDoc(g(C), { 'readAt.charlie': serverTimestamp() }));

// ── Réactions ──
await ok('bob réagit ❤️', updateDoc(m1(B), { 'reactions.bob': '❤️' }));
await ok('bob change pour 😂', updateDoc(m1(B), { 'reactions.bob': '😂' }));
await ok('alice réagit 👍 à son propre message', updateDoc(m1(A), { 'reactions.alice': '👍' }));
await ok('bob retire sa réaction', updateDoc(m1(B), { 'reactions.bob': deleteField() }));
await ko('bob retire la réaction d\'alice', updateDoc(m1(B), { 'reactions.alice': deleteField() }));
await ko('bob réagit au nom d\'alice', updateDoc(m1(B), { 'reactions.alice': '😢' }));
await ko('emoji hors liste', updateDoc(m1(B), { 'reactions.bob': '💩' }));
await ko('texte au lieu d\'un emoji', updateDoc(m1(B), { 'reactions.bob': 'x'.repeat(500) }));
await ko('réaction + modification du texte', updateDoc(m1(B), { 'reactions.bob': '👍', text: 'piraté' }));
await ko('réaction sur un message supprimé', updateDoc(doc(B, 'groups', 'g1', 'messages', 'm2'), { 'reactions.bob': '👍' }));
await ko('réaction sur un message système', updateDoc(doc(B, 'groups', 'g1', 'messages', 's1'), { 'reactions.bob': '👍' }));
await ko('charlie (non membre) réagit', updateDoc(m1(C), { 'reactions.charlie': '👍' }));
await ko('alice réagit dans une conversation où bob l\'a bloquée', updateDoc(doc(A, 'groups', 'dm_alice_bob', 'messages', 'd1'), { 'reactions.alice': '👍' }));
await ok('bob (qui a bloqué) peut encore réagir', updateDoc(doc(B, 'groups', 'dm_alice_bob', 'messages', 'd1'), { 'reactions.bob': '👍' }));

// ── « En train d'écrire » ──
const ty = (d, who) => doc(d, 'groups', 'g1', 'typing', who);
await ok('bob signale qu\'il écrit', setDoc(ty(B, 'bob'), { at: serverTimestamp(), name: 'Bob' }));
await ok('alice voit que bob écrit', getDoc(ty(A, 'bob')));
await ko('charlie (non membre) ne le voit pas', getDoc(ty(C, 'bob')));
await ko('charlie (non membre) ne peut pas écrire', setDoc(ty(C, 'charlie'), { at: serverTimestamp(), name: 'C' }));
await ko('bob écrit « au nom » d\'alice', setDoc(ty(B, 'alice'), { at: serverTimestamp(), name: 'Alice' }));
await ko('heure inventée', setDoc(ty(B, 'bob'), { at: Timestamp.fromMillis(Date.now() + 3600000), name: 'Bob' }));
await ko('champ en plus', setDoc(ty(B, 'bob'), { at: serverTimestamp(), name: 'Bob', text: 'brouillon' }));
await ko('alice efface l\'indicateur de bob', deleteDoc(ty(A, 'bob')));
await ok('bob efface son indicateur', deleteDoc(ty(B, 'bob')));

await env.cleanup();
console.log(fails ? `${fails} ÉCHEC(S)` : 'TOUS LES TESTS PASSENT');
process.exit(fails ? 1 : 0);
