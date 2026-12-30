// Renouvelle les identifiants du relais TURN (Cloudflare) dans Firestore : config/turn.
// Lancé par .github/workflows/turn-refresh.yml ; les clés restent dans les secrets GitHub.
import { initializeApp, cert } from 'firebase-admin/app';
import { getFirestore, Timestamp } from 'firebase-admin/firestore';

const { CF_TURN_KEY_ID: keyId, CF_TURN_API_TOKEN: token, SA } = process.env;
if (!keyId || !token) { console.log('Relais TURN non configuré (secrets CF_TURN_KEY_ID / CF_TURN_API_TOKEN absents) : rien à faire.'); process.exit(0); }
const TTL = 2 * 24 * 3600; // 48 h ; renouvelé toutes les 12 h

const res = await fetch(`https://rtc.live.cloudflare.com/v1/turn/keys/${keyId}/credentials/generate-ice-servers`, {
  method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, body: JSON.stringify({ ttl: TTL }),
});
if (!res.ok) { console.error('Cloudflare a refusé :', res.status, await res.text()); process.exit(1); }
const body = await res.json();
const list = Array.isArray(body.iceServers) ? body.iceServers : [body.iceServers];
const iceServers = list.filter(Boolean).map((s) => ({
  urls: (Array.isArray(s.urls) ? s.urls : [s.urls]).filter((u) => typeof u === 'string' && !u.includes(':53')), // port 53 souvent bloqué
  ...(s.username ? { username: s.username } : {}), ...(s.credential ? { credential: s.credential } : {}),
})).filter((s) => s.urls.length);

const sa = JSON.parse(SA);
initializeApp({ credential: cert(sa) });
await getFirestore().doc('config/turn').set({
  iceServers, relayOnly: false, provider: 'cloudflare',
  updatedAt: Timestamp.now(), expiresAt: Timestamp.fromMillis(Date.now() + (TTL - 3600) * 1000),
});
console.log(`Relais TURN mis à jour : ${iceServers.length} serveur(s), valable 48 h.`);
