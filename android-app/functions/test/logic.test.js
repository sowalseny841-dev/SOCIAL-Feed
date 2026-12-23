'use strict';
// Tests dans les émulateurs Firestore et Storage (variables définies par `firebase emulators:exec`).
const test = require('node:test');
const assert = require('node:assert/strict');
const { initializeApp } = require('firebase-admin/app');
const { getFirestore, FieldValue } = require('firebase-admin/firestore');
const { getStorage } = require('firebase-admin/storage');
const {
  buildGroupNotification, sendGroupNotification, deleteUserData, cleanupDeletedPost,
  buildActivityNotification, sendActivityNotification,
  cleanupMessageMedia, cleanupDeletedGroup, syncAvatar,
  buildCallNotification, sendCallNotification, recordCallEnd, callSummary, iceServers,
  previewText,
} = require('../src/logic');

initializeApp({ projectId: 'socialfeed-functions-test', storageBucket: 'socialfeed-functions-test.appspot.com' });
const db = getFirestore();
const bucket = getStorage().bucket();
const put = (path) => bucket.file(path).save(Buffer.from('x'), { contentType: 'image/jpeg' });
const fileExists = async (path) => (await bucket.file(path).exists())[0];

async function reset() {
  for (const c of await db.listCollections()) await db.recursiveDelete(c);
}

async function seed() {
  await reset();
  for (const [u, n] of [['alice', 'Alice'], ['bob', 'Bob'], ['charlie', 'Charlie'], ['dina', 'Dina']]) {
    await db.doc(`users/${u}`).set({ username: u, displayName: n });
    await db.doc(`users/${u}/devices/tok-${u}`).set({ token: `tok-${u}`, platform: 'android' });
  }
  await db.doc('groups/g1').set({
    name: 'Foot', emoji: '⚽', inviteCode: 'ABCD2345', ownerId: 'alice',
    adminIds: ['alice'], memberIds: ['alice', 'bob', 'charlie', 'dina'],
    memberNames: { alice: 'Alice', bob: 'Bob', charlie: 'Charlie', dina: 'Dina' },
    mutedBy: ['dina'], unread: { alice: 0, bob: 0, charlie: 0, dina: 0 },
  });
  await db.doc('invites/ABCD2345').set({ groupId: 'g1' });
  // charlie a bloqué bob
  await db.doc('users/charlie/blocked/bob').set({ name: 'Bob' });
}

/** Faux FCM : enregistre les envois ; le token "tok-alice" est déclaré invalide. */
function fakeMessaging(invalid = []) {
  const calls = [];
  return {
    calls,
    async sendEachForMulticast(msg) {
      calls.push(msg);
      const responses = msg.tokens.map((t) => invalid.includes(t)
        ? { success: false, error: { code: 'messaging/registration-token-not-registered' } }
        : { success: true });
      return { successCount: responses.filter((r) => r.success).length, responses };
    },
  };
}

test('notification : expéditeur, groupe en sourdine et utilisateur bloquant exclus', async () => {
  await seed();
  const n = await buildGroupNotification(db, 'g1', 'm1', { senderId: 'bob', senderName: 'Bob', text: 'Match à 10h', system: false });
  assert.deepEqual(n.targets.map((t) => t.uid).sort(), ['alice']); // bob=expéditeur, charlie a bloqué bob, dina en sourdine
  assert.equal(n.data.type, 'group_message');
  assert.equal(n.data.groupId, 'g1');
  assert.equal(n.data.groupName, 'Foot');
  assert.equal(n.data.senderName, 'Bob');
  assert.equal(n.data.text, 'Match à 10h');
  for (const v of Object.values(n.data)) assert.equal(typeof v, 'string'); // FCM exige des chaînes
});

test('notification : rien pour les messages système ou supprimés', async () => {
  await seed();
  assert.equal(await buildGroupNotification(db, 'g1', 'm', { senderId: 'bob', text: 'x', system: true }), null);
  assert.equal(await buildGroupNotification(db, 'g1', 'm', { senderId: 'bob', text: '', deleted: true }), null);
  assert.equal(await buildGroupNotification(db, 'inexistant', 'm', { senderId: 'bob', text: 'x' }), null);
});

test('notification : texte long tronqué', async () => {
  await seed();
  const n = await buildGroupNotification(db, 'g1', 'm', { senderId: 'charlie', senderName: 'Charlie', text: 'x'.repeat(500) });
  assert.ok(n.data.text.length <= 181);
  assert.deepEqual(n.targets.map((t) => t.uid).sort(), ['alice', 'bob']);
});

test('envoi : priorité haute, regroupement par groupe, tokens invalides supprimés', async () => {
  await seed();
  const fcm = fakeMessaging(['tok-alice']);
  const res = await sendGroupNotification(db, fcm, 'g1', 'm1', { senderId: 'charlie', senderName: 'Charlie', text: 'Salut' });
  assert.equal(fcm.calls.length, 1);
  assert.deepEqual(fcm.calls[0].tokens.sort(), ['tok-alice', 'tok-bob']);
  assert.equal(fcm.calls[0].android.priority, 'high');
  assert.equal(fcm.calls[0].android.collapseKey, 'g1');
  assert.deepEqual(res, { sent: 1, pruned: 1 });
  assert.equal((await db.doc('users/alice/devices/tok-alice').get()).exists, false);
  assert.equal((await db.doc('users/bob/devices/tok-bob').get()).exists, true);
});

test('suppression de compte : groupes, messages, posts, commentaires, likes, profil', async () => {
  await seed();
  // alice (créatrice, seule admin) a un post commenté par bob, a commenté et liké le post de bob
  await db.doc('posts/pa').set({ userId: 'alice', content: 'post alice', likesCount: 0, commentsCount: 1 });
  await db.doc('posts/pa/comments/c1').set({ userId: 'bob', content: 'cool' });
  await db.doc('posts/pb').set({ userId: 'bob', content: 'post bob', likesCount: 1, commentsCount: 1 });
  await db.doc('posts/pb/comments/c2').set({ userId: 'alice', content: 'bravo' });
  await db.doc('userLikes/alice/likedPosts/pb').set({ timestamp: new Date() });
  await db.doc('posts/pb/likes/alice').set({ userId: 'alice', postOwnerId: 'bob', displayName: 'Alice' });
  await db.doc('posts/pc').set({ userId: 'bob', content: 'autre', likesCount: 0 });
  await db.doc('posts/pc/likes/alice').set({ userId: 'alice', postOwnerId: 'bob' }); // like sans entrée userLikes
  await db.doc('groups/g1/messages/m1').set({ senderId: 'alice', senderName: 'Alice', text: 'secret', system: false, deleted: false });
  await db.doc('groups/g1/messages/m2').set({ senderId: 'bob', senderName: 'Bob', text: 'ok', system: false, deleted: false });
  // groupe où alice est seule
  await db.doc('groups/solo').set({ name: 'Solo', inviteCode: 'SOLO2345', ownerId: 'alice', adminIds: ['alice'], memberIds: ['alice'] });
  await db.doc('groups/solo/messages/s1').set({ senderId: 'alice', text: 'note', system: false });
  await db.doc('invites/SOLO2345').set({ groupId: 'solo' });

  const report = await deleteUserData(db, 'alice');

  const g1 = (await db.doc('groups/g1').get()).data();
  assert.ok(!g1.memberIds.includes('alice'));
  assert.deepEqual(g1.adminIds, ['bob'], 'un nouvel admin est désigné');
  assert.equal(g1.ownerId, 'bob', 'le rôle de créateur est transmis');
  assert.equal(g1.memberNames.alice, undefined);
  const m1 = (await db.doc('groups/g1/messages/m1').get()).data();
  assert.deepEqual([m1.deleted, m1.text, m1.senderName, m1.senderId], [true, '', 'Compte supprimé', '']);
  assert.equal((await db.doc('groups/g1/messages/m2').get()).get('text'), 'ok', 'les messages des autres restent');

  assert.equal((await db.doc('groups/solo').get()).exists, false, 'groupe vide supprimé');
  assert.equal((await db.doc('groups/solo/messages/s1').get()).exists, false);
  assert.equal((await db.doc('invites/SOLO2345').get()).exists, false);

  assert.equal((await db.doc('posts/pa').get()).exists, false, 'posts supprimés');
  assert.equal((await db.doc('posts/pa/comments/c1').get()).exists, false);
  const pb = (await db.doc('posts/pb').get()).data();
  assert.equal(pb.likesCount, 0, 'like retiré');
  assert.equal(pb.commentsCount, 0, 'commentaire retiré');
  assert.equal((await db.doc('posts/pb/comments/c2').get()).exists, false);
  assert.equal((await db.doc('posts/pb/likes/alice').get()).exists, false, 'document J\'aime supprimé');
  assert.equal((await db.doc('posts/pc/likes/alice').get()).exists, false, 'J\'aime orphelin supprimé');

  assert.equal((await db.doc('users/alice').get()).exists, false, 'profil supprimé');
  assert.equal((await db.doc('users/alice/devices/tok-alice').get()).exists, false, 'appareils supprimés');
  assert.equal((await db.collection('userLikes/alice/likedPosts').get()).size, 0);
  assert.deepEqual(report, { groupsLeft: 1, groupsDeleted: 1, messagesAnonymized: 1, postsDeleted: 1, commentsDeleted: 1, likesRemoved: 1, followsRemoved: 0, followersRemoved: 0 });
});

test('suppression de compte : idempotente (rien à faire la 2e fois)', async () => {
  const report = await deleteUserData(db, 'alice');
  assert.deepEqual(report, { groupsLeft: 0, groupsDeleted: 0, messagesAnonymized: 0, postsDeleted: 0, commentsDeleted: 0, likesRemoved: 0, followsRemoved: 0, followersRemoved: 0 });
});

test('publication supprimée : commentaires et J\'aime effacés', async () => {
  await reset();
  await db.doc('posts/p1').set({ userId: 'bob', content: 'x' });
  await db.doc('posts/p1/comments/c1').set({ userId: 'alice', content: 'y' });
  await db.doc('posts/p1/likes/alice').set({ userId: 'alice' });
  await db.doc('posts/p2/comments/c9').set({ userId: 'alice', content: 'autre post' });
  await db.doc('posts/p1').delete();
  await cleanupDeletedPost(db, 'p1');
  assert.equal((await db.collection('posts/p1/comments').get()).size, 0);
  assert.equal((await db.collection('posts/p1/likes').get()).size, 0);
  assert.equal((await db.doc('posts/p2/comments/c9').get()).exists, true, 'les autres publications ne sont pas touchées');
});

test('aperçu : photo et message vocal', () => {
  assert.equal(previewText({ type: 'image', text: '' }), '📷 Photo');
  assert.equal(previewText({ type: 'image', text: 'Le gâteau' }), '📷 Le gâteau');
  assert.equal(previewText({ type: 'audio', text: '' }), '🎤 Message vocal');
  assert.equal(previewText({ text: 'Salut' }), 'Salut');
  assert.equal(previewText({ type: 'video', text: '' }), '🎬 Vidéo');
  assert.equal(previewText({ type: 'video', text: 'Le but !' }), '🎬 Le but !');
  assert.equal(previewText({ type: 'file', fileName: 'facture.pdf' }), '📄 facture.pdf');
});

test('notification d\'une photo', async () => {
  await seed();
  const n = await buildGroupNotification(db, 'g1', 'm1', { senderId: 'alice', senderName: 'Alice', type: 'image', text: '', system: false, deleted: false });
  assert.equal(n.data.text, '📷 Photo');
});

test('stockage : message supprimé, publication supprimée, groupe supprimé', async () => {
  await reset();
  await put('groups/g1/alice/m1.jpg'); await put('groups/g1/alice/m2.m4a'); await put('groups/g2/bob/x.jpg');
  // message supprimé pour tout le monde
  const before = { type: 'image', mediaPath: 'groups/g1/alice/m1.jpg', deleted: false };
  assert.equal(await cleanupMessageMedia(bucket, before, { ...before, deleted: true, mediaPath: '' }), true);
  assert.equal(await fileExists('groups/g1/alice/m1.jpg'), false);
  // autre modification (aucun effacement)
  assert.equal(await cleanupMessageMedia(bucket, { mediaPath: 'groups/g1/alice/m2.m4a' }, { mediaPath: 'groups/g1/alice/m2.m4a', deleted: false }), false);
  assert.equal(await fileExists('groups/g1/alice/m2.m4a'), true);
  // groupe supprimé : seulement ses fichiers
  await cleanupDeletedGroup(bucket, 'g1');
  assert.equal(await fileExists('groups/g1/alice/m2.m4a'), false);
  assert.equal(await fileExists('groups/g2/bob/x.jpg'), true);
  // publication supprimée
  await put('posts/bob/p9.jpg');
  await cleanupDeletedPost(db, 'p9', { imagePath: 'posts/bob/p9.jpg' }, bucket);
  assert.equal(await fileExists('posts/bob/p9.jpg'), false);
});

test('suppression de compte : photos et vocaux effacés', async () => {
  await seed();
  await put('groups/g1/bob/v1.m4a'); await put('posts/bob/p1.jpg'); await put('posts/alice/a1.jpg');
  await db.doc('groups/g1/messages/v1').set({ senderId: 'bob', senderName: 'Bob', type: 'audio', text: '', mediaUrl: 'https://x', mediaPath: 'groups/g1/bob/v1.m4a', system: false, deleted: false });
  await deleteUserData(db, 'bob', bucket);
  const m = (await db.doc('groups/g1/messages/v1').get()).data();
  assert.equal(m.mediaUrl, ''); assert.equal(m.mediaPath, ''); assert.equal(m.deleted, true);
  assert.equal(await fileExists('groups/g1/bob/v1.m4a'), false);
  assert.equal(await fileExists('posts/bob/p1.jpg'), false);
  assert.equal(await fileExists('posts/alice/a1.jpg'), true, 'les fichiers des autres restent');
});

test('activité : J\'aime, commentaire (ancien format), abonné', async () => {
  await seed();
  await db.doc('posts/p1').set({ userId: 'alice', content: 'Coucou' });
  const like = await buildActivityNotification(db, { kind: 'like', recipientId: 'alice', actorId: 'bob', actorName: 'Bob', postId: 'p1' });
  assert.deepEqual(like.targets.map((t) => t.token), ['tok-alice']);
  assert.equal(like.data.type, 'activity'); assert.equal(like.data.kind, 'like'); assert.equal(like.data.actorName, 'Bob');
  // commentaire sans postOwnerId : l'auteur est retrouvé via la publication
  const com = await buildActivityNotification(db, { kind: 'comment', actorId: 'bob', actorName: 'Bob', postId: 'p1', text: 'Bravo' });
  assert.equal(com.targets[0].uid, 'alice'); assert.equal(com.data.text, 'Bravo');
  const fol = await buildActivityNotification(db, { kind: 'follow', recipientId: 'alice', actorId: 'charlie', actorName: 'Charlie' });
  assert.equal(fol.data.kind, 'follow'); assert.equal(fol.data.postId, '');
});

test('activité : rien pour soi-même, si coupé, si bloqué', async () => {
  await seed();
  assert.equal(await buildActivityNotification(db, { kind: 'like', recipientId: 'alice', actorId: 'alice', postId: 'p1' }), null);
  // charlie a bloqué bob
  assert.equal(await buildActivityNotification(db, { kind: 'follow', recipientId: 'charlie', actorId: 'bob' }), null);
  await db.doc('users/alice').update({ notifyActivity: false });
  assert.equal(await buildActivityNotification(db, { kind: 'like', recipientId: 'alice', actorId: 'bob', postId: 'p1' }), null);
  const fake = fakeMessaging();
  const r = await sendActivityNotification(db, fake, { kind: 'follow', recipientId: 'dina', actorId: 'bob', actorName: 'Bob' });
  assert.equal(r.sent, 1);
  assert.equal(fake.calls[0].android.collapseKey, 'follow-bob');
});

test('suppression de compte : abonnements retirés chez les autres', async () => {
  await seed();
  await db.doc('users/alice/following/bob').set({ userId: 'bob' });
  await db.doc('users/bob/followers/alice').set({ userId: 'alice' });
  await db.doc('users/bob/following/alice').set({ userId: 'alice' });
  await db.doc('users/alice/followers/bob').set({ userId: 'bob' });
  await db.doc('users/bob/following/charlie').set({ userId: 'charlie' });
  await deleteUserData(db, 'alice');
  assert.equal((await db.doc('users/bob/followers/alice').get()).exists, false);
  assert.equal((await db.doc('users/bob/following/alice').get()).exists, false);
  assert.equal((await db.doc('users/bob/following/charlie').get()).exists, true);
});

test('photo de profil : recopiée sur publications et commentaires, ancienne effacée', async () => {
  await seed();
  await db.doc('posts/pa').set({ userId: 'alice', content: 'a', userAvatarUrl: 'old' });
  await db.doc('posts/pb').set({ userId: 'bob', content: 'b', userAvatarUrl: 'bob-url' });
  await db.doc('posts/pb/comments/c1').set({ userId: 'alice', content: 'top', userAvatarUrl: 'old' });
  await put('avatars/alice/1.jpg');
  await put('avatars/alice/2.jpg');
  const r = await syncAvatar(db, bucket, 'alice',
    { avatarUrl: 'old', avatarPath: 'avatars/alice/1.jpg' },
    { avatarUrl: 'new', avatarPath: 'avatars/alice/2.jpg' });
  assert.deepEqual(r, { posts: 1, comments: 1 });
  assert.equal((await db.doc('posts/pa').get()).get('userAvatarUrl'), 'new');
  assert.equal((await db.doc('posts/pb/comments/c1').get()).get('userAvatarUrl'), 'new');
  assert.equal((await db.doc('posts/pb').get()).get('userAvatarUrl'), 'bob-url');
  assert.equal(await fileExists('avatars/alice/1.jpg'), false);
  assert.equal(await fileExists('avatars/alice/2.jpg'), true);
  // photo retirée
  await syncAvatar(db, bucket, 'alice', { avatarUrl: 'new', avatarPath: 'avatars/alice/2.jpg' }, { avatarUrl: '', avatarPath: '' });
  assert.equal((await db.doc('posts/pa').get()).get('userAvatarUrl'), '');
  assert.equal(await fileExists('avatars/alice/2.jpg'), false);
  // rien ne change si la photo est la même ; un chemin étranger n'est jamais effacé
  await put('avatars/bob/x.jpg');
  assert.deepEqual(await syncAvatar(db, bucket, 'alice', { avatarUrl: 'a' }, { avatarUrl: 'a' }), { posts: 0, comments: 0 });
  await syncAvatar(db, bucket, 'alice', { avatarUrl: 'a', avatarPath: 'avatars/bob/x.jpg' }, { avatarUrl: 'b' });
  assert.equal(await fileExists('avatars/bob/x.jpg'), true);
});

test('conversation privée : notification au nom de la personne', async () => {
  await seed();
  await db.doc('groups/dm_alice_bob').set({ direct: true, name: '', memberIds: ['alice', 'bob'], adminIds: [], memberNames: {} });
  const n = await buildGroupNotification(db, 'dm_alice_bob', 'm1', { senderId: 'bob', senderName: 'Bob', text: 'Salut', system: false, deleted: false });
  assert.equal(n.data.direct, 'true'); assert.equal(n.data.groupName, 'Bob');
  assert.deepEqual(n.targets.map((t) => t.uid), ['alice']);
});

test('appel entrant : sonnerie chez la personne appelée, sauf si bloqué', async () => {
  await seed();
  const call = { callerId: 'bob', calleeId: 'alice', callerName: 'Bob', groupId: 'dm_alice_bob', video: true, status: 'ringing' };
  const n = await buildCallNotification(db, 'c1', call);
  assert.equal(n.data.type, 'call'); assert.equal(n.data.video, 'true'); assert.equal(n.data.callerName, 'Bob');
  assert.deepEqual(n.targets.map((t) => t.token), ['tok-alice']);
  // charlie a bloqué bob
  assert.equal(await buildCallNotification(db, 'c2', { ...call, calleeId: 'charlie' }), null);
  assert.equal(await buildCallNotification(db, 'c3', { ...call, status: 'ended' }), null);
  const fake = fakeMessaging();
  await sendCallNotification(db, fake, 'c1', call);
  assert.equal(fake.calls[0].android.ttl, 45000);
  assert.equal(fake.calls[0].android.priority, 'high');
});

test('fin d\'appel : historique dans la conversation', async () => {
  await seed();
  await db.doc('groups/dm_alice_bob').set({ direct: true, memberIds: ['alice', 'bob'], unread: { alice: 0, bob: 0 } });
  const t0 = new Date('2026-12-23T10:00:00Z');
  const base = { callerId: 'bob', calleeId: 'alice', groupId: 'dm_alice_bob', video: false };
  const text = await recordCallEnd(db, 'c1', { ...base, status: 'accepted' },
    { ...base, status: 'ended', answeredAt: t0, endedAt: new Date(t0.getTime() + 151000) });
  assert.equal(text, '📞 Appel vocal · 2:31');
  const m = await db.doc('groups/dm_alice_bob/messages/call_c1').get();
  assert.equal(m.get('system'), true); assert.equal(m.get('text'), '📞 Appel vocal · 2:31');
  assert.equal((await db.doc('groups/dm_alice_bob').get()).get('lastMessage.text'), '📞 Appel vocal · 2:31');
  await recordCallEnd(db, 'c2', { ...base, status: 'ringing' }, { ...base, video: true, status: 'missed' });
  const g = (await db.doc('groups/dm_alice_bob').get()).data();
  assert.equal(g.lastMessage.text, '📞 Appel vidéo manqué'); assert.equal(g.unread.alice, 1);
  // pas de doublon pour un appel déjà terminé
  assert.equal(await recordCallEnd(db, 'c2', { ...base, status: 'missed' }, { ...base, status: 'ended' }), null);
  assert.equal(callSummary({ ...base, status: 'declined' }), '📞 Appel vocal refusé');
  assert.equal(callSummary({ ...base, status: 'ended' }), '📞 Appel vocal annulé');
});

test('serveurs ICE : STUN par défaut, TURN Cloudflare si configuré', async () => {
  const def = await iceServers({}, async () => { throw new Error('ne doit pas être appelé'); });
  assert.equal(def.turn, false); assert.ok(def.iceServers[0].urls[0].startsWith('stun:'));
  let seen;
  const ok = await iceServers({ TURN_KEY_ID: 'k1', TURN_API_TOKEN: 'secret' }, async (url, init) => {
    seen = { url, init };
    return { ok: true, json: async () => ({ iceServers: [{ urls: ['turn:turn.cloudflare.com:3478?transport=udp'], username: 'u', credential: 'c' }] }) };
  });
  assert.equal(ok.turn, true); assert.equal(ok.iceServers.at(-1).username, 'u');
  assert.ok(seen.url.includes('/turn/keys/k1/')); assert.equal(seen.init.headers.Authorization, 'Bearer secret');
  const failed = await iceServers({ TURN_KEY_ID: 'k1', TURN_API_TOKEN: 'x' }, async () => ({ ok: false, status: 401 }));
  assert.equal(failed.turn, false);
});

test('suppression de compte : conversations privées et appels effacés', async () => {
  await seed();
  await db.doc('groups/dm_alice_bob').set({ direct: true, memberIds: ['alice', 'bob'], adminIds: [] });
  await db.doc('groups/dm_alice_bob/messages/m1').set({ senderId: 'bob', text: 'x' });
  await put('groups/dm_alice_bob/bob/v.m4a');
  await db.doc('calls/c1').set({ callerId: 'alice', calleeId: 'bob', status: 'ended' });
  await db.doc('calls/c2').set({ callerId: 'bob', calleeId: 'alice', status: 'missed' });
  await db.doc('calls/c3').set({ callerId: 'bob', calleeId: 'charlie', status: 'missed' });
  await deleteUserData(db, 'alice', bucket);
  assert.equal((await db.doc('groups/dm_alice_bob').get()).exists, false);
  assert.equal((await db.doc('groups/dm_alice_bob/messages/m1').get()).exists, false);
  assert.equal(await fileExists('groups/dm_alice_bob/bob/v.m4a'), false);
  assert.equal((await db.doc('calls/c1').get()).exists, false);
  assert.equal((await db.doc('calls/c2').get()).exists, false);
  assert.equal((await db.doc('calls/c3').get()).exists, true);
});

test.after(() => FieldValue && reset());
