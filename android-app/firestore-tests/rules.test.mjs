// Tests des règles Firestore : rejoue les écritures exactes de GroupRepository.kt
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import {
  Bytes, doc, collection, collectionGroup, getDoc, deleteDoc, getDocs, setDoc, updateDoc, writeBatch, query, where, limit, orderBy,
  arrayUnion, arrayRemove, increment, serverTimestamp, deleteField, Timestamp
} from 'firebase/firestore';
import { readFileSync } from 'node:fs';

const env = await initializeTestEnvironment({
  projectId: 'socialfeed-rules-test',
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8080 },
});

let fails = 0;
async function t(name, p, expectOk) {
  try { await (expectOk ? assertSucceeds(p) : assertFails(p)); console.log('PASS', name); }
  catch (e) { fails++; console.log('FAIL', name, '-', e.message.split('\n')[0]); }
}
const ok = (n, p) => t(n, p, true);
const ko = (n, p) => t(n, p, false);

const db = (uid) => uid ? env.authenticatedContext(uid).firestore() : env.unauthenticatedContext().firestore();
const A = db('alice'), B = db('bob'), C = db('charlie'), anon = db(null);
const names = { alice: 'Alice', bob: 'Bob', charlie: 'Charlie' };

await env.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore();
  for (const [u, n] of Object.entries(names)) await setDoc(doc(f, 'users', u), { uid: u, username: u, displayName: n, email: u + '@x.fr' });
  await setDoc(doc(f, 'posts', 'p1'), { userId: 'alice', content: 'hello', likesCount: 0, commentsCount: 0 });
});

const lm = (uid, text, system) => ({ text, senderId: uid, senderName: names[uid], system, at: Timestamp.now() });
const sysMsg = (d, gid, uid, text) => [doc(collection(d, 'groups', gid, 'messages')),
  { senderId: uid, senderName: names[uid], text, system: true, deleted: false, createdAt: serverTimestamp() }];

// ── createGroup ──
const GID = 'g1', CODE = 'ABCD2345';
{
  const b = writeBatch(A);
  b.set(doc(A, 'groups', GID), {
    name: 'Foot', emoji: '⚽', description: '', inviteCode: CODE, ownerId: 'alice',
    adminIds: ['alice'], memberIds: ['alice'], memberNames: { alice: 'Alice' }, onlyAdminsPost: false,
    unread: { alice: 0 }, lastMessage: lm('alice', 'créé', true), createdAt: serverTimestamp(), updatedAt: serverTimestamp(),
  });
  b.set(doc(A, 'invites', CODE), { groupId: GID, name: 'Foot', emoji: '⚽', createdBy: 'alice' });
  b.set(...sysMsg(A, GID, 'alice', 'Alice a créé le groupe'));
  await ok('alice crée un groupe (groupe + invitation + message système)', b.commit());
}
{
  const b = writeBatch(B);
  b.set(doc(B, 'groups', 'fake'), { name: 'X', inviteCode: 'ZZZZ9999', ownerId: 'alice', adminIds: ['alice'], memberIds: ['alice'] });
  b.set(doc(B, 'invites', 'ZZZZ9999'), { groupId: 'fake', createdBy: 'bob' });
  await ko('bob ne peut pas créer un groupe au nom d\'alice', b.commit());
}

// ── Accès non-membre ──
await ko('bob (non membre) ne lit pas le groupe', getDoc(doc(B, 'groups', GID)));
await ko('bob (non membre) ne lit pas les messages', getDocs(collection(B, 'groups', GID, 'messages')));
await ok('bob lit l\'invitation s\'il connaît le code', getDoc(doc(B, 'invites', CODE)));
await ko('personne ne peut lister les invitations', getDocs(collection(B, 'invites')));
await ko('un visiteur non connecté ne lit pas l\'invitation', getDoc(doc(anon, 'invites', CODE)));

// ── join ──
function joinBatch(d, uid, code) {
  const b = writeBatch(d);
  b.update(doc(d, 'groups', GID), {
    memberIds: arrayUnion(uid), [`memberNames.${uid}`]: names[uid], [`unread.${uid}`]: 0, joinCode: code,
    lastMessage: lm(uid, 'a rejoint', true), updatedAt: serverTimestamp(),
  });
  b.set(...sysMsg(d, GID, uid, `${names[uid]} a rejoint le groupe`));
  return b.commit();
}
await ko('bob ne rejoint pas avec un mauvais code', joinBatch(B, 'bob', 'WRNG2345'));
await ok('bob rejoint avec le bon code', joinBatch(B, 'bob', CODE));
await ok('bob lit maintenant le groupe', getDoc(doc(B, 'groups', GID)));
await ok('liste "mes groupes" (array-contains)', getDocs(query(collection(B, 'groups'), where('memberIds', 'array-contains', 'bob'))));
await ko('liste des groupes sans filtre refusée', getDocs(collection(B, 'groups')));
await ok('lecture des messages par un membre', getDocs(query(collection(B, 'groups', GID, 'messages'), orderBy('createdAt'))));

// ── send ──
function sendBatch(d, uid, text, members) {
  const b = writeBatch(d);
  const m = doc(collection(d, 'groups', GID, 'messages'));
  b.set(m, { senderId: uid, senderName: names[uid], text, system: false, deleted: false, replyTo: null, createdAt: serverTimestamp() });
  const up = { lastMessage: lm(uid, text, false), updatedAt: serverTimestamp(), [`unread.${uid}`]: 0 };
  members.filter(x => x !== uid).forEach(x => { up[`unread.${x}`] = increment(1); });
  b.update(doc(d, 'groups', GID), up);
  return b.commit().then(() => m.id);
}
let bobMsg;
await ok('bob envoie un message (+1 non-lu pour alice)', sendBatch(B, 'bob', 'Salut', ['alice', 'bob']).then(id => { bobMsg = id; }));
let g1; await env.withSecurityRulesDisabled(async c => { g1 = (await getDoc(doc(c.firestore(), 'groups', GID))).data(); });
if (g1.unread.alice !== 1) { fails++; console.log('FAIL compteur non-lu alice =', g1.unread.alice); } else console.log('PASS compteur non-lu alice = 1');
await ok('alice marque comme lu', updateDoc(doc(A, 'groups', GID), { 'unread.alice': 0 }));
let aliceMsg;
await ok('alice envoie un message', sendBatch(A, 'alice', 'Match à 10h', ['alice', 'bob']).then(id => { aliceMsg = id; }));
await ko('bob ne peut pas usurper l\'expéditeur', setDoc(doc(collection(B, 'groups', GID, 'messages')), { senderId: 'alice', senderName: 'Alice', text: 'faux', system: false, deleted: false }));
await ko('message trop long refusé', setDoc(doc(collection(B, 'groups', GID, 'messages')), { senderId: 'bob', senderName: 'Bob', text: 'x'.repeat(2001), system: false, deleted: false }));

// Photo de profil sans Storage : users/{uid}/media/avatar
const jpeg = (n) => Bytes.fromUint8Array(new Uint8Array(n));
await ok('alice enregistre sa photo de profil', setDoc(doc(A, 'users', 'alice', 'media', 'avatar'), { data: jpeg(9000) }));
await ok('bob voit la photo d\'alice', getDoc(doc(B, 'users', 'alice', 'media', 'avatar')));
await ko('sans compte : photo illisible', getDoc(doc(anon, 'users', 'alice', 'media', 'avatar')));
await ko('bob ne peut pas changer la photo d\'alice', setDoc(doc(B, 'users', 'alice', 'media', 'avatar'), { data: jpeg(100) }));
await ko('photo trop lourde refusée', setDoc(doc(A, 'users', 'alice', 'media', 'avatar'), { data: jpeg(70000) }));
await ko('autre document que avatar refusé', setDoc(doc(A, 'users', 'alice', 'media', 'video'), { data: jpeg(100) }));
await ko('champ en trop refusé', setDoc(doc(A, 'users', 'alice', 'media', 'avatar'), { data: jpeg(100), x: 1 }));
await ok('alice retire sa photo', deleteDoc(doc(A, 'users', 'alice', 'media', 'avatar')));

// ── Droits des membres ──
await ko('bob (membre) ne renomme pas le groupe', updateDoc(doc(B, 'groups', GID), { name: 'Piraté' }));
await ko('bob (membre) n\'épingle pas', updateDoc(doc(B, 'groups', GID), { pinned: { id: 'x', name: 'Bob', text: 'x' } }));
await ko('bob (membre) ne retire pas alice', updateDoc(doc(B, 'groups', GID), { memberIds: arrayRemove('alice') }));
await ko('bob (membre) ne se nomme pas admin', updateDoc(doc(B, 'groups', GID), { adminIds: arrayUnion('bob') }));
await ko('bob ne supprime pas le message d\'alice', updateDoc(doc(B, 'groups', GID, 'messages', aliceMsg), { deleted: true, text: '' }));
await ok('bob supprime son propre message', updateDoc(doc(B, 'groups', GID, 'messages', bobMsg), { deleted: true, text: '' }));
await ko('bob ne modifie pas le texte d\'un message', updateDoc(doc(B, 'groups', GID, 'messages', aliceMsg), { text: 'modifié' }));
await ok('alice (admin) épingle un message', updateDoc(doc(A, 'groups', GID), { pinned: { id: aliceMsg, name: 'Alice', text: 'Match à 10h' } }));

// ── addMember (membre ajoute charlie) ──
{
  const b = writeBatch(B);
  b.update(doc(B, 'groups', GID), { memberIds: arrayUnion('charlie'), 'memberNames.charlie': 'Charlie', 'unread.charlie': 0, lastMessage: lm('bob', 'ajout', true), updatedAt: serverTimestamp() });
  b.set(...sysMsg(B, GID, 'bob', 'Bob a ajouté Charlie'));
  await ok('bob (membre) ajoute charlie', b.commit());
}

// ── Mode annonces ──
await ok('alice active le mode annonces', updateDoc(doc(A, 'groups', GID), { onlyAdminsPost: true }));
await ko('mode annonces : bob ne peut plus écrire', sendBatch(B, 'bob', 'test', ['alice', 'bob', 'charlie']));
await ok('mode annonces : alice (admin) écrit', sendBatch(A, 'alice', 'Annonce', ['alice', 'bob', 'charlie']));
await ok('alice désactive le mode annonces', updateDoc(doc(A, 'groups', GID), { onlyAdminsPost: false }));

// ── Retrait d'un membre par un admin ──
{
  const b = writeBatch(A);
  b.update(doc(A, 'groups', GID), { memberIds: arrayRemove('charlie'), adminIds: arrayRemove('charlie'), 'memberNames.charlie': deleteField(), 'unread.charlie': deleteField(), lastMessage: lm('alice', 'retrait', true), updatedAt: serverTimestamp() });
  b.set(...sysMsg(A, GID, 'alice', 'Charlie a été retiré(e)'));
  await ok('alice (admin) retire charlie', b.commit());
}
await ko('charlie (retiré) ne lit plus les messages', getDocs(collection(C, 'groups', GID, 'messages')));
await ok('charlie rejoint à nouveau avec le code', joinBatch(C, 'charlie', CODE));

// ── leave (membre simple) ──
{
  const b = writeBatch(C);
  b.set(...sysMsg(C, GID, 'charlie', 'Charlie a quitté le groupe'));
  b.update(doc(C, 'groups', GID), { memberIds: arrayRemove('charlie'), adminIds: arrayRemove('charlie'), 'memberNames.charlie': deleteField(), 'unread.charlie': deleteField(), lastMessage: lm('charlie', 'quitte', true), updatedAt: serverTimestamp() });
  await ok('charlie (membre) quitte le groupe', b.commit());
}

// ── leave (créateur et seul admin) → bob promu admin et créateur ──
{
  const b = writeBatch(A);
  b.set(...sysMsg(A, GID, 'alice', 'Alice a quitté le groupe'));
  b.update(doc(A, 'groups', GID), { memberIds: arrayRemove('alice'), adminIds: ['bob'], ownerId: 'bob', 'memberNames.alice': deleteField(), 'unread.alice': deleteField(), lastMessage: lm('alice', 'quitte', true), updatedAt: serverTimestamp() });
  await ok('alice (créatrice) quitte : bob devient admin et créateur', b.commit());
}

// ── regenerateInvite par le nouvel admin ──
const NEW = 'WXYZ6789';
{
  const b = writeBatch(B);
  b.delete(doc(B, 'invites', CODE));
  b.set(doc(B, 'invites', NEW), { groupId: GID, name: 'Foot', emoji: '⚽', createdBy: 'bob' });
  b.update(doc(B, 'groups', GID), { inviteCode: NEW });
  await ok('bob (admin) génère un nouveau code', b.commit());
}
await ko('l\'ancien code ne permet plus de rejoindre', joinBatch(A, 'alice', CODE));
await ok('le nouveau code fonctionne', joinBatch(A, 'alice', NEW));
await ko('alice (simple membre) ne peut pas supprimer le groupe', deleteDoc(doc(A, 'groups', GID)));

// ── deleteGroup par le créateur (bob) ──
{
  const msgs = await getDocs(collection(B, 'groups', GID, 'messages'));
  const b = writeBatch(B);
  msgs.docs.forEach(d => b.delete(d.ref));
  await ok('bob (créateur) supprime les messages', b.commit());
  const b2 = writeBatch(B);
  b2.delete(doc(B, 'invites', NEW));
  b2.delete(doc(B, 'groups', GID));
  await ok('bob (créateur) supprime le groupe et l\'invitation', b2.commit());
}

// ── Collections existantes de l'appli ──
await ko('sans connexion : plus aucune lecture des profils, même limit(1)', getDocs(query(collection(anon, 'users'), where('username', '==', 'bob'), limit(1))));
await ok('inscription : vérif. du pseudo une fois connecté', getDocs(query(collection(B, 'users'), where('username', '==', 'bob'), limit(1))));
await ko('sans connexion : liste complète des profils refusée', getDocs(collection(anon, 'users')));
await ok('recherche de membres (connecté)', getDocs(query(collection(B, 'users'), orderBy('username'), limit(8))));
await ko('bob ne gonfle pas le compteur sans son J\'aime', updateDoc(doc(B, 'posts', 'p1'), { likesCount: increment(1) }));
await ko('bob ne modifie pas le texte du post d\'alice', updateDoc(doc(B, 'posts', 'p1'), { content: 'piraté' }));
await ok('bob enregistre son like', setDoc(doc(B, 'userLikes', 'bob', 'likedPosts', 'p1'), { timestamp: Timestamp.now() }));
await ko('bob ne lit pas les likes d\'alice', getDocs(collection(B, 'userLikes', 'alice', 'likedPosts')));

// ── J'aime partagés (site + appli) et requêtes « collection group » ──
await ok('bob crée son J\'aime public', setDoc(doc(B, 'posts', 'p1', 'likes', 'bob'), { userId: 'bob', username: 'bob', displayName: 'Bob', postOwnerId: 'alice', createdAt: Timestamp.now() }));
await ko('bob ne crée pas un J\'aime au nom de charlie', setDoc(doc(B, 'posts', 'p1', 'likes', 'charlie'), { userId: 'charlie', postOwnerId: 'alice' }));
await ko('J\'aime sans auteur de la publication refusé', setDoc(doc(B, 'posts', 'p1', 'likes', 'bob'), { userId: 'bob' }));
await ok('alice voit les J\'aime reçus (collection group)', getDocs(query(collectionGroup(A, 'likes'), where('postOwnerId', '==', 'alice'))));
await ok('alice voit les commentaires reçus (collection group)', getDocs(query(collectionGroup(A, 'comments'), where('postOwnerId', '==', 'alice'))));
await ko('visiteur non connecté : pas de lecture des J\'aime', getDocs(query(collectionGroup(anon, 'likes'), where('postOwnerId', '==', 'alice'))));
await ko('alice ne supprime pas le J\'aime de bob', deleteDoc(doc(A, 'posts', 'p1', 'likes', 'bob')));
await ok('bob retire son J\'aime', deleteDoc(doc(B, 'posts', 'p1', 'likes', 'bob')));
await ok('bob commente avec postOwnerId', setDoc(doc(collection(B, 'posts', 'p1', 'comments')), { userId: 'bob', content: 'Bravo', postOwnerId: 'alice', createdAt: Timestamp.now() }));
await ok('profil sans e-mail accepté à l\'inscription', setDoc(doc(db('dina'), 'users', 'dina'), { uid: 'dina', username: 'dina', displayName: 'Dina', bio: '', avatarUrl: '', postsCount: 0 }));

// ── Étape 1 : notifications, blocage, signalements, suppression de compte ──
await ok('bob enregistre son appareil', setDoc(doc(B, 'users', 'bob', 'devices', 'tok1'), { token: 'tok1', platform: 'android', updatedAt: Timestamp.now() }));
await ko('token incohérent refusé', setDoc(doc(B, 'users', 'bob', 'devices', 'tok2'), { token: 'autre', platform: 'android' }));
await ko('alice ne lit pas les appareils de bob', getDocs(collection(A, 'users', 'bob', 'devices')));
await ok('bob bloque charlie', setDoc(doc(B, 'users', 'bob', 'blocked', 'charlie'), { name: 'Charlie', at: Timestamp.now() }));
await ko('bob ne peut pas se bloquer lui-même', setDoc(doc(B, 'users', 'bob', 'blocked', 'bob'), { name: 'Bob' }));
await ko('alice ne voit pas qui bob a bloqué', getDocs(collection(A, 'users', 'bob', 'blocked')));
await ok('bob débloque charlie', deleteDoc(doc(B, 'users', 'bob', 'blocked', 'charlie')));
await ok('bob signale un post', setDoc(doc(collection(B, 'reports')), { reporterId: 'bob', type: 'post', targetId: 'p1', reason: 'Spam', status: 'open', createdAt: Timestamp.now() }));
await ko('signalement au nom d\'un autre refusé', setDoc(doc(collection(B, 'reports')), { reporterId: 'alice', type: 'post', targetId: 'p1', reason: 'x', status: 'open' }));
await ko('signalement de type inconnu refusé', setDoc(doc(collection(B, 'reports')), { reporterId: 'bob', type: 'autre', targetId: 'p1', reason: 'x', status: 'open' }));
await ko('personne ne lit les signalements depuis l\'appli', getDocs(collection(A, 'reports')));

// Mise en sourdine d'un groupe
const G2 = 'g2', CODE2 = 'MNPQ2345';
{
  const b = writeBatch(A);
  b.set(doc(A, 'groups', G2), { name: 'Famille', emoji: '👨‍👩‍👧', description: '', inviteCode: CODE2, ownerId: 'alice', adminIds: ['alice'], memberIds: ['alice', 'bob'], memberNames: { alice: 'Alice', bob: 'Bob' }, onlyAdminsPost: false, unread: {}, createdAt: serverTimestamp(), updatedAt: serverTimestamp() });
  b.set(doc(A, 'invites', CODE2), { groupId: G2, name: 'Famille', emoji: '👨‍👩‍👧', createdBy: 'alice' });
  await t('setup groupe g2 (refusé : bob ajouté à la création)', b.commit(), false);
}
await env.withSecurityRulesDisabled(async (ctx) => {
  await setDoc(doc(ctx.firestore(), 'groups', G2), { name: 'Famille', inviteCode: CODE2, ownerId: 'alice', adminIds: ['alice'], memberIds: ['alice', 'bob'], memberNames: { alice: 'Alice', bob: 'Bob' }, onlyAdminsPost: false, unread: {} });
});
await ok('bob coupe les notifications du groupe', updateDoc(doc(B, 'groups', G2), { mutedBy: arrayUnion('bob') }));
await ko('bob ne coupe pas les notifications d\'alice', updateDoc(doc(B, 'groups', G2), { mutedBy: arrayUnion('alice') }));
await ok('bob réactive les notifications', updateDoc(doc(B, 'groups', G2), { mutedBy: arrayRemove('bob') }));
await ok('bob se remet en sourdine', updateDoc(doc(B, 'groups', G2), { mutedBy: arrayUnion('bob') }));
{
  const b = writeBatch(B);
  b.set(...sysMsg(B, G2, 'bob', 'Bob a quitté le groupe'));
  b.update(doc(B, 'groups', G2), { memberIds: arrayRemove('bob'), adminIds: arrayRemove('bob'), mutedBy: arrayRemove('bob'), 'memberNames.bob': deleteField(), 'unread.bob': deleteField(), lastMessage: lm('bob', 'quitte', true), updatedAt: serverTimestamp() });
  await ok('bob quitte un groupe où il était en sourdine', b.commit());
}

// Suppression de compte : bob supprime son profil, alice ne peut pas supprimer celui de bob
await ko('alice ne supprime pas le profil de bob', deleteDoc(doc(A, 'users', 'bob')));
await ok('bob supprime son appareil', deleteDoc(doc(B, 'users', 'bob', 'devices', 'tok1')));
await ok('bob supprime son profil', deleteDoc(doc(B, 'users', 'bob')));

// ── Réponses aux commentaires et modération ──
const cRef = (d, id) => doc(d, 'posts', 'p1', 'comments', id);
await ok('bob commente (c1)', setDoc(cRef(B, 'c1'), { userId: 'bob', content: 'Super', postOwnerId: 'alice', createdAt: Timestamp.now() }));
await ok('charlie répond à bob', setDoc(cRef(C, 'r1'), { userId: 'charlie', content: 'Oui !', postOwnerId: 'alice', parentId: 'c1', replyToName: 'Bob', createdAt: Timestamp.now() }));
await ko('réponse avec parentId invalide', setDoc(cRef(C, 'r2'), { userId: 'charlie', content: 'x', parentId: 123, createdAt: Timestamp.now() }));
await ko('réponse avec nom trop long', setDoc(cRef(C, 'r3'), { userId: 'charlie', content: 'x', parentId: 'c1', replyToName: 'x'.repeat(81), createdAt: Timestamp.now() }));
await ko('bob ne supprime pas la réponse de charlie', deleteDoc(cRef(B, 'r1')));
await ok('alice (auteure de la publication) supprime la réponse', deleteDoc(cRef(A, 'r1')));
await ok('bob supprime son commentaire', deleteDoc(cRef(B, 'c1')));

// ── Compteurs protégés et modification de publication ──
const pRef = (d) => doc(d, 'posts', 'p9');
await env.withSecurityRulesDisabled(c => setDoc(doc(c.firestore(), 'posts', 'p9'), { userId: 'alice', content: 'hello', likesCount: 3, commentsCount: 0 }));
const L = 3;
{
  const b = writeBatch(B);
  b.set(doc(B, 'posts', 'p9', 'likes', 'bob'), { userId: 'bob', postOwnerId: 'alice', createdAt: serverTimestamp() });
  b.update(pRef(B), { likesCount: L + 1 });
  await ok('bob ajoute 1 like (avec son J\'aime)', b.commit());
}
await ko('bob ne rajoute pas +1 une 2e fois', updateDoc(pRef(B), { likesCount: L + 2 }));
await ko('bob ne retire pas -1 sans supprimer son J\'aime', updateDoc(pRef(B), { likesCount: L }));
{
  const b = writeBatch(B);
  b.delete(doc(B, 'posts', 'p9', 'likes', 'bob'));
  b.update(pRef(B), { likesCount: L });
  await ok('bob retire son like (J\'aime supprimé)', b.commit());
}
await ko('bob gonfle les likes (+50)', updateDoc(pRef(B), { likesCount: L + 51 }));
await ko('bob met un compteur négatif', updateDoc(pRef(B), { likesCount: -1 }));
await ko('bob modifie le texte d\'alice', updateDoc(pRef(B), { content: 'piraté' }));
await ok('alice modifie son texte', updateDoc(pRef(A), { content: 'hello modifié', editedAt: serverTimestamp() }));
await ok('alice change son nom sur sa publication', updateDoc(pRef(A), { displayName: 'Alice D.', username: 'alice.d' }));
await ko('alice change l\'auteur', updateDoc(pRef(A), { userId: 'bob' }));
await ko('alice gonfle ses likes', updateDoc(pRef(A), { likesCount: L + 100 }));

// ── Photo de publication à part (sans Storage) ──
{
  const img = 'data:image/jpeg;base64,' + 'A'.repeat(1000);
  const b1 = writeBatch(A);
  b1.set(doc(A, 'posts', 'ph1'), { userId: 'alice', content: '', hasPhoto: true, likesCount: 0, commentsCount: 0, createdAt: Timestamp.now() });
  b1.set(doc(A, 'posts', 'ph1', 'media', 'photo'), { data: img, userId: 'alice' });
  await ok('alice publie une photo (post + photo ensemble)', b1.commit());
  await ok('bob voit la photo', getDoc(doc(B, 'posts', 'ph1', 'media', 'photo')));
  await ko('bob ajoute une photo sur la publication d\'alice', setDoc(doc(B, 'posts', 'ph1', 'media', 'photo'), { data: img, userId: 'bob' }));
  await ko('photo trop lourde', setDoc(doc(A, 'posts', 'p9', 'media', 'photo'), { data: 'data:image/jpeg;base64,' + 'A'.repeat(200001), userId: 'alice' }));
  await ko('autre type que JPEG', setDoc(doc(A, 'posts', 'p9', 'media', 'photo'), { data: 'data:text/html;base64,AAAA', userId: 'alice' }));
  await ko('bob supprime la photo d\'alice', deleteDoc(doc(B, 'posts', 'ph1', 'media', 'photo')));
  await ok('alice supprime sa photo', deleteDoc(doc(A, 'posts', 'ph1', 'media', 'photo')));
  const b2 = writeBatch(A);
  b2.set(doc(A, 'posts', 'ph2'), { userId: 'alice', content: 'Fête', hasPhoto: true, photoCount: 6, likesCount: 0, commentsCount: 0, createdAt: Timestamp.now() });
  for (const m of ['photo', 'photo2', 'photo3', 'photo4', 'photo5', 'photo6']) b2.set(doc(A, 'posts', 'ph2', 'media', m), { data: img, userId: 'alice' });
  await ok('alice publie 6 photos dans une publication', b2.commit());
  await ok('bob voit la 6e photo', getDoc(doc(B, 'posts', 'ph2', 'media', 'photo6')));
  const b3 = writeBatch(A);
  b3.set(doc(A, 'posts', 'ph3'), { userId: 'alice', content: '', hasPhoto: true, photoCount: 7, likesCount: 0, commentsCount: 0, createdAt: Timestamp.now() });
  await ko('7 photos refusées', b3.commit());
  await ko('7e photo refusée', setDoc(doc(A, 'posts', 'ph2', 'media', 'photo7'), { data: img, userId: 'alice' }));
  await ko('bob ajoute une photo à la publication d\'alice', setDoc(doc(B, 'posts', 'ph2', 'media', 'photo3'), { data: img, userId: 'bob' }));
}

// ── Mots-clés de recherche ──
await ok('alice publie avec mots-clés', setDoc(doc(A, 'posts', 'k1'), { userId: 'alice', content: 'Match de foot', keywords: ['match', 'de', 'foot'], likesCount: 0, commentsCount: 0 }));
await ko('trop de mots-clés', setDoc(doc(A, 'posts', 'k2'), { userId: 'alice', content: 'x', keywords: Array.from({ length: 41 }, (_, i) => 'm' + i), likesCount: 0, commentsCount: 0 }));
await ok('alice met à jour ses mots-clés', updateDoc(doc(A, 'posts', 'k1'), { content: 'Match ce soir', keywords: ['match', 'ce', 'soir'] }));
await ok('bob cherche une publication', getDocs(query(collection(B, 'posts'), where('keywords', 'array-contains', 'match'), limit(40))));
await ok('bob cherche une personne', getDocs(query(collection(B, 'users'), where('nameKeys', 'array-contains', 'al'), limit(15))));

// ── Stories ──
{
  const exp = (h) => Timestamp.fromMillis(Date.now() + h * 3600 * 1000);
  const st = (o) => ({ userId: 'alice', name: 'Alice', kind: 'text', text: 'Bonjour', color: 2, createdAt: serverTimestamp(), expiresAt: exp(24), ...o });
  await ok('alice publie une story texte', setDoc(doc(A, 'stories', 's1'), st({})));
  await ko('story de 3 jours', setDoc(doc(A, 'stories', 's2'), st({ expiresAt: exp(72) })));
  await ko('story au nom de bob', setDoc(doc(A, 'stories', 's3'), st({ userId: 'bob' })));
  await ko('texte trop long', setDoc(doc(A, 'stories', 's4'), st({ text: 'x'.repeat(301) })));
  await ok('story avec musique Deezer', setDoc(doc(A, 'stories', 's6'), st({ music: { source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' } })));
  await ok('story avec son libre', setDoc(doc(A, 'stories', 's7'), st({ music: { ...{ source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' }, source: 'openverse', license: 'CC BY 4.0' } })));
  await ok('story avec un son de la sélection', setDoc(doc(A, 'stories', 's12'), st({ music: { source: 'selection', id: 'accompagnement-djembe', title: 'Accompagnement djembé', artist: 'Michi Henning', url: 'https://social-feed-60bab.web.app/musique/accompagnement-djembe.m4a', link: 'https://commons.wikimedia.org/wiki/File:Djembe_accompaniment.ogg', cover: '', license: 'CC0' } })));
  await ko('musique d\'une source inconnue', setDoc(doc(A, 'stories', 's8'), st({ music: { ...{ source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' }, source: 'pirate' } })));
  await ko('musique en http', setDoc(doc(A, 'stories', 's9'), st({ music: { ...{ source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' }, url: 'http://x.mp3' } })));
  await ko('musique avec fichier dedans', setDoc(doc(A, 'stories', 's10'), st({ music: { ...{ source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' }, data: 'AAAA' } })));
  const dz = { source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' };
  await ok('musique avec passage et volume', setDoc(doc(A, 'stories', 's13'), st({ music: { ...dz, start: 7500, volume: 60 } })));
  await ok('musique avec autocollant placé', setDoc(doc(A, 'stories', 's16'), st({ music: { ...dz, x: 300, y: 820, style: 2 } })));
  await ko('autocollant hors de l\'écran', setDoc(doc(A, 'stories', 's17'), st({ music: { ...dz, x: 1500, y: 500, style: 0 } })));
  await ko('style d\'autocollant inconnu', setDoc(doc(A, 'stories', 's18'), st({ music: { ...dz, x: 500, y: 500, style: 9 } })));
  await ko('passage au-delà de 15 s', setDoc(doc(A, 'stories', 's14'), st({ music: { ...dz, start: 20000 } })));
  await ko('volume au-delà de 100', setDoc(doc(A, 'stories', 's15'), st({ music: { ...dz, volume: 150 } })));
  await ko('musique sans titre', setDoc(doc(A, 'stories', 's11'), st({ music: { ...{ source: 'deezer', id: '3135556', title: 'Harder Better', artist: 'Daft Punk', url: 'https://cdns-preview.dzcdn.net/x.mp3', link: 'https://www.deezer.com/track/3135556', cover: '', license: '' }, title: '' } })));
  const bs = writeBatch(A);
  bs.set(doc(A, 'stories', 's5'), st({ kind: 'photo', text: '' }));
  bs.set(doc(A, 'stories', 's5', 'media', 'photo'), { data: 'data:image/jpeg;base64,AAAA', userId: 'alice' });
  await ok('alice publie une story photo', bs.commit());
  await ok('bob voit les stories', getDocs(query(collection(B, 'stories'), where('expiresAt', '>', Timestamp.now()))));
  await ok('bob marque la story vue', setDoc(doc(B, 'stories', 's1', 'views', 'bob'), { name: 'Bob', at: serverTimestamp() }));
  await ko('bob marque une vue au nom de charlie', setDoc(doc(B, 'stories', 's1', 'views', 'charlie'), { name: 'C', at: serverTimestamp() }));
  await ok('alice voit qui a vu', getDocs(collection(A, 'stories', 's1', 'views')));
  await ko('charlie ne voit pas la liste des vues', getDocs(collection(C, 'stories', 's1', 'views')));
  await ko('bob supprime la story d\'alice', deleteDoc(doc(B, 'stories', 's1')));
  await ok('alice supprime sa story', deleteDoc(doc(A, 'stories', 's1')));
}

// ── Sondages et événements ──
{
  const base = { userId: 'alice', likesCount: 0, commentsCount: 0, createdAt: Timestamp.now() };
  await ok('alice crée un sondage', setDoc(doc(A, 'posts', 'poll1'), { ...base, content: 'On joue quand ?', kind: 'poll', pollOptions: ['Samedi', 'Dimanche'] }));
  await ko('sondage à 1 réponse', setDoc(doc(A, 'posts', 'poll2'), { ...base, content: 'x', kind: 'poll', pollOptions: ['Seul'] }));
  await ko('sondage à 5 réponses', setDoc(doc(A, 'posts', 'poll3'), { ...base, content: 'x', kind: 'poll', pollOptions: ['a', 'b', 'c', 'd', 'e'] }));
  await ok('bob vote', setDoc(doc(B, 'posts', 'poll1', 'votes', 'bob'), { option: 1, at: serverTimestamp() }));
  await ok('bob change son vote', setDoc(doc(B, 'posts', 'poll1', 'votes', 'bob'), { option: 0, at: serverTimestamp() }));
  await ko('vote hors des réponses', setDoc(doc(C, 'posts', 'poll1', 'votes', 'charlie'), { option: 2, at: serverTimestamp() }));
  await ko('bob vote pour charlie', setDoc(doc(B, 'posts', 'poll1', 'votes', 'charlie'), { option: 0, at: serverTimestamp() }));
  await ok('tout le monde compte les votes', getDocs(query(collection(C, 'posts', 'poll1', 'votes'), where('option', '==', 0))));
  await ko('vote sur une publication normale', setDoc(doc(B, 'posts', 'p9', 'votes', 'bob'), { option: 0, at: serverTimestamp() }));
  await ok('alice crée un événement', setDoc(doc(A, 'posts', 'ev1'), { ...base, content: '', kind: 'event', eventTitle: 'Match', eventAt: Timestamp.now(), eventPlace: 'Stade' }));
  await ko('événement sans titre', setDoc(doc(A, 'posts', 'ev2'), { ...base, content: '', kind: 'event', eventTitle: '', eventAt: Timestamp.now() }));
  await ok('bob participe', setDoc(doc(B, 'posts', 'ev1', 'going', 'bob'), { name: 'Bob', at: serverTimestamp() }));
  await ko('participer à un sondage', setDoc(doc(B, 'posts', 'poll1', 'going', 'bob'), { name: 'Bob', at: serverTimestamp() }));
  await ok('bob ne participe plus', deleteDoc(doc(B, 'posts', 'ev1', 'going', 'bob')));
}

// ── Groupes publics et modérateurs ──
{
  const D = db('dave');
  await env.withSecurityRulesDisabled(async (c) => {
    const f = c.firestore();
    await setDoc(doc(f, 'groups', 'pub'), { name: 'Foot', ownerId: 'alice', adminIds: ['alice'], modIds: ['bob'], memberIds: ['alice', 'bob', 'charlie'],
      memberNames: { alice: 'Alice', bob: 'Bob', charlie: 'Charlie' }, unread: {}, isPublic: true, inviteCode: 'PUBC2345', onlyAdminsPost: false });
    await setDoc(doc(f, 'groups', 'priv'), { name: 'Privé', ownerId: 'alice', adminIds: ['alice'], memberIds: ['alice'], memberNames: { alice: 'Alice' },
      unread: {}, isPublic: false, inviteCode: 'PRIV2345', onlyAdminsPost: false });
    await setDoc(doc(f, 'groups', 'pub', 'messages', 'm1'), { senderId: 'charlie', senderName: 'Charlie', text: 'spam', system: false, deleted: false });
  });
  await ok('dave voit les groupes publics', getDocs(query(collection(D, 'groups'), where('isPublic', '==', true))));
  await ok('dave ouvre l\'aperçu d\'un groupe public', getDoc(doc(D, 'groups', 'pub')));
  await ko('dave ne voit pas un groupe privé', getDoc(doc(D, 'groups', 'priv')));
  await ko('dave rejoint un groupe privé sans code', updateDoc(doc(D, 'groups', 'priv'), { memberIds: arrayUnion('dave'), 'memberNames.dave': 'Dave' }));
  await ko('dave ajoute charlie2 en rejoignant', updateDoc(doc(D, 'groups', 'pub'), { memberIds: ['alice', 'bob', 'charlie', 'dave', 'eve'] }));
  await ok('dave rejoint le groupe public', updateDoc(doc(D, 'groups', 'pub'), { memberIds: arrayUnion('dave'), 'memberNames.dave': 'Dave', 'unread.dave': 0 }));
  await ok('le modérateur supprime le message de charlie', updateDoc(doc(B, 'groups', 'pub', 'messages', 'm1'), { deleted: true, text: '' }));
  await ok('le modérateur épingle', updateDoc(doc(B, 'groups', 'pub'), { pinned: { id: 'm1', name: 'C', text: '' } }));
  await ko('le modérateur ne retire pas l\'admin', updateDoc(doc(B, 'groups', 'pub'), { memberIds: arrayRemove('alice') }));
  await ko('le modérateur ne change pas le nom', updateDoc(doc(B, 'groups', 'pub'), { name: 'Piraté' }));
  await ko('le modérateur ne nomme pas de modérateur', updateDoc(doc(B, 'groups', 'pub'), { modIds: ['bob', 'charlie'] }));
  await ok('le modérateur retire dave', updateDoc(doc(B, 'groups', 'pub'), { memberIds: arrayRemove('dave'), 'memberNames.dave': deleteField() }));
  await ko('charlie (membre) ne retire personne', updateDoc(doc(C, 'groups', 'pub'), { memberIds: arrayRemove('bob') }));
  await ok('l\'admin nomme charlie modérateur', updateDoc(doc(A, 'groups', 'pub'), { modIds: arrayUnion('charlie') }));
  await ok('l\'admin rend le groupe privé', updateDoc(doc(A, 'groups', 'pub'), { isPublic: false }));
}

// ── Tournois : inscriptions, une seule équipe par tournoi ──
{
  const D = db('dave'), E = db('eve'), F = db('frank');
  const future = (d) => Timestamp.fromMillis(Date.now() + d * 86400000);
  const tour = (id, extra = {}) => ({ name: 'Tournoi 5×5 de Kaloum', place: 'Kaloum', startAt: future(10), regDeadline: future(5),
    status: 'inscriptions', ownerId: 'alice', organizerIds: ['alice'], refereeIds: [], minPlayers: 5, maxPlayers: 10, ...extra });
  const team = (coach, name) => ({ name, quartier: 'Kaloum', color: '#0B6E4F', coachId: coach, coachName: coach, status: 'pending',
    playerIds: [], players: {}, invited: [] });
  const found = (D_, tid, teamId, coach, name) => { const b = writeBatch(D_);
    b.set(doc(D_, 'tournaments', tid, 'teams', teamId), team(coach, name));
    b.set(doc(D_, 'tournaments', tid, 'entries', coach), { teamId, role: 'coach', at: serverTimestamp() }); return b.commit(); };
  const accept = (D_, tid, teamId, me) => { const b = writeBatch(D_);
    b.update(doc(D_, 'tournaments', tid, 'teams', teamId), { playerIds: arrayUnion(me), invited: arrayRemove(me), [`players.${me}`]: { name: me, number: 0, pos: 'joueur' } });
    b.set(doc(D_, 'tournaments', tid, 'entries', me), { teamId, role: 'player', at: serverTimestamp() }); return b.commit(); };
  const leave = (D_, tid, teamId, me) => { const b = writeBatch(D_);
    b.update(doc(D_, 'tournaments', tid, 'teams', teamId), { playerIds: arrayRemove(me), [`players.${me}`]: deleteField() });
    b.delete(doc(D_, 'tournaments', tid, 'entries', me)); return b.commit(); };

  await env.withSecurityRulesDisabled(async (c) => { await setDoc(doc(c.firestore(), 'admins', 'alice'), { at: 1 }); });
  await ko('bob (non autorisé) ne crée pas de tournoi', setDoc(doc(B, 'tournaments', 'TB'), { ...tour('TB'), ownerId: 'bob', organizerIds: ['bob'] }));
  await ko('bob ne s\'autorise pas lui-même', setDoc(doc(B, 'tournamentCreators', 'bob'), { name: 'Bob' }));
  await ok('l\'admin autorise frank à créer des tournois', setDoc(doc(A, 'tournamentCreators', 'frank'), { name: 'Frank', at: serverTimestamp() }));
  await ok('frank (autorisé) crée un tournoi', setDoc(doc(F, 'tournaments', 'TF'), { ...tour('TF'), ownerId: 'frank', organizerIds: ['frank'] }));
  await ok('frank voit son autorisation', getDoc(doc(F, 'tournamentCreators', 'frank')));
  await ko('bob ne voit pas la liste des créateurs', getDocs(collection(B, 'tournamentCreators')));
  await ok('l\'admin retire l\'autorisation', deleteDoc(doc(A, 'tournamentCreators', 'frank')));
  await ko('frank ne crée plus de tournoi', setDoc(doc(F, 'tournaments', 'TF2'), { ...tour('TF2'), ownerId: 'frank', organizerIds: ['frank'] }));
  await ko('anonyme ne crée pas de tournoi', setDoc(doc(anon, 'tournaments', 'T'), tour('T')));
  await ko('tournoi déjà en cours à la création', setDoc(doc(A, 'tournaments', 'T'), tour('T', { status: 'en_cours' })));
  await ko('effectif autre que 5 à 10', setDoc(doc(A, 'tournaments', 'T'), tour('T', { maxPlayers: 30 })));
  await ok('alice crée le tournoi', setDoc(doc(A, 'tournaments', 'T'), tour('T')));
  await ok('bob fonde son équipe (coach)', found(B, 'T', 'kaloum', 'bob', 'Kaloum FC'));
  await ko('bob ne fonde pas une 2e équipe dans le même tournoi', found(B, 'T', 'kaloum2', 'bob', 'Kaloum B'));
  await ko('équipe sans place réservée pour le coach', setDoc(doc(E, 'tournaments', 'T', 'teams', 'x'), team('eve', 'X')));
  await ok('eve fonde son équipe', found(E, 'T', 'dixinn', 'eve', 'Dixinn Stars'));
  await ok('bob invite charlie et dave', updateDoc(doc(B, 'tournaments', 'T', 'teams', 'kaloum'), { invited: ['charlie', 'dave'] }));
  await ok('eve invite aussi charlie', updateDoc(doc(E, 'tournaments', 'T', 'teams', 'dixinn'), { invited: ['charlie'] }));
  await ko('frank (pas invité) ne s\'ajoute pas', accept(F, 'T', 'kaloum', 'frank'));
  await ko('bob n\'ajoute pas charlie sans son accord', updateDoc(doc(B, 'tournaments', 'T', 'teams', 'kaloum'), { playerIds: ['charlie'] }));
  await ok('charlie accepte l\'invitation de Kaloum FC', accept(C, 'T', 'kaloum', 'charlie'));
  await ko('charlie ne rejoint pas une 2e équipe du même tournoi', accept(C, 'T', 'dixinn', 'charlie'));
  await ko('charlie ne libère pas sa place en restant dans l\'équipe', deleteDoc(doc(C, 'tournaments', 'T', 'entries', 'charlie')));
  await ko('charlie ne modifie pas sa place', setDoc(doc(C, 'tournaments', 'T', 'entries', 'charlie'), { teamId: 'dixinn', role: 'player', at: serverTimestamp() }));
  await ko('bob ne valide pas sa propre équipe', updateDoc(doc(B, 'tournaments', 'T', 'teams', 'kaloum'), { status: 'validated' }));
  await ko('alice ne valide pas une équipe à 1 joueur', updateDoc(doc(A, 'tournaments', 'T', 'teams', 'kaloum'), { status: 'validated' }));
  await ok('charlie quitte Kaloum FC', leave(C, 'T', 'kaloum', 'charlie'));
  await ok('charlie peut alors rejoindre Dixinn Stars', accept(C, 'T', 'dixinn', 'charlie'));
  // Dans un AUTRE tournoi, charlie peut jouer avec bob
  await ok('alice crée un 2e tournoi', setDoc(doc(A, 'tournaments', 'T2'), tour('T2')));
  await ok('bob fonde son équipe dans le 2e tournoi', found(B, 'T2', 'k2', 'bob', 'Kaloum FC'));
  await ok('bob invite charlie (2e tournoi)', updateDoc(doc(B, 'tournaments', 'T2', 'teams', 'k2'), { invited: ['charlie'] }));
  await ok('charlie joue aussi dans le 2e tournoi', accept(C, 'T2', 'k2', 'charlie'));
  // Effectif : 5 minimum pour la validation, 10 maximum
  const ten = Array.from({ length: 10 }, (_, i) => 'p' + i);
  await env.withSecurityRulesDisabled(async (c) => {
    await updateDoc(doc(c.firestore(), 'tournaments', 'T', 'teams', 'kaloum'), { playerIds: ten.slice(0, 5), players: Object.fromEntries(ten.slice(0, 5).map((u) => [u, { name: u }])), invited: ['dave'] });
  });
  await ok('alice valide Kaloum FC (5 joueurs)', updateDoc(doc(A, 'tournaments', 'T', 'teams', 'kaloum'), { status: 'validated' }));
  await ko('bob ne descend pas sous 5 joueurs une fois validé', updateDoc(doc(B, 'tournaments', 'T', 'teams', 'kaloum'), { playerIds: ten.slice(0, 4), players: Object.fromEntries(ten.slice(0, 4).map((u) => [u, { name: u }])) }));
  await env.withSecurityRulesDisabled(async (c) => {
    await updateDoc(doc(c.firestore(), 'tournaments', 'T', 'teams', 'kaloum'), { playerIds: ten, players: Object.fromEntries(ten.map((u) => [u, { name: u }])) });
  });
  await ko('dave ne fait pas un 11e joueur', accept(D, 'T', 'kaloum', 'dave'));
  // Inscriptions closes
  await env.withSecurityRulesDisabled(async (c) => { await updateDoc(doc(c.firestore(), 'tournaments', 'T'), { regDeadline: Timestamp.fromMillis(Date.now() - 1000) }); });
  await ko('plus d\'équipe après la date limite', found(F, 'T', 'tard', 'frank', 'En retard'));
  // Tirage au sort et calendrier
  const match = { phase: 'poule', pool: 'A', round: 1, homeId: 'kaloum', awayId: 'dixinn', homeName: 'Kaloum FC', awayName: 'Dixinn Stars', status: 'prevu' };
  await ok('alice (organisatrice) lance le tirage', updateDoc(doc(A, 'tournaments', 'T'), { status: 'en_cours', pools: { A: ['kaloum', 'dixinn'] } }));
  await ok('alice crée un match du calendrier', setDoc(doc(A, 'tournaments', 'T', 'matches', 'm1'), match));
  await ko('bob (coach) ne crée pas de match', setDoc(doc(B, 'tournaments', 'T', 'matches', 'm2'), match));
  await ko('bob ne change pas l\'horaire', updateDoc(doc(B, 'tournaments', 'T', 'matches', 'm1'), { field: 'Terrain 2' }));
  await ok('alice change le terrain', updateDoc(doc(A, 'tournaments', 'T', 'matches', 'm1'), { field: 'Terrain 2' }));
  await ko('une équipe ne joue pas contre elle-même', setDoc(doc(A, 'tournaments', 'T', 'matches', 'm3'), { ...match, awayId: 'kaloum' }));
  await ok('tout le monde voit le calendrier', getDocs(collection(D, 'tournaments', 'T', 'matches')));
  // Matchs en direct : arbitres
  const ev = { id: 'e1', type: 'but', teamId: 'kaloum', playerId: 'p0', playerName: 'p0', minute: 3 };
  await ko('dave (pas arbitre) ne saisit pas de score', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { homeScore: 1 }));
  await ok('alice nomme dave arbitre', updateDoc(doc(A, 'tournaments', 'T'), { refereeIds: ['dave'] }));
  await ok('l\'arbitre donne le coup d\'envoi', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { status: 'en_direct', startedAt: serverTimestamp() }));
  await ok('l\'arbitre saisit un but', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { homeScore: increment(1), events: arrayUnion(ev) }));
  await ko('l\'arbitre ne change pas les équipes', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { awayId: 'autre' }));
  await ko('l\'arbitre ne change pas l\'horaire', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { field: 'Terrain 9' }));
  await ko('score négatif refusé', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { awayScore: -1 }));
  await ko('l\'arbitre ne nomme pas d\'arbitre', updateDoc(doc(D, 'tournaments', 'T'), { refereeIds: ['dave', 'bob'] }));
  // Page publique : lecture sans compte du tournoi et des matchs, rien d'autre
  await ok('visiteur sans compte : lit le tournoi', getDoc(doc(anon, 'tournaments', 'T')));
  await ok('visiteur sans compte : lit les matchs', getDocs(collection(anon, 'tournaments', 'T', 'matches')));
  await ko('visiteur sans compte : ne lit pas les équipes', getDocs(collection(anon, 'tournaments', 'T', 'teams')));
  await ko('visiteur sans compte : ne lit pas les places', getDocs(collection(anon, 'tournaments', 'T', 'entries')));
  await ko('visiteur sans compte : ne modifie pas un score', updateDoc(doc(anon, 'tournaments', 'T', 'matches', 'm1'), { homeScore: 5 }));
  await ko('visiteur sans compte : ne modifie pas le tournoi', updateDoc(doc(anon, 'tournaments', 'T'), { name: 'Piraté' }));
  await ko('vainqueur qui n\'a pas joué le match', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { winnerId: 'autre' }));
  await ok('l\'arbitre siffle la fin (vainqueur aux tirs au but)', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { status: 'termine', endedAt: serverTimestamp(), winnerId: 'dixinn', penalties: true }));
  await ko('bob (coach) ne corrige pas le score', updateDoc(doc(B, 'tournaments', 'T', 'matches', 'm1'), { homeScore: 5 }));
  await ok('alice retire l\'arbitre', updateDoc(doc(A, 'tournaments', 'T'), { refereeIds: [] }));
  await ko('dave n\'est plus arbitre', updateDoc(doc(D, 'tournaments', 'T', 'matches', 'm1'), { status: 'en_direct' }));
  await ok('le coach relie la discussion de l\'équipe après la date limite', updateDoc(doc(B, 'tournaments', 'T', 'teams', 'kaloum'), { groupId: 'g_kaloum' }));
  await ko('un joueur ne relie pas la discussion', updateDoc(doc(E, 'tournaments', 'T', 'teams', 'kaloum'), { groupId: 'pirate' }));
  await ok('alice ouvre le tournoi aux co-organisateurs', updateDoc(doc(A, 'tournaments', 'T'), { organizerIds: ['alice', 'eve'] }));
  await ko('eve (co-organisatrice) ne retire pas alice', updateDoc(doc(E, 'tournaments', 'T'), { organizerIds: ['eve'] }));
}

// ── Appel de groupe ──
{
  await env.withSecurityRulesDisabled(async (x) => { const f = x.firestore();
    await setDoc(doc(f, 'groups', 'gcall'), { name: 'Famille', memberIds: ['alice', 'bob'], adminIds: ['alice'], ownerId: 'alice', direct: false }); });
  const M = ['alice', 'bob'];
  const start = (uid, mem, extra = {}) => ({ groupId: 'gcall', groupName: 'Famille', startedBy: uid, startedByName: uid, video: false, status: 'active',
    session: 's1', participants: [uid], names: { [uid]: uid }, memberIds: mem, activeFor: mem, startedAt: serverTimestamp(), ...extra });
  await ko('non-membre ne lance pas d\'appel', setDoc(doc(C, 'groupCalls', 'gcall'), start('charlie', M)));
  await ko('appel avec une fausse liste de membres', setDoc(doc(A, 'groupCalls', 'gcall'), start('alice', ['alice'])));
  await ok('alice lance un appel de groupe', setDoc(doc(A, 'groupCalls', 'gcall'), start('alice', M)));
  await ok('bob voit les appels qui le concernent', getDocs(query(collection(B, 'groupCalls'), where('activeFor', 'array-contains', 'bob'))));
  await ko('bob relance par-dessus un appel en cours', setDoc(doc(B, 'groupCalls', 'gcall'), start('bob', M)));
  await ok('bob rejoint', updateDoc(doc(B, 'groupCalls', 'gcall'), { participants: arrayUnion('bob'), 'names.bob': 'Bob' }));
  await ko('bob ajoute quelqu\'un de force', updateDoc(doc(B, 'groupCalls', 'gcall'), { participants: arrayUnion('zoe') }));
  await ko('bob retire alice', updateDoc(doc(B, 'groupCalls', 'gcall'), { participants: arrayRemove('alice') }));
  const offer = { type: 'offer', sdp: 'v=0' };
  await ok('bob envoie son offre à alice', setDoc(doc(B, 'groupCalls', 'gcall', 'links', 'bob_alice_s1'), { from: 'bob', to: 'alice', session: 's1', offer, answer: null, at: serverTimestamp() }));
  await ko('offre vers quelqu\'un hors de l\'appel', setDoc(doc(B, 'groupCalls', 'gcall', 'links', 'bob_zoe_s1'), { from: 'bob', to: 'zoe', session: 's1', offer, answer: null, at: serverTimestamp() }));
  await ok('alice voit les offres qui lui sont adressées', getDocs(query(collection(A, 'groupCalls', 'gcall', 'links'), where('to', '==', 'alice'))));
  await ko('charlie lit la liaison bob–alice', getDoc(doc(C, 'groupCalls', 'gcall', 'links', 'bob_alice_s1')));
  await ko('bob se répond à lui-même', updateDoc(doc(B, 'groupCalls', 'gcall', 'links', 'bob_alice_s1'), { answer: { type: 'answer', sdp: 'v=0' } }));
  await ok('alice répond', updateDoc(doc(A, 'groupCalls', 'gcall', 'links', 'bob_alice_s1'), { answer: { type: 'answer', sdp: 'v=0' } }));
  await ko('alice termine alors que bob est là', updateDoc(doc(A, 'groupCalls', 'gcall'), { participants: [], status: 'ended', activeFor: [], endedAt: serverTimestamp() }));
  await ok('alice quitte', updateDoc(doc(A, 'groupCalls', 'gcall'), { participants: arrayRemove('alice') }));
  await ok('bob, dernier, termine l\'appel', updateDoc(doc(B, 'groupCalls', 'gcall'), { participants: [], status: 'ended', activeFor: [], endedAt: serverTimestamp() }));
  await ok('bob lance un nouvel appel ensuite', setDoc(doc(B, 'groupCalls', 'gcall'), start('bob', M, { session: 's2', video: true })));
}

await ko('un membre n\'écrit pas le relais TURN', setDoc(doc(A, 'config', 'turn'), { iceServers: [] }));
await ok('un membre lit le relais TURN', getDoc(doc(A, 'config', 'turn')));
await ko('un visiteur ne lit pas le relais TURN', getDoc(doc(anon, 'config', 'turn')));
await ok('un membre lit l\'adresse du serveur des notifications', getDoc(doc(A, 'config', 'push')));
await ko('un membre ne change pas l\'adresse du serveur des notifications', setDoc(doc(A, 'config', 'push'), { url: 'https://pirate.example' }));
await ko('un visiteur ne lit pas l\'adresse du serveur', getDoc(doc(anon, 'config', 'push')));
await ko('un membre ne remet pas à zéro le compteur d\'un autre', updateDoc(doc(A, 'users', 'dina'), { unreadCount: 0 }));
await ok('chacun remet son compteur à zéro', updateDoc(doc(db('dina'), 'users', 'dina'), { unreadCount: 0 }));

// ── Audit de sécurité (1.52.1) ──
await ko('J\'aime avec un faux destinataire de notification', setDoc(doc(C, 'posts', 'p1', 'likes', 'charlie'), { userId: 'charlie', postOwnerId: 'bob', createdAt: serverTimestamp() }));
await ok('J\'aime avec le vrai auteur', setDoc(doc(C, 'posts', 'p1', 'likes', 'charlie'), { userId: 'charlie', postOwnerId: 'alice', createdAt: serverTimestamp() }));
await ko('profil : champ inventé refusé', updateDoc(doc(C, 'users', 'charlie'), { certifie: true }));
await ko('profil : nom de plus de 60 caractères', updateDoc(doc(C, 'users', 'charlie'), { displayName: 'x'.repeat(61) }));
await ko('profil : nombre de publications gonflé', updateDoc(doc(C, 'users', 'charlie'), { postsCount: 500 }));
await ok('profil : bio et nom modifiés', updateDoc(doc(C, 'users', 'charlie'), { displayName: 'Charlie C.', bio: 'Salut', nameKeys: ['bob'] }));
await ok('profil : e-mail retiré (site)', updateDoc(doc(C, 'users', 'charlie'), { email: deleteField() }));
await ko('profil : e-mail ajouté', updateDoc(doc(C, 'users', 'charlie'), { email: 'x@y.fr' }));
await ko('inscription : compteur de notifications pré-rempli', setDoc(doc(db('eve'), 'users', 'eve'), { uid: 'eve', username: 'eve', displayName: 'Eve', postsCount: 0, unreadCount: 99 }));
await ok('inscription : profil normal', setDoc(doc(db('eve'), 'users', 'eve'), { uid: 'eve', username: 'eve', displayName: 'Eve', bio: '', avatarUrl: '', coverUrl: '', postsCount: 0, nameKeys: ['eve'], createdAt: serverTimestamp() }));
{
  const st = (link) => ({ userId: 'alice', name: 'Alice', kind: 'text', text: 'x', color: 1, createdAt: serverTimestamp(),
    expiresAt: Timestamp.fromMillis(Date.now() + 3600e3),
    music: { source: 'deezer', id: '1', title: 'T', artist: 'A', url: 'https://cdns-preview.dzcdn.net/x.mp3', link, cover: '', license: '' } });
  await ko('story : lien musique qui ouvre une autre appli (intent:)', setDoc(doc(A, 'stories', 'sx1'), st('intent://scan/#Intent;scheme=zxing;end')));
  await ok('story : lien musique web', setDoc(doc(A, 'stories', 'sx2'), st('https://www.deezer.com/track/1')));
}
await env.withSecurityRulesDisabled(async (c) => {
  const f = c.firestore();
  await setDoc(doc(f, 'groups', 'gb'), { name: 'Sec', ownerId: 'bob', adminIds: ['bob'], memberIds: ['bob'], memberNames: { bob: 'Bob' }, onlyAdminsPost: false });
  await setDoc(doc(f, 'users', 'charlie', 'blocked', 'bob'), { name: 'Bob' });
});
await ko('ajout forcé d\'une personne qui vous a bloqué', updateDoc(doc(B, 'groups', 'gb'), { memberIds: arrayUnion('charlie') }));
await ko('plus de 5 ajouts d\'un coup', updateDoc(doc(B, 'groups', 'gb'), { memberIds: arrayUnion('u1', 'u2', 'u3', 'u4', 'u5', 'u6') }));
await ok('ajout d\'une personne qui ne vous a pas bloqué', updateDoc(doc(B, 'groups', 'gb'), { memberIds: arrayUnion('alice') }));
await ko('faux message système sans changement de membres', setDoc(...sysMsg(B, 'gb', 'bob', 'Alice vous a nommé admin')));
await ko('vidéo hébergée sur un site inconnu', setDoc(doc(collection(B, 'groups', 'gb', 'messages')), { senderId: 'bob', senderName: 'Bob', text: '', system: false, deleted: false, type: 'video', mediaUrl: 'https://pirate.example/v.mp4', mediaPath: 'groups/gb/bob/v.mp4', createdAt: serverTimestamp() }));
await ok('vidéo hébergée dans Firebase Storage', setDoc(doc(collection(B, 'groups', 'gb', 'messages')), { senderId: 'bob', senderName: 'Bob', text: '', system: false, deleted: false, type: 'video', mediaUrl: 'https://firebasestorage.googleapis.com/v0/b/x/o/v.mp4', mediaPath: 'groups/gb/bob/v.mp4', createdAt: serverTimestamp() }));

await env.cleanup();
console.log(fails ? `\n${fails} ÉCHEC(S)` : '\nTOUS LES TESTS PASSENT');
process.exit(fails ? 1 : 0);
