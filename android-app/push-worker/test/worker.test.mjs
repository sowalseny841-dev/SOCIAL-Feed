/**
 * Tests du serveur des notifications, contre l'émulateur Firestore (aucune dépendance) :
 *   firebase emulators:exec --only firestore --project social-feed-60bab "node test/worker.test.mjs"
 * Google (clés, accès, FCM) est simulé ; Firestore est le vrai émulateur.
 */
import { generateKeyPairSync, createSign } from 'node:crypto';
import worker from '../src/index.js';

const PROJECT = 'social-feed-60bab';
const EMU = `http://${process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8080'}`;
const realFetch = globalThis.fetch;
let failures = 0;
const check = (ok, what) => { console.log(`${ok ? '✓' : '✗'} ${what}`); if (!ok) failures++; };

// ── Clés : celle de « Google » (jetons de connexion) et celle du compte de service ──
const google = generateKeyPairSync('rsa', { modulusLength: 2048 });
const jwk = { ...google.publicKey.export({ format: 'jwk' }), kid: 'test', alg: 'RS256', use: 'sig' };
const sa = generateKeyPairSync('rsa', { modulusLength: 2048 });
const SERVICE_ACCOUNT = JSON.stringify({
  client_email: 'push@test.iam.gserviceaccount.com',
  private_key: sa.privateKey.export({ type: 'pkcs8', format: 'pem' }),
});
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
function idToken(uid, { key = google.privateKey, aud = PROJECT, exp = 3600 } = {}) {
  const now = Math.floor(Date.now() / 1000);
  const head = b64({ alg: 'RS256', kid: 'test', typ: 'JWT' });
  const body = b64({ sub: uid, aud, iss: `https://securetoken.google.com/${aud}`, iat: now, exp: now + exp });
  const s = createSign('RSA-SHA256'); s.update(`${head}.${body}`);
  return `${head}.${body}.${s.sign(key).toString('base64url')}`;
}

// ── Google simulé ──
const pushes = [];
globalThis.fetch = async (input, init = {}) => {
  const url = String(input);
  if (url.includes('securetoken@system')) return new Response(JSON.stringify({ keys: [jwk] }));
  if (url.startsWith('https://oauth2.googleapis.com/token')) {
    const assertion = new URLSearchParams(init.body).get('assertion') || '';
    if (assertion.split('.').length !== 3) return new Response('{}', { status: 400 });
    return new Response(JSON.stringify({ access_token: 'owner', expires_in: 3600 }));
  }
  if (url.startsWith('https://firestore.googleapis.com/')) {
    return realFetch(url.replace('https://firestore.googleapis.com', EMU), {
      ...init, headers: { ...(init.headers || {}), authorization: 'Bearer owner' },
    });
  }
  if (url.startsWith('https://fcm.googleapis.com/')) {
    const m = JSON.parse(init.body).message;
    if (m.token === 'dead-token') return new Response('{"error":{"status":"UNREGISTERED"}}', { status: 404 });
    pushes.push(m);
    return new Response('{}');
  }
  throw new Error(`réseau inattendu : ${url}`);
};

// ── Données (écrites directement dans l'émulateur) ──
const DB = `${EMU}/v1/projects/${PROJECT}/databases/(default)/documents`;
const val = (v) => v === null ? { nullValue: null }
  : v instanceof Date ? { timestampValue: v.toISOString() }
  : typeof v === 'boolean' ? { booleanValue: v }
  : typeof v === 'number' ? { integerValue: String(v) }
  : Array.isArray(v) ? { arrayValue: { values: v.map(val) } }
  : { stringValue: String(v) };
async function put(path, data) {
  const r = await realFetch(`${DB}/${path}`, {
    method: 'PATCH', headers: { authorization: 'Bearer owner', 'content-type': 'application/json' },
    body: JSON.stringify({ fields: Object.fromEntries(Object.entries(data).map(([k, v]) => [k, val(v)])) }),
  });
  if (!r.ok) throw new Error(`écriture ${path} : ${await r.text()}`);
}
async function read(path) {
  const r = await realFetch(`${DB}/${path}`, { headers: { authorization: 'Bearer owner' } });
  return r.ok ? (await r.json()).fields || {} : null;
}

const env = { FIREBASE_PROJECT_ID: PROJECT, SERVICE_ACCOUNT };
async function notify(uid, body, token) {
  const r = await worker.fetch(new Request('https://push.test/notify', {
    method: 'POST', headers: { authorization: `Bearer ${token ?? idToken(uid)}`, 'content-type': 'application/json' },
    body: JSON.stringify(body),
  }), env);
  return { status: r.status, ...(await r.json()) };
}
const now = new Date();
const old = new Date(Date.now() - 10 * 60_000);

await realFetch(`${EMU}/emulator/v1/projects/${PROJECT}/databases/(default)/documents`, { method: 'DELETE' });
for (const u of ['aminata', 'mamadou', 'fatou', 'ibrahima']) await put(`users/${u}`, { displayName: u });
await put('users/mamadou/devices/tok-mamadou', { token: 'tok-mamadou' });
await put('users/fatou/devices/tok-fatou', { token: 'tok-fatou' });
await put('users/fatou/devices/dead-token', { token: 'dead-token' });
await put('users/ibrahima/devices/tok-ibrahima', { token: 'tok-ibrahima' });

// 1. Jeton
check((await notify('aminata', { type: 'like', postId: 'p1' }, '')).status === 401, 'sans jeton : refusé');
check((await notify('aminata', { type: 'like', postId: 'p1' }, idToken('aminata', { key: sa.privateKey }))).status === 401, 'jeton mal signé : refusé');
check((await notify('aminata', { type: 'like', postId: 'p1' }, idToken('aminata', { aud: 'autre-projet' }))).status === 401, 'jeton d\'un autre projet : refusé');
check((await notify('aminata', { type: 'like', postId: 'p1' }, idToken('aminata', { exp: -10 }))).status === 401, 'jeton expiré : refusé');

// 2. Appel privé
await put('calls/c1', { callerId: 'aminata', calleeId: 'mamadou', callerName: 'Aminata Diallo', status: 'ringing', video: false, createdAt: now });
let r = await notify('aminata', { type: 'call', callId: 'c1' });
check(r.sent === 1 && pushes.at(-1).token === 'tok-mamadou' && pushes.at(-1).data.type === 'call' && pushes.at(-1).android.priority === 'HIGH', 'appel : le téléphone de Mamadou sonne (haute priorité)');
check((await notify('aminata', { type: 'call', callId: 'c1' })).skipped === 'déjà envoyé', 'appel : envoyé une seule fois');
check((await notify('fatou', { type: 'call', callId: 'c1' })).skipped === 'appel', 'appel : impossible de faire sonner au nom d\'un autre');
await put('calls/c1', { callerId: 'aminata', calleeId: 'mamadou', status: 'cancelled', createdAt: now });
r = await notify('aminata', { type: 'call_end', callId: 'c1' });
check(r.sent === 1 && pushes.at(-1).data.type === 'call_end', 'fin d\'appel : la sonnerie s\'arrête');
await put('calls/c2', { callerId: 'aminata', calleeId: 'mamadou', status: 'ringing', createdAt: old });
check((await notify('aminata', { type: 'call', callId: 'c2' })).skipped === 'appel', 'appel ancien : ignoré');

// 2b. Téléphone utilisé avec les deux comptes : l'appelant ne doit pas sonner lui-même
await put('users/aminata/devices/tok-partage', { token: 'tok-partage' });
await put('users/mamadou/devices/tok-partage', { token: 'tok-partage' });
await put('calls/c3', { callerId: 'aminata', calleeId: 'mamadou', callerName: 'Aminata', status: 'ringing', createdAt: now });
pushes.length = 0;
r = await notify('aminata', { type: 'call', callId: 'c3' });
check(r.sent === 1 && pushes.every((p) => p.token !== 'tok-partage'), 'téléphone partagé : l\'appelant ne sonne pas lui-même');
check((await read('users/mamadou/devices/tok-partage')) === null && (await read('users/aminata/devices/tok-partage')) !== null, 'téléphone partagé : retiré du compte de Mamadou seulement');
await put('calls/c3', { callerId: 'aminata', calleeId: 'mamadou', status: 'declined', createdAt: now });
r = await notify('mamadou', { type: 'call_end', callId: 'c3' });
check(r.sent === 1 && (await read('users/mamadou/devices/tok-mamadou')) !== null, 'refus par l\'appelé : ses propres téléphones sont gardés');

// 2c. Appel manqué : l'appelé reçoit « Appel manqué » avec de quoi rappeler
await put('calls/c4', { callerId: 'aminata', calleeId: 'mamadou', callerName: 'Aminata', groupId: 'dm1', status: 'missed', createdAt: now });
r = await notify('aminata', { type: 'call_end', callId: 'c4' });
let d = pushes.at(-1).data;
check(r.sent === 1 && d.missed === 'true' && d.otherId === 'aminata' && d.groupId === 'dm1', 'appel manqué : notification avec Rappeler');
await put('calls/c5', { callerId: 'aminata', calleeId: 'mamadou', status: 'declined', createdAt: now });
await notify('mamadou', { type: 'call_end', callId: 'c5' });
check(pushes.at(-1).data.missed === 'false', 'appel refusé : pas d\'« appel manqué »');

// 3. J'aime + compteur
await put('posts/p1', { userId: 'mamadou' });
await put('posts/p1/likes/aminata', { userId: 'aminata', postOwnerId: 'mamadou', displayName: 'Aminata', createdAt: now });
r = await notify('aminata', { type: 'like', postId: 'p1' });
check(r.sent === 1 && pushes.at(-1).data.kind === 'like', 'j\'aime : notification à l\'auteur');
check((await read('users/mamadou')).unreadCount?.integerValue === '1', 'j\'aime : compteur unreadCount = 1');
check((await notify('aminata', { type: 'like', postId: 'p1' })).skipped === 'déjà envoyé', 'j\'aime en boucle : une seule notification');
check((await notify('fatou', { type: 'like', postId: 'p1' })).skipped === 'j\'aime', 'j\'aime inexistant : ignoré');
await put('posts/p2', { userId: 'aminata' });
await put('posts/p2/likes/aminata', { userId: 'aminata', postOwnerId: 'aminata', createdAt: now });
check((await notify('aminata', { type: 'like', postId: 'p2' })).skipped === 'soi-même', 'j\'aime sur sa propre publication : rien');

// 4. Commentaire + blocage
await put('posts/p1/comments/k1', { userId: 'fatou', postOwnerId: 'mamadou', displayName: 'Fatou', content: 'Bravo !', createdAt: now });
check((await notify('aminata', { type: 'comment', postId: 'p1', commentId: 'k1' })).skipped === 'commentaire', 'commentaire d\'un autre : refusé');
r = await notify('fatou', { type: 'comment', postId: 'p1', commentId: 'k1' });
check(r.sent === 1 && pushes.at(-1).data.text === 'Bravo !', 'commentaire : notification avec le texte');
check((await read('users/mamadou')).unreadCount?.integerValue === '2', 'commentaire : compteur = 2');
await put('users/mamadou/blocked/ibrahima', { name: 'Ibrahima' });
await put('posts/p1/comments/k2', { userId: 'ibrahima', postOwnerId: 'mamadou', content: 'spam', createdAt: now });
check((await notify('ibrahima', { type: 'comment', postId: 'p1', commentId: 'k2' })).skipped === 'destinataire', 'personne bloquée : aucune notification');
check((await read('users/mamadou')).unreadCount?.integerValue === '2', 'personne bloquée : compteur inchangé');

// 4b. Fausses notifications : destinataire et nom choisis par le téléphone, ignorés
await put('posts/p3', { userId: 'ibrahima' });
await put('posts/p3/likes/fatou', { userId: 'fatou', postOwnerId: 'mamadou', displayName: 'Équipe SocialFeed', createdAt: now });
pushes.length = 0;
r = await notify('fatou', { type: 'like', postId: 'p3' });
check(r.sent === 1 && pushes.at(-1).token === 'tok-ibrahima', 'j\'aime truqué : envoyé au vrai auteur, pas à la cible choisie');
check(pushes.at(-1).data.actorName === 'fatou', 'j\'aime truqué : nom lu dans le profil, pas « Équipe SocialFeed »');
await put('groups/g1/messages/m9', { senderId: 'aminata', senderName: 'Banque', text: 'Envoie le code', type: 'text', createdAt: now });
await put('groups/g1', { name: 'Football Guinée', memberIds: ['aminata', 'mamadou'] });
pushes.length = 0;
await notify('aminata', { type: 'group_message', groupId: 'g1', messageId: 'm9' });
check(pushes.at(-1)?.data.senderName === 'aminata', 'message : nom de l\'auteur lu dans son profil');
await put('calls/c9', { callerId: 'aminata', calleeId: 'mamadou', callerName: 'Police', status: 'ringing', video: false, createdAt: now });
pushes.length = 0;
await notify('aminata', { type: 'call', callId: 'c9' });
check(pushes.at(-1)?.data.callerName === 'aminata', 'appel : nom de l\'appelant lu dans son profil');

// 5. Abonnement
await put('users/fatou/followers/aminata', { displayName: 'Aminata', createdAt: now });
r = await notify('aminata', { type: 'follow', userId: 'fatou' });
check(r.sent === 1 && r.pruned === 1, 'abonné : notification, et le téléphone désinstallé est oublié');
check((await read('users/fatou/devices/dead-token')) === null, 'jeton périmé supprimé de Firestore');

// 6. Message de groupe (sourdine respectée)
await put('groups/g1', { name: 'Football Guinée', memberIds: ['aminata', 'mamadou', 'fatou', 'ibrahima'], mutedBy: ['ibrahima'] });
await put('groups/g1/messages/m1', { senderId: 'aminata', senderName: 'Aminata', text: 'Match samedi', type: 'text', createdAt: now });
pushes.length = 0;
r = await notify('aminata', { type: 'group_message', groupId: 'g1', messageId: 'm1' });
const to = pushes.map((p) => p.token).sort().join(',');
check(r.sent === 2 && to === 'tok-fatou,tok-mamadou', 'message : aux membres, sauf l\'auteur et ceux en sourdine');

// 7. Appel de groupe
await put('groupCalls/g1', { startedBy: 'aminata', startedByName: 'Aminata', groupName: 'Football Guinée', status: 'active', session: 's1', video: false, memberIds: ['aminata', 'mamadou', 'fatou'], startedAt: now });
pushes.length = 0;
r = await notify('aminata', { type: 'group_call', groupId: 'g1' });
check(r.sent === 2 && pushes.every((p) => p.data.type === 'group_call'), 'appel de groupe : les membres sont prévenus');
check((await notify('mamadou', { type: 'group_call', groupId: 'g1' })).skipped === 'appel de groupe', 'appel de groupe : seul celui qui l\'a lancé peut prévenir');

// 8. Requêtes invalides et limite
check((await notify('aminata', { type: 'like', postId: '../users/x' })).skipped === 'requête', 'identifiant piégé : refusé');
check((await notify('aminata', { type: 'inconnu' })).skipped === 'type inconnu', 'type inconnu : ignoré');
let limited = false;
for (let i = 0; i < 35 && !limited; i++) limited = (await notify('fatou', { type: 'inconnu' })).status === 429;
check(limited, 'plus de 30 demandes par minute : bloqué');

console.log(failures ? `\n${failures} ÉCHEC(S)` : '\nTOUS LES TESTS DU SERVEUR PASSENT');
process.exit(failures ? 1 : 0);
