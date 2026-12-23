'use strict';
/**
 * Logique serveur de SocialFeed, séparée des déclencheurs Firebase pour être testable
 * dans l'émulateur Firestore (voir test/logic.test.js).
 */
const { FieldValue } = require('firebase-admin/firestore');

const MAX_PREVIEW = 180;
const INVALID_TOKEN_CODES = new Set([
  'messaging/registration-token-not-registered',
  'messaging/invalid-registration-token',
  'messaging/invalid-argument',
]);

/**
 * Prépare la notification d'un message de groupe.
 * Destinataires : membres du groupe, sauf l'expéditeur, ceux qui ont coupé les
 * notifications du groupe et ceux qui ont bloqué l'expéditeur.
 * @returns {Promise<null | {targets: {uid: string, token: string}[], data: Record<string,string>}>}
 */
async function buildGroupNotification(db, groupId, messageId, message) {
  if (!message || message.system || message.deleted) return null;
  const groupSnap = await db.doc(`groups/${groupId}`).get();
  if (!groupSnap.exists) return null;
  const group = groupSnap.data();

  const muted = new Set(group.mutedBy || []);
  const recipients = (group.memberIds || []).filter((u) => u !== message.senderId && !muted.has(u));
  if (!recipients.length) return null;

  const targets = [];
  await Promise.all(recipients.map(async (uid) => {
    const [blocked, devices] = await Promise.all([
      db.doc(`users/${uid}/blocked/${message.senderId}`).get(),
      db.collection(`users/${uid}/devices`).get(),
    ]);
    if (blocked.exists) return;
    devices.forEach((d) => { if (d.get('token')) targets.push({ uid, token: d.get('token') }); });
  }));
  if (!targets.length) return null;

  const text = previewText(message);
  return {
    targets,
    // Message « data » : l'application construit elle-même la notification
    // (regroupement par groupe, ouverture directe de la discussion).
    data: {
      type: 'group_message',
      groupId,
      messageId,
      // Conversation privée : la notification porte le nom de la personne
      direct: group.direct ? 'true' : 'false',
      groupName: group.direct ? String(message.senderName || 'Message privé') : String(group.name || 'Groupe'),
      groupEmoji: group.direct ? '💬' : String(group.emoji || '💬'),
      senderName: String(message.senderName || ''),
      text: text.length > MAX_PREVIEW ? text.slice(0, MAX_PREVIEW) + '…' : text,
    },
  };
}

/** Texte d'aperçu d'un message (notification, dernier message). */
function previewText(message) {
  const text = String(message.text || '').trim();
  if (message.type === 'image') return text ? `📷 ${text}` : '📷 Photo';
  if (message.type === 'audio') return '🎤 Message vocal';
  if (message.type === 'video') return text ? `🎬 ${text}` : '🎬 Vidéo';
  if (message.type === 'file') return `📄 ${String(message.fileName || 'Document')}`;
  return text;
}

/** Supprime un fichier Storage (sans erreur s'il n'existe plus). */
async function deleteFile(bucket, path) {
  if (!bucket || !path) return;
  await bucket.file(path).delete({ ignoreNotFound: true }).catch(() => {});
}

/** Message « supprimé pour tout le monde » : sa photo ou son message vocal est effacé. */
async function cleanupMessageMedia(bucket, before, after) {
  const path = before && before.mediaPath;
  if (!path) return false;
  if (after && !after.deleted && after.mediaPath === path) return false;
  await deleteFile(bucket, path);
  return true;
}

/**
 * Photo de profil changée (ou retirée) : elle est recopiée sur les publications et les
 * commentaires du membre (affichés sans relire son profil), et l'ancienne photo est effacée.
 */
async function syncAvatar(db, bucket, uid, before, after) {
  const oldUrl = (before && before.avatarUrl) || '';
  const newUrl = (after && after.avatarUrl) || '';
  if (!after || oldUrl === newUrl) return { posts: 0, comments: 0 };
  const [posts, comments] = await Promise.all([
    db.collection('posts').where('userId', '==', uid).get(),
    db.collectionGroup('comments').where('userId', '==', uid).get(),
  ]);
  const refs = [...posts.docs, ...comments.docs].map((d) => d.ref);
  for (let i = 0; i < refs.length; i += 400) {
    const batch = db.batch();
    refs.slice(i, i + 400).forEach((r) => batch.update(r, { userAvatarUrl: newUrl }));
    await batch.commit();
  }
  const oldPath = (before && before.avatarPath) || '';
  if (oldPath && oldPath !== after.avatarPath && oldPath.startsWith(`avatars/${uid}/`)) {
    await deleteFile(bucket, oldPath);
  }
  return { posts: posts.size, comments: comments.size };
}

// ── Appels audio / vidéo ────────────────────────────────────────────────────
const CALL_RING_MS = 45000;

/** Appel entrant : notification « data » haute priorité sur les téléphones de la personne appelée. */
async function buildCallNotification(db, callId, call) {
  if (!call || call.status !== 'ringing' || !call.calleeId) return null;
  const [blocked, devices] = await Promise.all([
    db.doc(`users/${call.calleeId}/blocked/${call.callerId}`).get(),
    db.collection(`users/${call.calleeId}/devices`).get(),
  ]);
  if (blocked.exists) return null;
  const targets = [];
  devices.forEach((d) => { if (d.get('token')) targets.push({ uid: call.calleeId, token: d.get('token') }); });
  if (!targets.length) return null;
  return {
    targets,
    data: {
      type: 'call', callId,
      callerId: String(call.callerId), callerName: String(call.callerName || 'Quelqu\'un'),
      groupId: String(call.groupId || ''), video: call.video ? 'true' : 'false',
    },
  };
}

async function sendCallNotification(db, messaging, callId, call) {
  return deliver(db, messaging, await buildCallNotification(db, callId, call), `call-${callId}`, { ttl: CALL_RING_MS });
}

/** Fin de sonnerie (décroché ailleurs, annulé, manqué) : le téléphone arrête de sonner. */
async function sendCallEnded(db, messaging, callId, call) {
  if (!call || !call.calleeId) return { sent: 0, pruned: 0 };
  const devices = await db.collection(`users/${call.calleeId}/devices`).get();
  const targets = [];
  devices.forEach((d) => { if (d.get('token')) targets.push({ uid: call.calleeId, token: d.get('token') }); });
  if (!targets.length) return { sent: 0, pruned: 0 };
  return deliver(db, messaging, { targets, data: { type: 'call_end', callId, status: String(call.status) } }, `call-${callId}`, { ttl: CALL_RING_MS });
}

function fmtDuration(ms) {
  const s = Math.max(0, Math.round(ms / 1000));
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
}

/** Texte du message d'historique laissé dans la conversation à la fin d'un appel. */
function callSummary(call) {
  const kind = call.video ? 'Appel vidéo' : 'Appel vocal';
  const ms = (t) => (t && typeof t.toMillis === 'function' ? t.toMillis() : t instanceof Date ? t.getTime() : 0);
  if (call.status === 'ended' && call.answeredAt) {
    const d = ms(call.endedAt) - ms(call.answeredAt);
    return `📞 ${kind} · ${fmtDuration(d)}`;
  }
  if (call.status === 'declined') return `📞 ${kind} refusé`;
  if (call.status === 'busy') return `📞 ${kind} : occupé(e)`;
  if (call.status === 'ended') return `📞 ${kind} annulé`;
  return `📞 ${kind} manqué`;
}

/** Appel terminé : message d'historique dans la conversation (« 📞 Appel vocal · 2:31 », « manqué »…). */
async function recordCallEnd(db, callId, before, after) {
  const final = ['ended', 'missed', 'declined', 'busy'];
  if (!before || !after || final.includes(before.status) || !final.includes(after.status) || !after.groupId) return null;
  const text = callSummary(after);
  const g = db.doc(`groups/${after.groupId}`);
  const snap = await g.get();
  if (!snap.exists) return null;
  const batch = db.batch();
  batch.set(g.collection('messages').doc(`call_${callId}`), {
    senderId: '', senderName: '', text, system: true, deleted: false, call: true,
    callerId: after.callerId, createdAt: FieldValue.serverTimestamp(),
  });
  const update = {
    lastMessage: { text, senderId: '', senderName: '', system: true, at: new Date() },
    updatedAt: FieldValue.serverTimestamp(),
  };
  // Appel manqué : compte comme un message non lu pour la personne appelée
  if (after.status === 'missed' || (after.status === 'ended' && !after.answeredAt)) {
    update[`unread.${after.calleeId}`] = FieldValue.increment(1);
  }
  batch.update(g, update);
  await batch.commit();
  return text;
}

/**
 * Serveurs de connexion pour les appels. Sans relais TURN, environ un appel sur cinq échoue
 * sur les réseaux mobiles : si TURN_KEY_ID et TURN_API_TOKEN (Cloudflare Realtime) sont
 * configurés, des identifiants temporaires (24 h) sont générés à chaque demande.
 */
const DEFAULT_ICE = [{ urls: ['stun:stun.cloudflare.com:3478', 'stun:stun.l.google.com:19302'] }];
async function iceServers(env = process.env, fetchFn = fetch) {
  const keyId = env.TURN_KEY_ID, token = env.TURN_API_TOKEN;
  if (!keyId || !token) return { iceServers: DEFAULT_ICE, turn: false };
  try {
    const res = await fetchFn(`https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(keyId)}/credentials/generate-ice-servers`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ ttl: 86400 }),
    });
    if (!res.ok) throw new Error(`TURN ${res.status}`);
    const body = await res.json();
    const list = Array.isArray(body.iceServers) ? body.iceServers : body.iceServers ? [body.iceServers] : [];
    if (!list.length) throw new Error('TURN vide');
    return { iceServers: [...DEFAULT_ICE, ...list], turn: true };
  } catch (e) {
    return { iceServers: DEFAULT_ICE, turn: false };
  }
}

/** Groupe supprimé : tous ses fichiers partent avec lui. */
async function cleanupDeletedGroup(bucket, groupId) {
  if (!bucket) return;
  await bucket.deleteFiles({ prefix: `groups/${groupId}/` }).catch(() => {});
}

/** Envoie la notification et supprime les tokens devenus invalides. */
async function sendGroupNotification(db, messaging, groupId, messageId, message) {
  const built = await buildGroupNotification(db, groupId, messageId, message);
  return deliver(db, messaging, built, groupId);
}

/**
 * Notification d'activité (fidélisation) : « J'aime », commentaire ou nouvel abonné.
 * Pas de notification à soi-même, ni si le destinataire a coupé ces notifications
 * (users/{uid}.notifyActivity == false) ou a bloqué l'auteur.
 * @param {{kind: 'like'|'comment'|'follow', recipientId?: string, actorId: string, actorName?: string,
 *          postId?: string, text?: string}} ev
 */
async function buildActivityNotification(db, ev) {
  let recipientId = ev.recipientId;
  // Anciens commentaires (appli < 1.8) : l'auteur de la publication n'était pas enregistré
  if (!recipientId && ev.postId) {
    const post = await db.doc(`posts/${ev.postId}`).get();
    recipientId = post.exists ? post.get('userId') : null;
  }
  if (!recipientId || !ev.actorId || recipientId === ev.actorId) return null;
  const [profile, blocked, devices] = await Promise.all([
    db.doc(`users/${recipientId}`).get(),
    db.doc(`users/${recipientId}/blocked/${ev.actorId}`).get(),
    db.collection(`users/${recipientId}/devices`).get(),
  ]);
  if (!profile.exists || profile.get('notifyActivity') === false || blocked.exists) return null;
  const targets = [];
  devices.forEach((d) => { if (d.get('token')) targets.push({ uid: recipientId, token: d.get('token') }); });
  if (!targets.length) return null;
  const text = String(ev.text || '');
  return {
    targets,
    data: {
      type: 'activity',
      kind: ev.kind,
      actorId: ev.actorId,
      actorName: String(ev.actorName || 'Quelqu\'un'),
      postId: String(ev.postId || ''),
      text: text.length > MAX_PREVIEW ? text.slice(0, MAX_PREVIEW) + '…' : text,
    },
  };
}

async function sendActivityNotification(db, messaging, ev) {
  const built = await buildActivityNotification(db, ev);
  // Regroupement : une notification par publication (ou par nouvel abonné)
  return deliver(db, messaging, built, `${ev.kind}-${ev.postId || ev.actorId}`);
}

/** Envoi FCM (par paquets de 500) et suppression des tokens devenus invalides. */
async function deliver(db, messaging, built, collapseKey, opts = {}) {
  if (!built) return { sent: 0, pruned: 0 };
  let sent = 0, pruned = 0;
  // FCM accepte au plus 500 tokens par envoi
  for (let i = 0; i < built.targets.length; i += 500) {
    const chunk = built.targets.slice(i, i + 500);
    const res = await messaging.sendEachForMulticast({
      tokens: chunk.map((t) => t.token),
      data: built.data,
      android: { priority: 'high', collapseKey: collapseKey.slice(0, 100), ...(opts.ttl ? { ttl: opts.ttl } : {}) },
    });
    sent += res.successCount;
    const deletions = [];
    res.responses.forEach((r, idx) => {
      if (!r.success && r.error && INVALID_TOKEN_CODES.has(r.error.code)) {
        const t = chunk[idx];
        deletions.push(db.doc(`users/${t.uid}/devices/${t.token}`).delete());
      }
    });
    await Promise.all(deletions);
    pruned += deletions.length;
  }
  return { sent, pruned };
}

/** Supprime tout ce qui est rattaché à un compte supprimé (exigence Google Play). */
async function deleteUserData(db, uid, bucket = null) {
  const report = { groupsLeft: 0, groupsDeleted: 0, messagesAnonymized: 0, postsDeleted: 0, commentsDeleted: 0, likesRemoved: 0 };

  // 1. Groupes : retirer le membre, garder toujours un admin, transmettre le rôle de créateur
  const groups = await db.collection('groups').where('memberIds', 'array-contains', uid).get();
  for (const g of groups.docs) {
    // Conversation privée : supprimée entièrement (messages et fichiers)
    if (g.get('direct') === true) {
      await db.recursiveDelete(g.ref);
      if (bucket) await bucket.deleteFiles({ prefix: `groups/${g.id}/` }).catch(() => {});
      report.directDeleted = (report.directDeleted || 0) + 1;
      continue;
    }
    const deleted = await db.runTransaction(async (tx) => {
      const snap = await tx.get(g.ref);
      if (!snap.exists) return false;
      const data = snap.data();
      const members = (data.memberIds || []).filter((m) => m !== uid);
      if (!members.length) return true;
      let admins = (data.adminIds || []).filter((m) => m !== uid);
      if (!admins.length) admins = [members[0]];
      const update = {
        memberIds: members,
        adminIds: admins,
        mutedBy: FieldValue.arrayRemove(uid),
        [`memberNames.${uid}`]: FieldValue.delete(),
        [`unread.${uid}`]: FieldValue.delete(),
        lastMessage: { text: 'Un membre a supprimé son compte', senderId: '', senderName: '', system: true, at: new Date() },
        updatedAt: FieldValue.serverTimestamp(),
      };
      if (data.ownerId === uid) update.ownerId = admins[0];
      tx.update(g.ref, update);
      tx.set(g.ref.collection('messages').doc(), {
        senderId: '', senderName: '', text: 'Un membre a supprimé son compte',
        system: true, deleted: false, createdAt: FieldValue.serverTimestamp(),
      });
      return false;
    });
    if (deleted) {
      const code = g.get('inviteCode');
      await db.recursiveDelete(g.ref);
      if (code) await db.doc(`invites/${code}`).delete();
      report.groupsDeleted++;
    } else {
      report.groupsLeft++;
    }
  }

  // 2. Messages de groupe envoyés : contenu effacé, auteur anonymisé
  const msgs = await db.collectionGroup('messages').where('senderId', '==', uid).get();
  for (let i = 0; i < msgs.docs.length; i += 400) {
    const batch = db.batch();
    msgs.docs.slice(i, i + 400).forEach((m) => {
      batch.update(m.ref, m.get('system')
        ? { senderId: '', senderName: '' }
        : { deleted: true, text: '', mediaUrl: '', mediaPath: '', senderId: '', senderName: 'Compte supprimé' });
    });
    await batch.commit();
  }
  await Promise.all(msgs.docs.map((m) => deleteFile(bucket, m.get('mediaPath'))));
  report.messagesAnonymized = msgs.size;

  // Abonnements : retirer ce compte des listes des autres membres
  for (const sub of ['followers', 'following']) {
    const rel = await db.collectionGroup(sub).where('userId', '==', uid).get();
    await Promise.all(rel.docs.map((d) => d.ref.delete()));
    report[sub === 'followers' ? 'followsRemoved' : 'followersRemoved'] = rel.size;
  }

  // 3. Commentaires sur les posts des autres
  const comments = await db.collectionGroup('comments').where('userId', '==', uid).get();
  for (const c of comments.docs) {
    const post = c.ref.parent.parent;
    await c.ref.delete();
    if (post) await post.update({ commentsCount: FieldValue.increment(-1) }).catch(() => {});
  }
  report.commentsDeleted = comments.size;

  // 4. Likes donnés
  const likes = await db.collection(`userLikes/${uid}/likedPosts`).get();
  for (const l of likes.docs) {
    await db.doc(`posts/${l.id}`).update({ likesCount: FieldValue.increment(-1) }).catch(() => {});
    await db.doc(`posts/${l.id}/likes/${uid}`).delete();
  }
  report.likesRemoved = likes.size;
  await db.recursiveDelete(db.doc(`userLikes/${uid}`));
  // Documents « J'aime » restants (sans entrée userLikes)
  const likeDocs = await db.collectionGroup('likes').where('userId', '==', uid).get();
  await Promise.all(likeDocs.docs.map((d) => d.ref.delete()));

  // 5. Publications (avec leurs commentaires)
  const posts = await db.collection('posts').where('userId', '==', uid).get();
  for (const p of posts.docs) await db.recursiveDelete(p.ref);
  report.postsDeleted = posts.size;

  // Historique des appels
  for (const field of ['callerId', 'calleeId']) {
    const calls = await db.collection('calls').where(field, '==', uid).get();
    await Promise.all(calls.docs.map((d) => d.ref.delete()));
  }

  // 6. Profil, appareils et liste de blocage
  if (bucket) await bucket.deleteFiles({ prefix: `posts/${uid}/` }).catch(() => {});
  if (bucket) await bucket.deleteFiles({ prefix: `avatars/${uid}/` }).catch(() => {});
  await db.recursiveDelete(db.doc(`users/${uid}`));
  return report;
}

/** Publication supprimée : ses commentaires et ses « J'aime » partent avec elle. */
async function cleanupDeletedPost(db, postId, data = null, bucket = null) {
  const post = db.doc(`posts/${postId}`);
  if (data && data.imagePath) await deleteFile(bucket, data.imagePath);
  await db.recursiveDelete(post.collection('comments'));
  await db.recursiveDelete(post.collection('likes'));
}

module.exports = {
  buildGroupNotification, sendGroupNotification, deleteUserData, cleanupDeletedPost,
  buildActivityNotification, sendActivityNotification,
  cleanupMessageMedia, cleanupDeletedGroup, previewText, syncAvatar,
  buildCallNotification, sendCallNotification, sendCallEnded, recordCallEnd, callSummary, iceServers,
};
