// « Deuxième téléphone » des tests : Mamadou, un participant robot qui décroche les appels privés
// de l'appli et rejoint les appels de groupe, en passant par le relais TURN local (coturn).
// Émulateurs Firebase uniquement. Écrit « PAIR: … » dans son journal à chaque étape.
// Utilisation : node call-peer.mjs <projectId>
import wrtc from '@roamhq/wrtc';
import { initializeApp } from 'firebase/app';
import { getAuth, connectAuthEmulator, signInWithEmailAndPassword } from 'firebase/auth';
import {
  getFirestore, connectFirestoreEmulator, collection, doc, query, where, onSnapshot, updateDoc, setDoc,
  arrayUnion, serverTimestamp,
} from 'firebase/firestore';

const { RTCPeerConnection, RTCSessionDescription } = wrtc;
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), 'PAIR:', ...a);
const ICE = { iceServers: [{ urls: 'turn:127.0.0.1:3478?transport=udp', username: 'demo', credential: 'demo1234' }], iceTransportPolicy: 'relay' };

const app = initializeApp({ projectId: process.argv[2], apiKey: 'demo-key', authDomain: 'localhost' });
const auth = getAuth(app); connectAuthEmulator(auth, 'http://127.0.0.1:9099', { disableWarnings: true });
const db = getFirestore(app); connectFirestoreEmulator(db, '127.0.0.1', 8080);
const me = (await signInWithEmailAndPassword(auth, 'mamadou@demo.socialfeed', 'demo1234')).user.uid;
log('connecté comme', me);

function peer(label) {
  const pc = new RTCPeerConnection(ICE);
  pc.addTransceiver('audio', { direction: 'sendrecv' });
  pc.onconnectionstatechange = () => {
    log(label, 'état', pc.connectionState);
    if (pc.connectionState === 'connected') log(label, 'CONNECTÉ');
  };
  return pc;
}
const gathered = (pc) => new Promise((ok) => {
  if (pc.iceGatheringState === 'complete') return ok();
  const t = setTimeout(ok, 4000);
  pc.onicegatheringstatechange = () => { if (pc.iceGatheringState === 'complete') { clearTimeout(t); ok(); } };
});

// ── Appel privé : je décroche ──
const answered = new Set();
onSnapshot(query(collection(db, 'calls'), where('calleeId', '==', me), where('status', '==', 'ringing')), (snap) => {
  snap.docChanges().forEach(async (ch) => {
    const c = ch.doc.data(); const id = ch.doc.id;
    if (ch.type === 'removed' || answered.has(id) || !c.offer?.sdp) return;
    answered.add(id);
    log('appel privé de', c.callerName, '— je décroche');
    try {
      const pc = peer('appel privé');
      await pc.setRemoteDescription(new RTCSessionDescription({ type: 'offer', sdp: c.offer.sdp }));
      await pc.setLocalDescription(await pc.createAnswer());
      await gathered(pc);
      await updateDoc(doc(db, 'calls', id), { status: 'accepted', answer: { type: 'answer', sdp: pc.localDescription.sdp }, answeredAt: serverTimestamp() });
      log('réponse envoyée');
      onSnapshot(doc(db, 'calls', id), (d) => { if (d.data()?.status === 'ended') { log('appel privé terminé'); pc.close(); } });
    } catch (e) { log('erreur appel privé', e.message); }
  });
}, (e) => log('écoute appels refusée', e.code));

// ── Appel de groupe : je rejoins, j'envoie une offre à chacun ──
const joined = new Set();
onSnapshot(query(collection(db, 'groupCalls'), where('activeFor', 'array-contains', me)), (snap) => {
  snap.docs.forEach(async (d) => {
    const c = d.data(); const gid = d.id;
    if (c.status !== 'active' || joined.has(c.session) || (c.participants || []).includes(me)) return;
    joined.add(c.session);
    log('appel de groupe dans', c.groupName, '— je rejoins');
    try {
      await updateDoc(doc(db, 'groupCalls', gid), { participants: arrayUnion(me), [`names.${me}`]: 'Mamadou Bah' });
      for (const other of (c.participants || []).filter((u) => u !== me)) {
        const pc = peer('appel de groupe avec ' + other);
        await pc.setLocalDescription(await pc.createOffer());
        await gathered(pc);
        const link = doc(db, 'groupCalls', gid, 'links', `${me}_${other}_${c.session}`);
        await setDoc(link, { from: me, to: other, session: c.session, offer: { type: 'offer', sdp: pc.localDescription.sdp }, answer: null, at: serverTimestamp() });
        log('offre envoyée à', other);
        const stop = onSnapshot(link, async (l) => {
          const a = l.data()?.answer;
          if (a?.sdp && !pc.remoteDescription) { stop(); await pc.setRemoteDescription(new RTCSessionDescription({ type: 'answer', sdp: a.sdp })); log('réponse reçue de', other); }
        });
      }
    } catch (e) { log('erreur appel de groupe', e.message); }
  });
}, (e) => log('écoute appels de groupe refusée', e.code));

setTimeout(() => { log('fin du participant robot'); process.exit(0); }, 50 * 60 * 1000);
