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
const { onDocumentCreated, onDocumentDeleted } = require('firebase-functions/v2/firestore');
const { setGlobalOptions } = require('firebase-functions/v2');
const functionsV1 = require('firebase-functions/v1');
const logger = require('firebase-functions/logger');
const { initializeApp } = require('firebase-admin/app');
const { getFirestore } = require('firebase-admin/firestore');
const { getMessaging } = require('firebase-admin/messaging');
const { sendGroupNotification, deleteUserData, cleanupDeletedPost } = require('./src/logic');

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

/** Publication supprimée (appli ou site) → suppression de ses commentaires et « J'aime ». */
exports.cleanupDeletedPost = onDocumentDeleted('posts/{postId}', async (event) => {
  await cleanupDeletedPost(getFirestore(), event.params.postId);
});

/** Compte supprimé dans Firebase Authentication → suppression des données associées. */
exports.cleanupDeletedUser = functionsV1.region(REGION).auth.user().onDelete(async (user) => {
  const report = await deleteUserData(getFirestore(), user.uid);
  logger.info('données du compte supprimées', { uid: user.uid, ...report });
});
