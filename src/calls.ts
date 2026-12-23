// ─── Appels audio / vidéo (WebRTC) ──────────────────────────────────────────
// Même modèle que l'application Android (android-app/.../calls/) :
//   calls/{id} { callerId, calleeId, callerName, calleeName, groupId (dm_a_b), video,
//                status: ringing | accepted | declined | busy | missed | ended,
//                offer {type, sdp}, answer {type, sdp} | null, createdAt, answeredAt, endedAt }
// La connexion est directe entre les deux appareils (WebRTC) ; Firestore ne sert qu'à
// échanger l'offre et la réponse, qui contiennent déjà tous les chemins réseau possibles.
// L'historique (« 📞 Appel vocal · 2:31 », « manqué ») est écrit par la fonction updateCall.
import type { Hono } from 'hono'
import { Firestore, FieldValue, FirebaseError, type Doc, type FirebaseEnv } from './firebase'
import { otherOf } from './groups'
import { icon } from './ui'

type U = { uid: string; username: string; displayName: string; avatarUrl: string }
type Deps = {
  layout: (title: string, body: string, user?: any) => string
  esc: (s: string) => string
  avatar: (url: string | null | undefined, name: string, size?: number) => string
}

export const RING_MS = 45000
const MAX_SDP = 30000
const validId = (s: string) => /^[A-Za-z0-9]{1,40}$/.test(s)
const validDm = (s: string) => /^dm_[A-Za-z0-9]{1,128}_[A-Za-z0-9]{1,128}$/.test(s)
const DEFAULT_ICE = [{ urls: ['stun:stun.cloudflare.com:3478', 'stun:stun.l.google.com:19302'] }]

/** Serveurs STUN/TURN : fournis par la fonction iceServers (identifiants TURN temporaires). */
async function iceServers(env: FirebaseEnv, idToken: string) {
  // Développement avec les émulateurs : connexion locale, aucun serveur nécessaire
  if (env.FIRESTORE_EMULATOR_HOST) return { iceServers: [], turn: false }
  try {
    const res = await fetch(`https://europe-west1-${env.FIREBASE_PROJECT_ID}.cloudfunctions.net/iceServers`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${idToken}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ data: {} }),
    })
    if (!res.ok) throw new Error(String(res.status))
    const body: any = await res.json()
    if (!Array.isArray(body?.result?.iceServers)) throw new Error('format')
    return body.result
  } catch {
    return { iceServers: DEFAULT_ICE, turn: false }
  }
}

function callJson(d: Doc, me: string) {
  const x = d.data
  const created = x.createdAt instanceof Date ? x.createdAt.getTime() : 0
  return {
    id: d.id,
    role: x.callerId === me ? 'caller' : 'callee',
    status: String(x.status || ''),
    video: !!x.video,
    group_id: String(x.groupId || ''),
    other_name: String((x.callerId === me ? x.calleeName : x.callerName) || ''),
    offer: x.offer || null,
    answer: x.answer || null,
    // Sonnerie trop ancienne (appareil de l'appelant éteint) : considérée comme manquée
    stale: x.status === 'ringing' && created > 0 && Date.now() - created > RING_MS + 15000,
  }
}

async function loadCall(db: Firestore, id: string, me: string) {
  if (!validId(id)) return null
  try {
    const d = await db.get(`calls/${id}`)
    return d && (d.data.callerId === me || d.data.calleeId === me) ? d : null
  } catch (e) {
    if (e instanceof FirebaseError && e.denied) return null
    throw e
  }
}

const sdpOf = (b: any) => (b && typeof b.sdp === 'string' && b.sdp.length > 0 && b.sdp.length <= MAX_SDP
  && (b.type === 'offer' || b.type === 'answer') ? { type: b.type, sdp: b.sdp } : null)

export function registerCalls(app: Hono<any>, { layout, esc, avatar }: Deps) {
  // ── Écran d'appel (appel sortant : /call/new?dm=…&video=1 ; entrant : /call/{id}) ──
  const page = (c: any, user: U, data: Record<string, string>, otherName: string, video: boolean) => {
    const attrs = Object.entries(data).map(([k, v]) => `data-${k}="${esc(v)}"`).join(' ')
    return c.html(layout(video ? 'Appel vidéo' : 'Appel vocal', `${CALL_CSS}
      <div class="call" id="call" ${attrs} data-video="${video ? 1 : 0}" data-me="${esc(user.uid)}">
        <video id="remote" class="call-remote" autoplay playsinline ${video ? '' : 'hidden'}></video>
        <div class="call-who" id="who">
          ${avatar(null, otherName, 120)}
          <h2>${esc(otherName)}</h2>
          <p id="status" role="status" aria-live="polite">${data.mode === 'answer' ? 'Connexion…' : 'Appel en cours…'}</p>
        </div>
        <video id="local" class="call-local" autoplay playsinline muted ${video ? '' : 'hidden'}></video>
        <div class="call-bar">
          <button type="button" id="mute" class="call-btn" aria-pressed="false" aria-label="Couper le micro"><span class="ci">${icon('mic', 26)}</span><small>Micro</small></button>
          ${video ? `<button type="button" id="cam" class="call-btn" aria-pressed="false" aria-label="Couper la caméra"><span class="ci">${icon('video', 26)}</span><small>Caméra</small></button>` : ''}
          <button type="button" id="hangup" class="call-btn call-end" aria-label="Raccrocher"><span class="ci" style="transform:rotate(135deg)">${icon('phone', 26)}</span><small>Raccrocher</small></button>
        </div>
      </div>
      <script src="/static/call.js"></script>`, user))
  }

  app.get('/call/new', async (c) => {
    const user: U | null = c.get('user')
    if (!user) return c.redirect('/auth')
    const db: Firestore = c.get('db')
    const dm = c.req.query('dm') || ''
    const video = c.req.query('video') === '1'
    const g = validDm(dm) ? await db.get(`groups/${dm}`).catch(() => null) : null
    if (!g || g.data.direct !== true || !(g.data.memberIds || []).includes(user.uid)) return c.redirect('/groups')
    const other = otherOf({ memberIds: g.data.memberIds }, user.uid)
    const otherName = String((g.data.memberNames || {})[other] || 'Membre')
    return page(c, user, { mode: 'call', group: dm }, otherName, video)
  })

  app.get('/call/:id', async (c) => {
    const user: U | null = c.get('user')
    if (!user) return c.redirect('/auth')
    const d = await loadCall(c.get('db'), c.req.param('id'), user.uid)
    if (!d) return c.redirect('/groups')
    const j = callJson(d, user.uid)
    if (j.role !== 'callee' || j.status !== 'ringing' || j.stale) return c.redirect(j.group_id ? `/groups/${j.group_id}` : '/groups')
    return page(c, user, { mode: 'answer', call: d.id, group: j.group_id }, j.other_name, j.video)
  })

  // ── API ────────────────────────────────────────────────────────────────
  app.get('/api/calls/ice', async (c) => c.json(await iceServers(c.env, c.get('idToken'))))

  app.post('/api/calls', async (c) => {
    const user: U = c.get('user'), db: Firestore = c.get('db')
    const body = await c.req.json().catch(() => ({})) as any
    const dm = String(body.group_id || '')
    const offer = sdpOf(body.offer)
    if (!validDm(dm) || !offer || offer.type !== 'offer') return c.json({ error: 'Appel invalide' }, 400)
    const g = await db.get(`groups/${dm}`).catch(() => null)
    if (!g || g.data.direct !== true || !(g.data.memberIds || []).includes(user.uid)) return c.json({ error: 'Conversation introuvable' }, 404)
    const callee = otherOf({ memberIds: g.data.memberIds }, user.uid)
    const id = db.newId()
    try {
      await db.commit([db.create(`calls/${id}`, {
        callerId: user.uid, calleeId: callee, callerName: user.displayName,
        calleeName: String((g.data.memberNames || {})[callee] || ''), groupId: dm, video: !!body.video,
        status: 'ringing', offer, answer: null, createdAt: FieldValue.serverTimestamp(),
      })])
    } catch (e) {
      if (e instanceof FirebaseError && e.denied) return c.json({ error: 'Impossible d\'appeler cette personne.' }, 403)
      throw e
    }
    return c.json({ id })
  })

  app.get('/api/calls/incoming', async (c) => {
    const user: U = c.get('user'), db: Firestore = c.get('db')
    const docs = await db.query({
      collection: 'calls', where: [['calleeId', '==', user.uid], ['status', '==', 'ringing'], ['createdAt', '>', new Date(Date.now() - RING_MS)]],
      orderBy: [['createdAt', 'desc']], limit: 1,
    }).catch((): Doc[] => [])
    const d = docs[0]
    return c.json({ call: d ? { id: d.id, name: String(d.data.callerName || ''), video: !!d.data.video } : null })
  })

  app.get('/api/calls/:id', async (c) => {
    const user: U = c.get('user')
    const d = await loadCall(c.get('db'), c.req.param('id'), user.uid)
    return d ? c.json(callJson(d, user.uid)) : c.json({ error: 'Appel introuvable' }, 404)
  })

  app.post('/api/calls/:id/answer', async (c) => {
    const user: U = c.get('user'), db: Firestore = c.get('db')
    const d = await loadCall(db, c.req.param('id'), user.uid)
    const answer = sdpOf(await c.req.json().catch(() => ({})))
    if (!d || d.data.calleeId !== user.uid || !answer || answer.type !== 'answer') return c.json({ ok: false }, 400)
    if (d.data.status !== 'ringing') return c.json({ ok: false, status: d.data.status }, 409)
    await db.commit([db.update(`calls/${d.id}`, { status: 'accepted', answer, answeredAt: FieldValue.serverTimestamp() })])
    return c.json({ ok: true })
  })

  // Raccrocher / refuser / annuler / sans réponse (statut final choisi selon l'état de l'appel)
  app.post('/api/calls/:id/hangup', async (c) => {
    const user: U = c.get('user'), db: Firestore = c.get('db')
    const d = await loadCall(db, c.req.param('id'), user.uid)
    if (!d) return c.json({ ok: false }, 404)
    const body = await c.req.json().catch(() => ({})) as any
    const s = d.data.status
    let status: string | null = null
    if (s === 'accepted') status = 'ended'
    else if (s === 'ringing') {
      if (d.data.calleeId === user.uid) status = body.reason === 'busy' ? 'busy' : 'declined'
      else status = body.reason === 'timeout' ? 'missed' : 'ended'
    }
    if (status) await db.commit([db.update(`calls/${d.id}`, { status, endedAt: FieldValue.serverTimestamp() })]).catch(() => {})
    return c.json({ ok: true, status: status || s })
  })
}

const CALL_CSS = `<style>
.call{position:fixed;inset:0;z-index:1000;background:#1c1c1a;color:#fff;display:flex;flex-direction:column;align-items:center;justify-content:center}
.call-remote{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;background:#000}
.call-who{position:relative;text-align:center;display:flex;flex-direction:column;align-items:center;gap:8px;padding:24px;text-shadow:0 1px 4px rgba(0,0,0,.6)}
.call-who h2{font-size:26px;margin-top:8px}
.call-who p{color:#c9ccc5;font-size:16px;font-variant-numeric:tabular-nums}
.call.connected.video .call-who{position:absolute;top:16px;left:0;right:0;padding:8px}
.call.connected.video .call-who > :first-child{display:none!important}
.call-local{position:absolute;right:12px;bottom:120px;width:110px;height:160px;object-fit:cover;border-radius:12px;background:#222;border:2px solid rgba(255,255,255,.4);transform:scaleX(-1)}
.call-bar{position:absolute;bottom:0;left:0;right:0;display:flex;justify-content:center;gap:22px;padding:20px 16px calc(20px + env(safe-area-inset-bottom));background:linear-gradient(transparent,rgba(0,0,0,.7))}
.call-btn{width:68px;height:68px;border-radius:50%;background:rgba(255,255,255,.18);color:#fff;padding:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:3px;border:none;cursor:pointer}
.call-btn .ci{display:flex}
.call-btn small{font-size:10px;font-weight:600}
.call-btn[aria-pressed=true]{background:#fff;color:#1c1c1a}
.call-end{background:#c4342d}
.call-end:hover{background:#a52a24}
.incoming{position:fixed;left:50%;top:16px;transform:translateX(-50%);z-index:1100;width:min(94vw,420px);background:#0b141a;color:#fff;border-radius:18px;padding:16px;box-shadow:0 8px 30px rgba(0,0,0,.4);display:flex;align-items:center;gap:12px}
.incoming .in-text{flex:1;min-width:0}
.incoming b{display:block;font-size:17px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.incoming small{color:#d1d7db}
.incoming button{width:52px;height:52px;border-radius:50%;border:none;font-size:22px;cursor:pointer;color:#fff}
.in-accept{background:#25d366}
.in-decline{background:#e53935}
</style>`
