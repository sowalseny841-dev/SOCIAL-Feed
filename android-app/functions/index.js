'use strict';
/**
 * Fonctions serveur Firebase de SocialFeed.
 *
 * Déploiement (nécessite le forfait Firebase « Blaze », paiement à l'usage) :
 *   cd android-app && firebase deploy --only functions,firestore
 *
 * RÉGION : les déclencheurs Firestore doivent tourner dans la même région que la base.
 * Vérifiez l'emplacement de votre base (Console Firebase → Firestore → onglet « Données »,
 * ou Paramètres du projet) et adaptez REGION si besoin, par ex. 'europe-west1' pour
 * une base « eur3 » ou en Europe, 'us-central1' pour « nam5 ».
 */
const { onDocumentCreated, onDocumentDeleted, onDocumentUpdated } = require('firebase-functions/v2/firestore');
const { setGlobalOptions } = require('firebase-functions/v2');
const functionsV1 = require('firebase-functions/v1');
const logger = require('firebase-functions/logger');
const { initializeApp } = require('firebase-admin/app');
const { getFirestore } = require('firebase-admin/firestore');
const { getMessaging } = require('firebase-admin/messaging');
const { getStorage } = require('firebase-admin/storage');
const {
  sendGroupNotification, deleteUserData, cleanupDeletedPost, cleanupMessageMedia, cleanupDeletedGroup,
  sendActivityNotification, syncAvatar,
  sendCallNotification, sendCallEnded, recordCallEnd, iceServers,
} = require('./src/logic');
const { onCall, HttpsError } = require('firebase-functions/v2/https');

const REGION = 'europe-west1';

initializeApp();
setGlobalOptions({ region: REGION, maxInstances: 10 });

/** Nouveau message de groupe → notification aux autres membres. */
exports.notifyGroupMessage = onDocumentCreated('groups/{groupId}/messages/{messageId}', async (event) => {
  const message = event.data && event.data.data();
  const { groupId, messageId } = event.params;
  const res = await sendGroupNotification(getFirestore(), getMessaging(), groupId, messageId, message);
  logger.info('notification de groupe', { groupId, messageId, ...res });
});

/** Quelqu'un aime une publication → notification à son auteur. */
exports.notifyLike = onDocumentCreated('posts/{postId}/likes/{likerId}', async (event) => {
  const d = (event.data && event.data.data()) || {};
  await sendActivityNotification(getFirestore(), getMessaging(), {
    kind: 'like', recipientId: d.postOwnerId, actorId: event.params.likerId,
    actorName: d.displayName, postId: event.params.postId,
  });
});

/** Nouveau commentaire → notification à l'auteur de la publication. */
exports.notifyComment = onDocumentCreated('posts/{postId}/comments/{commentId}', async (event) => {
  const d = (event.data && event.data.data()) || {};
  await sendActivityNotification(getFirestore(), getMessaging(), {
    kind: 'comment', recipientId: d.postOwnerId, actorId: d.userId,
    actorName: d.displayName, postId: event.params.postId, text: d.content,
  });
});

/** Nouvel abonné → notification à la personne suivie. */
exports.notifyFollow = onDocumentCreated('users/{userId}/followers/{followerId}', async (event) => {
  const d = (event.data && event.data.data()) || {};
  await sendActivityNotification(getFirestore(), getMessaging(), {
    kind: 'follow', recipientId: event.params.userId, actorId: event.params.followerId, actorName: d.displayName,
  });
});

/** Publication supprimée (appli ou site) → suppression de ses commentaires et « J'aime ». */
exports.cleanupDeletedPost = onDocumentDeleted('posts/{postId}', async (event) => {
  const data = event.data && event.data.data();
  await cleanupDeletedPost(getFirestore(), event.params.postId, data, getStorage().bucket());
});

/** Message supprimé pour tout le monde → sa photo ou son message vocal est effacé du stockage. */
exports.cleanupMessageMedia = onDocumentUpdated('groups/{groupId}/messages/{messageId}', async (event) => {
  const before = event.data && event.data.before.data();
  const after = event.data && event.data.after.data();
  await cleanupMessageMedia(getStorage().bucket(), before, after);
});

/** Photo de profil changée → mise à jour des publications et commentaires, ancienne photo effacée. */
exports.syncAvatar = onDocumentUpdated('users/{userId}', async (event) => {
  const before = event.data && event.data.before.data();
  const after = event.data && event.data.after.data();
  if (!after || (before && before.avatarUrl === after.avatarUrl)) return;
  const r = await syncAvatar(getFirestore(), getStorage().bucket(), event.params.userId, before, after);
  logger.info('photo de profil propagée', { uid: event.params.userId, ...r });
});

/** Appel entrant → le téléphone de la personne appelée sonne. */
exports.notifyCall = onDocumentCreated('calls/{callId}', async (event) => {
  const call = event.data && event.data.data();
  await sendCallNotification(getFirestore(), getMessaging(), event.params.callId, call);
});

/** Appel décroché, refusé, annulé ou terminé → fin de sonnerie et historique dans la conversation. */
exports.updateCall = onDocumentUpdated('calls/{callId}', async (event) => {
  const before = event.data && event.data.before.data();
  const after = event.data && event.data.after.data();
  if (!before || !after || before.status === after.status) return;
  const db = getFirestore();
  if (before.status === 'ringing') await sendCallEnded(db, getMessaging(), event.params.callId, after);
  await recordCallEnd(db, event.params.callId, before, after);
});

/** Serveurs STUN / TURN pour établir les appels (identifiants TURN temporaires). */
exports.iceServers = onCall(async (request) => {
  if (!request.auth) throw new HttpsError('unauthenticated', 'Connexion requise');
  return iceServers();
});

/** Groupe supprimé → tous ses fichiers (photos, vocaux) sont effacés. */
exports.cleanupDeletedGroup = onDocumentDeleted('groups/{groupId}', async (event) => {
  await cleanupDeletedGroup(getStorage().bucket(), event.params.groupId);
});

/** Compte supprimé dans Firebase Authentication → suppression des données associées. */
exports.cleanupDeletedUser = functionsV1.region(REGION).auth.user().onDelete(async (user) => {
  const report = await deleteUserData(getFirestore(), user.uid, getStorage().bucket());
  logger.info('données du compte supprimées', { uid: user.uid, ...report });
});
