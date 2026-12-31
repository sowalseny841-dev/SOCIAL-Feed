/**
 * Tests sur émulateur : fait tourner le serveur des notifications (push-worker) en local,
 * branché sur l'émulateur Firestore. Les envois FCM sont seulement notés dans le journal
 * (« PUSH: … »). Les jetons de l'émulateur Auth ne sont pas signés : ils ne sont acceptés
 * qu'ici, jamais par le vrai serveur.
 *   node push-local.mjs <projet>   → écoute sur le port 8787 (10.0.2.2:8787 depuis l'émulateur Android)
 */
import http from 'node:http';
import { generateKeyPairSync } from 'node:crypto';
import { handle } from '../push-worker/src/index.js';

const PROJECT = process.argv[2];
const EMU = `http://${process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8080'}`;
const realFetch = globalThis.fetch;
const log = (s) => console.log(`${new Date().toISOString().slice(11, 19)} PUSH: ${s}`);

globalThis.fetch = async (input, init = {}) => {
  const url = String(input);
  if (url.startsWith('https://oauth2.googleapis.com/token')) return new Response(JSON.stringify({ access_token: 'owner', expires_in: 3600 }));
  if (url.startsWith('https://firestore.googleapis.com/')) {
    return realFetch(url.replace('https://firestore.googleapis.com', EMU), { ...init, headers: { ...(init.headers || {}), authorization: 'Bearer owner' } });
  }
  if (url.startsWith('https://fcm.googleapis.com/')) {
    const m = JSON.parse(init.body).message;
    log(`notification « ${m.data.type}${m.data.kind ? ' / ' + m.data.kind : ''} » envoyée au téléphone ${m.token}`);
    return new Response('{}');
  }
  throw new Error(`réseau inattendu : ${url}`);
};

const { privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
const env = { FIREBASE_PROJECT_ID: PROJECT, SERVICE_ACCOUNT: JSON.stringify({
  client_email: 'local@test', private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }) }) };

http.createServer((req, res) => {
  let raw = '';
  req.on('data', (c) => { raw += c; });
  req.on('end', async () => {
    try {
      const token = (req.headers.authorization || '').replace(/^Bearer\s+/i, '');
      const claims = JSON.parse(Buffer.from(token.split('.')[1] || '', 'base64url').toString() || '{}');
      const uid = claims.sub || claims.user_id;
      if (!uid) { res.writeHead(401).end('{}'); return; }
      const body = JSON.parse(raw || '{}');
      const out = await handle(env, uid, body);
      log(`demande « ${body.type} » de ${uid} → ${JSON.stringify(out)}`);
      res.writeHead(200, { 'content-type': 'application/json' }).end(JSON.stringify(out));
    } catch (e) {
      log(`erreur ${e.message}`);
      res.writeHead(500).end('{}');
    }
  });
}).listen(8787, '0.0.0.0', () => log('serveur des notifications prêt (port 8787)'));
