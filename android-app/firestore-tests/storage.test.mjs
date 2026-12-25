// Tests des règles Firebase Storage (photos et messages vocaux) + règles Firestore des messages avec média
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import { doc, collection, setDoc, updateDoc, writeBatch, serverTimestamp, Timestamp } from 'firebase/firestore';
import { readFileSync } from 'node:fs';

const env = await initializeTestEnvironment({
  projectId: 'socialfeed-rules-test',
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8080 },
  storage: { rules: readFileSync(process.argv[3], 'utf8'), host: '127.0.0.1', port: 9199 },
});

let fails = 0;
async function t(name, p, expectOk) {
  try { await (expectOk ? assertSucceeds(p) : assertFails(p)); console.log('PASS', name); }
  catch (e) { fails++; console.log('FAIL', name, '-', String(e.message).split('\n')[0]); }
}
const ok = (n, p) => t(n, p, true);
const ko = (n, p) => t(n, p, false);

await env.clearFirestore();
await env.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore(), s = ctx.storage();
  await setDoc(doc(f, 'groups', 'g1'), {
    name: 'Famille', ownerId: 'alice', adminIds: ['alice'], memberIds: ['alice', 'bob'],
    memberNames: { alice: 'Alice', bob: 'Bob' }, onlyAdminsPost: false, unread: { alice: 0, bob: 0 },
  });
  await setDoc(doc(f, 'groups', 'g1', 'messages', 'old'), { senderId: 'bob', senderName: 'Bob', text: '', type: 'image', mediaUrl: 'https://x/y', mediaPath: 'groups/g1/bob/old.jpg', system: false, deleted: false });
  await s.ref('groups/g1/bob/old.jpg').put(new Uint8Array([1, 2, 3]), { contentType: 'image/jpeg' });
  await s.ref('posts/alice/p.jpg').put(new Uint8Array([1, 2, 3]), { contentType: 'image/jpeg' });
});

// Un seul client par personne (le SDK refuse d'être reconfiguré)
const cache = {};
const ctxOf = (uid) => (cache[uid || ''] ||= uid ? env.authenticatedContext(uid) : env.unauthenticatedContext());
const stores = {}, dbs = {};
const st = (uid) => (stores[uid || ''] ||= ctxOf(uid).storage());
const fs = (uid) => (dbs[uid] ||= ctxOf(uid).firestore());
const bytes = (n) => new Uint8Array(n);
const put = (s, path, type, n = 100) => s.ref(path).put(bytes(n), { contentType: type });

// ── Fichiers des groupes ──
await ok('membre : envoie une photo dans son dossier', put(st('alice'), 'groups/g1/alice/a.jpg', 'image/jpeg'));
await ok('membre : envoie un message vocal (m4a)', put(st('alice'), 'groups/g1/alice/v.m4a', 'audio/mp4'));
await ok('membre : message vocal du site (webm)', put(st('bob'), 'groups/g1/bob/v.webm', 'audio/webm'));
await ko('membre : pas dans le dossier d\'un autre', put(st('alice'), 'groups/g1/bob/x.jpg', 'image/jpeg'));
await ko('non-membre : envoi refusé', put(st('charlie'), 'groups/g1/charlie/x.jpg', 'image/jpeg'));
await ko('non connecté : envoi refusé', put(st(null), 'groups/g1/alice/y.jpg', 'image/jpeg'));
await ok('membre : envoie une vidéo (mp4)', put(st('alice'), 'groups/g1/alice/v.mp4', 'video/mp4'));
await ok('membre : envoie un PDF', put(st('alice'), 'groups/g1/alice/d.pdf', 'application/pdf'));
await ok('membre : envoie un document Word', put(st('alice'), 'groups/g1/alice/d.docx', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'));
await ko('archive zip refusée', put(st('alice'), 'groups/g1/alice/x.zip', 'application/zip'));
await ko('vidéo trop lourde (> 26 Mo)', put(st('alice'), 'groups/g1/alice/big.mp4', 'video/mp4', 27 * 1024 * 1024));
await ko('type interdit (exécutable)', put(st('alice'), 'groups/g1/alice/x.apk', 'application/vnd.android.package-archive'));
await ko('photo trop lourde (> 10 Mo)', put(st('alice'), 'groups/g1/alice/big.jpg', 'image/jpeg', 11 * 1024 * 1024));
await ok('membre : voit les photos du groupe', st('alice').ref('groups/g1/bob/old.jpg').getMetadata());
await ko('non-membre : ne voit pas les photos du groupe', st('charlie').ref('groups/g1/bob/old.jpg').getMetadata());
await ko('groupe inexistant : refusé', put(st('alice'), 'groups/nope/alice/a.jpg', 'image/jpeg'));
await ko('alice ne supprime pas le fichier de bob', st('alice').ref('groups/g1/bob/old.jpg').delete());
await ok('bob supprime son fichier', st('bob').ref('groups/g1/bob/old.jpg').delete());

// ── Photos des publications ──
await ok('publication : photo dans son dossier', put(st('bob'), 'posts/bob/p1.jpg', 'image/jpeg'));
await ko('publication : pas dans le dossier d\'alice', put(st('bob'), 'posts/alice/p2.jpg', 'image/jpeg'));
await ko('publication : pas de son', put(st('bob'), 'posts/bob/p3.m4a', 'audio/mp4'));
await ok('photo de profil : dans son dossier', put(st('bob'), 'avatars/bob/1.jpg', 'image/jpeg'));
await ko('photo de profil : pas dans le dossier d\'alice', put(st('bob'), 'avatars/alice/1.jpg', 'image/jpeg'));
await ko('photo de profil : 5 Mo maximum', put(st('bob'), 'avatars/bob/2.jpg', 'image/jpeg', 5 * 1024 * 1024 + 1));
await ko('photo de profil : image seulement', put(st('bob'), 'avatars/bob/3.m4a', 'audio/mp4'));
await ok('photo de profil : visible par un membre connecté', st('charlie').ref('avatars/bob/1.jpg').getMetadata());
await ko('photo de profil : alice ne supprime pas celle de bob', st('alice').ref('avatars/bob/1.jpg').delete());
await ok('photo de profil : bob supprime la sienne', st('bob').ref('avatars/bob/1.jpg').delete());
await ok('publication : visible par un membre connecté', st('charlie').ref('posts/alice/p.jpg').getMetadata());
await ko('publication : invisible sans compte', st(null).ref('posts/alice/p.jpg').getMetadata());

// ── Messages Firestore avec média ──
const msgDoc = (d, extra) => {
  const b = writeBatch(d);
  b.set(doc(collection(d, 'groups', 'g1', 'messages')), { senderId: 'alice', senderName: 'Alice', text: '', system: false, deleted: false, createdAt: serverTimestamp(), replyTo: null, ...extra });
  b.update(doc(d, 'groups', 'g1'), { lastMessage: { text: '📷 Photo', senderId: 'alice', senderName: 'Alice', system: false, at: Timestamp.now() }, updatedAt: serverTimestamp(), 'unread.alice': 0 });
  return b.commit();
};
const A = fs('alice');
await ok('message photo valide', msgDoc(A, { type: 'image', mediaUrl: 'https://firebasestorage.googleapis.com/x', mediaPath: 'groups/g1/alice/a.jpg' }));
await ok('message vocal valide (durée)', msgDoc(A, { type: 'audio', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/v.m4a', durationMs: 12000 }));
await ko('média pointant vers le dossier de bob', msgDoc(A, { type: 'image', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/bob/old.jpg' }));
await ko('média d\'un autre groupe', msgDoc(A, { type: 'image', mediaUrl: 'https://f/x', mediaPath: 'groups/g2/alice/a.jpg' }));
await ko('photo sans adresse', msgDoc(A, { type: 'image', mediaUrl: '', mediaPath: 'groups/g1/alice/a.jpg' }));
await ok('message vidéo avec miniature', msgDoc(A, { type: 'video', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/a.mp4', durationMs: 30000, thumb: 'data' }));
await ko('vidéo : miniature trop grosse', msgDoc(A, { type: 'video', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/a.mp4', thumb: 'x'.repeat(90000) }));
await ok('message document', msgDoc(A, { type: 'file', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/d.pdf', fileName: 'facture.pdf', fileSize: 120000, mime: 'application/pdf' }));
await ko('document sans nom', msgDoc(A, { type: 'file', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/d.pdf', fileName: '', fileSize: 120000, mime: 'application/pdf' }));
await ko('document trop lourd', msgDoc(A, { type: 'file', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/d.pdf', fileName: 'a.pdf', fileSize: 30000000, mime: 'application/pdf' }));
await ok('photo intégrée (sans Storage)', msgDoc(A, { type: 'image', mediaUrl: 'data:image/jpeg;base64,/9j/4AAQSkZJRg==' }));
await ok('vocal intégré 30 s', msgDoc(A, { type: 'audio', mediaUrl: 'data:audio/mp4;base64,AAAAGGZ0eXA=', durationMs: 30000 }));
await ko('vocal intégré trop long', msgDoc(A, { type: 'audio', mediaUrl: 'data:audio/mp4;base64,AAAA', durationMs: 90000 }));
await ko('photo intégrée trop lourde', msgDoc(A, { type: 'image', mediaUrl: 'data:image/jpeg;base64,' + 'A'.repeat(210000) }));
await ko('intégré : autre type (html)', msgDoc(A, { type: 'image', mediaUrl: 'data:text/html;base64,PHNjcmlwdD4=' }));
await ko('intégré : contenu non base64', msgDoc(A, { type: 'image', mediaUrl: 'data:image/jpeg;base64,<script>' }));
await ko('vidéo intégrée refusée', msgDoc(A, { type: 'video', mediaUrl: 'data:video/mp4;base64,AAAA' }));
await ko('type inconnu', msgDoc(A, { type: 'sticker', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/a.webp' }));
await ko('vocal de plus de 10 minutes', msgDoc(A, { type: 'audio', mediaUrl: 'https://f/x', mediaPath: 'groups/g1/alice/v.m4a', durationMs: 700000 }));

await ok('supprimer pour tout le monde efface aussi le média', updateDoc(doc(fs('bob'), 'groups', 'g1', 'messages', 'old'), { deleted: true, text: '', mediaUrl: '', mediaPath: '' }));
await env.withSecurityRulesDisabled(async (ctx) => {
  await setDoc(doc(ctx.firestore(), 'groups', 'g1', 'messages', 'old2'), { senderId: 'bob', senderName: 'Bob', text: '', type: 'image', mediaUrl: 'https://x/y', mediaPath: 'groups/g1/bob/o2.jpg', system: false, deleted: false });
});
await ko('suppression qui garde l\'adresse du média refusée', updateDoc(doc(fs('bob'), 'groups', 'g1', 'messages', 'old2'), { deleted: true, text: '' }));

// ── Publication avec photo ──
await ok('publication avec photo', setDoc(doc(fs('bob'), 'posts', 'pp1'), { userId: 'bob', content: '', imageUrl: 'https://f/x', imagePath: 'posts/bob/p1.jpg', likesCount: 0, commentsCount: 0 }));
await ko('publication avec la photo d\'alice', setDoc(doc(fs('bob'), 'posts', 'pp2'), { userId: 'bob', content: '', imageUrl: 'https://f/x', imagePath: 'posts/alice/p.jpg' }));

await env.cleanup();
console.log(fails ? `\n${fails} ÉCHEC(S)` : '\nTOUS LES TESTS STORAGE PASSENT');
process.exit(fails ? 1 : 0);
