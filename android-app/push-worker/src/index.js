/**
 * Serveur des notifications de SocialFeed (Cloudflare Worker, offre gratuite).
 *
 * L'appli vient d'écrire quelque chose (appel, j'aime, commentaire, abonnement, message)
 * et demande : « préviens la personne concernée ». Le serveur ne croit pas l'appli sur parole :
 *   1. il vérifie le jeton de connexion Firebase (signé par Google) → qui demande ;
 *   2. il relit l'événement dans Firestore et vérifie que c'est bien cette personne qui
 *      vient de le créer (moins de 2 minutes) ;
 *   3. il envoie la notification FCM aux téléphones du destinataire (sauf s'il a bloqué
 *      l'auteur ou coupé ces notifications) et ajoute 1 à son compteur « unreadCount ».
 * Une même action n'est notifiée qu'une fois (j'aime / je n'aime plus en boucle : ignoré).
 *
 * Secret : SERVICE_ACCOUNT (JSON du compte de service). Variable : FIREBASE_PROJECT_ID.
 */

const FRESH_MS = 120_000;          // l'événement doit dater de moins de 2 min
const CALL_TTL = '45s';            // une sonnerie périmée ne sert à rien
const MAX_PREVIEW = 180;
const MAX_RECIPIENTS = 100;        // messages de groupe : destinataires au plus
const MAX_BODY = 4096;

// ── Utilitaires ────────────────────────────────────────────────────────────
const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status, headers: { 'content-type': 'application/json; charset=utf-8' },
});

function b64urlToBytes(s) {
  const b = atob(s.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((s.length + 3) % 4));
  return Uint8Array.from(b, (c) => c.charCodeAt(0));
}
const bytesToB64url = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const strToB64url = (s) => bytesToB64url(new TextEncoder().encode(s));
const decodePart = (s) => JSON.parse(new TextDecoder().decode(b64urlToBytes(s)));
const short = (t) => { const s = String(t || ''); return s.length > MAX_PREVIEW ? s.slice(0, MAX_PREVIEW) + '…' : s; };
const validId = (s) => typeof s === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(s);

// ── 1. Qui demande ? Jeton Firebase (RS256, clés publiques de Google) ─────
const JWKS_URL = 'https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com';
let jwks = null; let jwksAt = 0;

async function publicKey(kid) {
  if (!jwks || Date.now() - jwksAt > 3600_000) {
    const r = await fetch(JWKS_URL);
    if (!r.ok) throw new Error('clés Google indisponibles');
    jwks = (await r.json()).keys || []; jwksAt = Date.now();
  }
  const jwk = jwks.find((k) => k.kid === kid);
  if (!jwk) throw new Error('clé inconnue');
  return crypto.subtle.importKey('jwk', jwk, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
}

export async function verifyIdToken(token, projectId) {
  const parts = String(token || '').split('.');
  if (parts.length !== 3) throw new Error('jeton illisible');
  const header = decodePart(parts[0]);
  const claims = decodePart(parts[1]);
  if (header.alg !== 'RS256') throw new Error('algorithme refusé');
  const ok = await crypto.subtle.verify('RSASSA-PKCS1-v1_5', await publicKey(header.kid),
    b64urlToBytes(parts[2]), new TextEncoder().encode(`${parts[0]}.${parts[1]}`));
  if (!ok) throw new Error('signature invalide');
  const now = Math.floor(Date.now() / 1000);
  if (claims.aud !== projectId || claims.iss !== `https://securetoken.google.com/${projectId}`) throw new Error('mauvais projet');
  if (!(claims.exp > now) || claims.iat > now + 300) throw new Error('jeton expiré');
  if (!claims.sub || typeof claims.sub !== 'string') throw new Error('sans utilisateur');
  return claims.sub;
}

// ── Accès Google (compte de service) ──────────────────────────────────────
let access = null; let accessExp = 0;

async function googleToken(env) {
  if (access && Date.now() < accessExp - 60_000) return access;
  const sa = JSON.parse(env.SERVICE_ACCOUNT);
  const pem = sa.private_key.replace(/-----[^-]+-----/g, '').replace(/\s+/g, '');
  const key = await crypto.subtle.importKey('pkcs8', b64urlToBytes(pem.replace(/\+/g, '-').replace(/\//g, '_')),
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  const now = Math.floor(Date.now() / 1000);
  const unsigned = strToB64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' })) + '.' + strToB64url(JSON.stringify({
    iss: sa.client_email, aud: 'https://oauth2.googleapis.com/token', iat: now, exp: now + 3600,
    scope: 'https://www.googleapis.com/auth/datastore https://www.googleapis.com/auth/firebase.messaging',
  }));
  const sig = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, new TextEncoder().encode(unsigned));
  const r = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST', headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: `grant_type=${encodeURIComponent('urn:ietf:params:oauth:grant-type:jwt-bearer')}&assertion=${unsigned}.${bytesToB64url(sig)}`,
  });
  if (!r.ok) throw new Error('accès Google refusé');
  const j = await r.json();
  access = j.access_token; accessExp = Date.now() + (j.expires_in || 3600) * 1000;
  return access;
}

// ── Firestore (API REST) ──────────────────────────────────────────────────
function decode(v) {
  if (!v) return null;
  if ('stringValue' in v) return v.stringValue;
  if ('integerValue' in v) return Number(v.integerValue);
  if ('doubleValue' in v) return v.doubleValue;
  if ('booleanValue' in v) return v.booleanValue;
  if ('timestampValue' in v) return Date.parse(v.timestampValue);
  if ('arrayValue' in v) return (v.arrayValue.values || []).map(decode);
  if ('mapValue' in v) return fields(v.mapValue.fields);
  return null;
}
const fields = (f) => Object.fromEntries(Object.entries(f || {}).map(([k, v]) => [k, decode(v)]));

function store(env, token) {
  const db = `projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents`;
  const base = `https://firestore.googleapis.com/v1/${db}`;
  const headers = { authorization: `Bearer ${token}`, 'content-type': 'application/json' };
  return {
    async get(path) {
      const r = await fetch(`${base}/${path}`, { headers });
      if (r.status === 404) return null;
      if (!r.ok) throw new Error(`lecture ${path} : ${r.status}`);
      return fields((await r.json()).fields);
    },
    async exists(path) { return (await this.get(path)) !== null; },
    async devices(uid) {
      const r = await fetch(`${base}/users/${uid}/devices?pageSize=20`, { headers });
      if (!r.ok) return [];
      return ((await r.json()).documents || []).map((d) => fields(d.fields).token).filter(Boolean);
    },
    async increment(path, field) {
      await fetch(`${base}:commit`, {
        method: 'POST', headers,
        body: JSON.stringify({ writes: [{ transform: { document: `${db}/${path}`,
          fieldTransforms: [{ fieldPath: field, increment: { integerValue: '1' } }] } }] }),
      });
    },
    async remove(path) { await fetch(`${base}/${path}`, { method: 'DELETE', headers }); },
  };
}

// ── FCM ───────────────────────────────────────────────────────────────────
async function send(env, token, db, targets, data, collapse, ttl) {
  let sent = 0, pruned = 0;
  for (const { uid, device } of targets) {
    const r = await fetch(`https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/messages:send`, {
      method: 'POST',
      headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' },
      body: JSON.stringify({ message: { token: device, data,
        android: { priority: 'HIGH', collapse_key: collapse.slice(0, 100), ...(ttl ? { ttl } : {}) } } }),
    });
    if (r.ok) { sent++; continue; }
    const err = await r.text();
    // Téléphone désinstallé ou jeton périmé : on l'oublie
    if (r.status === 404 || /UNREGISTERED|INVALID_ARGUMENT/.test(err)) {
      await db.remove(`users/${uid}/devices/${device}`); pruned++;
    }
  }
  return { sent, pruned };
}

// Un téléphone utilisé avec plusieurs comptes reste inscrit sous chacun d'eux : on n'envoie jamais
// à un téléphone inscrit aussi sous l'auteur (sinon c'est l'appelant qui sonne), et on le retire du
// destinataire. ⚠ ne concerne que les téléphones de l'auteur.
async function targetsOf(db, uids, author) {
  const mine = new Set(author ? await db.devices(author) : []);
  const out = [];
  await Promise.all(uids.map(async (uid) => {
    for (const device of await db.devices(uid)) {
      if (mine.has(device)) { await db.remove(`users/${uid}/devices/${device}`); continue; }
      out.push({ uid, device });
    }
  }));
  return out;
}

// ── Une seule notification par action ─────────────────────────────────────
const memory = new Map();   // repli hors Cloudflare (tests)
async function once(key, seconds) {
  const url = `https://once.socialfeed.invalid/${encodeURIComponent(key)}`;
  if (typeof caches !== 'undefined' && caches.default) {
    if (await caches.default.match(url)) return false;
    await caches.default.put(url, new Response('1', { headers: { 'cache-control': `max-age=${seconds}` } }));
    return true;
  }
  const until = memory.get(key);
  if (until && until > Date.now()) return false;
  memory.set(key, Date.now() + seconds * 1000);
  return true;
}

const rate = new Map();
function allowed(uid) {
  const minute = Math.floor(Date.now() / 60_000);
  const r = rate.get(uid);
  if (!r || r.minute !== minute) { rate.set(uid, { minute, n: 1 }); if (rate.size > 5000) rate.clear(); return true; }
  return ++r.n <= 30;
}

const fresh = (ms) => typeof ms === 'number' && Date.now() - ms < FRESH_MS && ms < Date.now() + 60_000;

// ── 2 et 3. Vérifier l'événement, puis prévenir ───────────────────────────
// Nom de l'auteur lu dans son profil : un téléphone ne peut pas se faire passer pour quelqu'un d'autre
async function nameOf(db, uid, fallback = 'Quelqu\'un') {
  const p = await db.get(`users/${uid}`);
  const n = p && typeof p.displayName === 'string' ? p.displayName.trim().slice(0, 60) : '';
  return n || fallback;
}

async function activity(env, token, db, kind, actor, recipient, actorName, postId, text) {
  if (!recipient || recipient === actor) return { skipped: 'soi-même' };
  const [profile, blocked] = await Promise.all([db.get(`users/${recipient}`), db.exists(`users/${recipient}/blocked/${actor}`)]);
  if (!profile || blocked) return { skipped: 'destinataire' };
  await db.increment(`users/${recipient}`, 'unreadCount');
  if (profile.notifyActivity === false) return { sent: 0, counted: true };
  const r = await send(env, token, db, await targetsOf(db, [recipient], actor), {
    type: 'activity', kind, actorId: actor, actorName: await nameOf(db, actor),
    postId: String(postId || ''), text: short(text),
  }, `${kind}-${postId || actor}`);
  return { ...r, counted: true };
}

export async function handle(env, uid, body) {
  const token = await googleToken(env);
  const db = store(env, token);
  const t = body && body.type;

  if (t === 'call') {
    if (!validId(body.callId)) return { skipped: 'requête' };
    const c = await db.get(`calls/${body.callId}`);
    if (!c || c.callerId !== uid || c.status !== 'ringing' || !fresh(c.createdAt)) return { skipped: 'appel' };
    if (!(await once(`call/${body.callId}`, 120))) return { skipped: 'déjà envoyé' };
    if (await db.exists(`users/${c.calleeId}/blocked/${uid}`)) return { skipped: 'bloqué' };
    return send(env, token, db, await targetsOf(db, [c.calleeId], uid), {
      type: 'call', callId: body.callId, callerId: uid, callerName: await nameOf(db, uid),
      groupId: String(c.groupId || ''), video: c.video ? 'true' : 'false',
    }, `call-${body.callId}`, CALL_TTL);
  }

  if (t === 'call_end') {
    if (!validId(body.callId)) return { skipped: 'requête' };
    const c = await db.get(`calls/${body.callId}`);
    if (!c || (c.callerId !== uid && c.calleeId !== uid) || c.status === 'ringing') return { skipped: 'appel' };
    if (!(await once(`call_end/${body.callId}`, 120))) return { skipped: 'déjà envoyé' };
    return send(env, token, db, await targetsOf(db, [c.calleeId], c.callerId),
      {
        type: 'call_end', callId: body.callId, status: String(c.status),
        // Pas répondu (sonnerie finie, ou l'appelant a raccroché avant) : « Appel manqué » chez l'appelé
        missed: (c.status === 'missed' || (c.status === 'ended' && !c.answeredAt)) ? 'true' : 'false',
        callerName: await nameOf(db, String(c.callerId || ''), ''), otherId: String(c.callerId || ''),
        groupId: String(c.groupId || ''), video: c.video ? 'true' : 'false',
      }, `call-${body.callId}`, c.status === 'missed' || c.status === 'ended' ? '3600s' : CALL_TTL);
  }

  if (t === 'group_call') {
    if (!validId(body.groupId)) return { skipped: 'requête' };
    const c = await db.get(`groupCalls/${body.groupId}`);
    if (!c || c.startedBy !== uid || c.status !== 'active' || !fresh(c.startedAt)) return { skipped: 'appel de groupe' };
    if (!(await once(`group_call/${body.groupId}/${c.session}`, 300))) return { skipped: 'déjà envoyé' };
    const members = (c.memberIds || []).filter((m) => m !== uid).slice(0, MAX_RECIPIENTS);
    const allowed = [];
    await Promise.all(members.map(async (m) => { if (!(await db.exists(`users/${m}/blocked/${uid}`))) allowed.push(m); }));
    return send(env, token, db, await targetsOf(db, allowed, uid), {
      type: 'group_call', groupId: body.groupId,
      groupName: String(((await db.get(`groups/${body.groupId}`)) || {}).name || 'Appel de groupe').slice(0, 100),
      startedById: uid, startedByName: await nameOf(db, uid), video: c.video ? 'true' : 'false',
    }, `group_call-${body.groupId}`, CALL_TTL);
  }

  if (t === 'like') {
    if (!validId(body.postId)) return { skipped: 'requête' };
    const like = await db.get(`posts/${body.postId}/likes/${uid}`);
    if (!like || !fresh(like.createdAt)) return { skipped: 'j\'aime' };
    if (!(await once(`like/${uid}/${body.postId}`, 86_400))) return { skipped: 'déjà envoyé' };
    const owner = (await db.get(`posts/${body.postId}`) || {}).userId;
    return activity(env, token, db, 'like', uid, owner, like.displayName, body.postId, '');
  }

  if (t === 'comment') {
    if (!validId(body.postId) || !validId(body.commentId)) return { skipped: 'requête' };
    const c = await db.get(`posts/${body.postId}/comments/${body.commentId}`);
    if (!c || c.userId !== uid || !fresh(c.createdAt)) return { skipped: 'commentaire' };
    if (!(await once(`comment/${body.commentId}`, 86_400))) return { skipped: 'déjà envoyé' };
    const owner = (await db.get(`posts/${body.postId}`) || {}).userId;
    return activity(env, token, db, 'comment', uid, owner, c.displayName, body.postId, c.content);
  }

  if (t === 'follow') {
    if (!validId(body.userId)) return { skipped: 'requête' };
    const f = await db.get(`users/${body.userId}/followers/${uid}`);
    if (!f || !fresh(f.createdAt)) return { skipped: 'abonnement' };
    if (!(await once(`follow/${uid}/${body.userId}`, 86_400))) return { skipped: 'déjà envoyé' };
    return activity(env, token, db, 'follow', uid, body.userId, f.displayName, '', '');
  }

  if (t === 'group_message') {
    if (!validId(body.groupId) || !validId(body.messageId)) return { skipped: 'requête' };
    const m = await db.get(`groups/${body.groupId}/messages/${body.messageId}`);
    if (!m || m.senderId !== uid || m.system || m.deleted || !fresh(m.createdAt)) return { skipped: 'message' };
    if (!(await once(`msg/${body.messageId}`, 86_400))) return { skipped: 'déjà envoyé' };
    const g = await db.get(`groups/${body.groupId}`);
    if (!g || !(g.memberIds || []).includes(uid)) return { skipped: 'groupe' };
    const muted = new Set(g.mutedBy || []);
    const members = (g.memberIds || []).filter((x) => x !== uid && !muted.has(x)).slice(0, MAX_RECIPIENTS);
    const allowed = [];
    await Promise.all(members.map(async (x) => { if (!(await db.exists(`users/${x}/blocked/${uid}`))) allowed.push(x); }));
    const sender = await nameOf(db, uid, '');
    const plain = String(m.text || '').trim();
    const text = m.type === 'image' ? (plain ? `📷 ${plain}` : '📷 Photo')
      : m.type === 'audio' ? '🎤 Message vocal'
      : m.type === 'video' ? (plain ? `🎬 ${plain}` : '🎬 Vidéo')
      : m.type === 'file' ? `📄 ${String(m.fileName || 'Document')}` : plain;
    return send(env, token, db, await targetsOf(db, allowed, uid), {
      type: 'group_message', groupId: body.groupId, messageId: body.messageId,
      direct: g.direct ? 'true' : 'false',
      groupName: g.direct ? (sender || 'Message privé') : String(g.name || 'Groupe'),
      groupEmoji: g.direct ? '💬' : String(g.emoji || '💬'),
      senderId: uid, senderName: sender, text: short(text),
    }, `group-${body.groupId}`);
  }

  return { skipped: 'type inconnu' };
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === 'GET' && url.pathname === '/') return json({ ok: true, service: 'socialfeed-push' });
    if (request.method !== 'POST' || url.pathname !== '/notify') return json({ error: 'introuvable' }, 404);
    if (Number(request.headers.get('content-length') || 0) > MAX_BODY) return json({ error: 'trop gros' }, 413);
    let uid;
    try {
      uid = await verifyIdToken((request.headers.get('authorization') || '').replace(/^Bearer\s+/i, ''), env.FIREBASE_PROJECT_ID);
    } catch (e) {
      return json({ error: 'connexion requise' }, 401);
    }
    let body;
    try { body = JSON.parse((await request.text()).slice(0, MAX_BODY)); } catch { return json({ error: 'requête illisible' }, 400); }
    // Pas plus de 30 demandes par minute et par personne
    if (!allowed(uid)) return json({ error: 'trop de demandes' }, 429);
    try {
      return json(await handle(env, uid, body));
    } catch (e) {
      console.error('notify', body && body.type, e && e.message);
      return json({ error: 'échec' }, 500);
    }
  },
};
