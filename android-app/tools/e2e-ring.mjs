// Parcours e2e : Mamadou (robot) appelle Aminata dans leur conversation privée (émulateur uniquement).
//   FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 node e2e-ring.mjs <projet>   → affiche l'identifiant de l'appel
import admin from 'firebase-admin';
admin.initializeApp({ projectId: process.argv[2] });
const db = admin.firestore();
const dm = (await db.collection('groups').where('direct', '==', true).where('memberIds', 'array-contains', 'aminata').get())
  .docs.find((d) => (d.data().memberIds || []).includes('mamadou'));
if (!dm) { console.log('AUCUNE_CONVERSATION'); process.exit(1); }
const ref = db.collection('calls').doc();
await ref.set({
  callerId: 'mamadou', calleeId: 'aminata', callerName: 'Mamadou Bah', calleeName: 'Aminata',
  groupId: dm.id, video: false, status: 'ringing',
  offer: { type: 'offer', sdp: 'v=0\r\n' }, answer: null, createdAt: admin.firestore.FieldValue.serverTimestamp(),
});
console.log(ref.id);
process.exit(0);
