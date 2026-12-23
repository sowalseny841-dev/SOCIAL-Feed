// ─── Groupes de discussion ──────────────────────────────────────────────────
// Mêmes groupes que l'application Android (Firestore) : un groupe créé sur le
// téléphone apparaît sur le site, et inversement. Rejoindre avec un code lisible
// (ABCD-2345) ou un lien /g/ABCD2345, réponses, épinglage, mode annonces, non-lus.
//
// Structure (identique à GroupRepository.kt) :
//   groups/{id}                nom, emoji, membres, admins, dernier message, non-lus
//   groups/{id}/messages/{id}  messages (texte ou système)
//   invites/{code}             code d'invitation -> groupe (lisible seulement si on connaît le code)

import { icon } from './ui'
import type { Hono } from 'hono'
import { Firestore, FieldValue, FirebaseError, Storage, MEDIA_TYPES, MAX_IMAGE_BYTES, MAX_AUDIO_BYTES, baseType, type Doc, type Write } from './firebase'

type PageUser = { uid: string; username: string; displayName: string; avatarUrl: string }
type Deps = {
  layout: (title: string, body: string, user?: { username: string; displayName: string; avatarUrl: string }) => string
  esc: (s: string) => string
  avatar: (url: string | null, name: string, size?: number) => string
  ago: (d: Date | string | null | undefined) => string
}

export const GROUP_EMOJIS = ['💬', '👨‍👩‍👧', '⚽', '🎓', '💼', '🎉', '🙏', '🏘️', '🎮', '🎵', '🍲', '✈️']
const MAX_MEMBERS = 256 // limite des règles Firestore
const MAX_MSG = 2000

// ── Codes d'invitation (identiques à InviteCodes.kt) ───────────────────────
const CODE_ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'
function newInviteCode(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(8)), b => CODE_ALPHABET[b % CODE_ALPHABET.length]).join('')
}
/** "abcd-2345", "ABCD2345", un message collé… -> "ABCD2345" ou null */
export function extractCode(text: string): string | null {
  const m = /([A-HJ-KM-NP-Z2-9]{4})-?([A-HJ-KM-NP-Z2-9]{4})/.exec(String(text || '').toUpperCase())
  return m ? m[1] + m[2] : null
}
const prettyCode = (c: string) => c.length === 8 ? `${c.slice(0, 4)}-${c.slice(4)}` : c

// ── Modèle ─────────────────────────────────────────────────────────────────
type Group = {
  id: string; name: string; emoji: string; description: string; inviteCode: string; ownerId: string
  adminIds: string[]; memberIds: string[]; memberNames: Record<string, string>; onlyAdminsPost: boolean
  pinned: { id: string; name: string; text: string } | null
  lastMessage: { text: string; senderId: string; senderName: string; system: boolean; at: Date | null } | null
  unread: Record<string, number>; mutedBy: string[]; updatedAt: Date | null
  /** Conversation privée à deux (id dm_{a}_{b}) */
  direct: boolean
}
function toGroup(d: Doc): Group {
  const x = d.data
  return {
    id: d.id, name: String(x.name || 'Groupe'), emoji: String(x.emoji || '💬'), description: String(x.description || ''),
    inviteCode: String(x.inviteCode || ''), ownerId: String(x.ownerId || ''),
    adminIds: x.adminIds || [], memberIds: x.memberIds || [], memberNames: x.memberNames || {},
    onlyAdminsPost: !!x.onlyAdminsPost, pinned: x.pinned && x.pinned.id ? x.pinned : null,
    lastMessage: x.lastMessage || null, unread: x.unread || {}, mutedBy: x.mutedBy || [],
    updatedAt: x.updatedAt instanceof Date ? x.updatedAt : null,
    direct: x.direct === true,
  }
}
/** Conversation privée : l'autre personne. */
export const otherOf = (g: { memberIds: string[] }, me: string) => g.memberIds.find(u => u !== me) || me
const titleOf = (g: Group, me: string) => g.direct ? (g.memberNames[otherOf(g, me)] || 'Message privé') : g.name
/** Identifiant de la conversation privée entre deux personnes (le même sur l'appli Android). */
export const directId = (a: string, b: string) => 'dm_' + [a, b].sort().join('_')
const validGroupId = (id: string) => /^[A-Za-z0-9]{1,40}$/.test(id) || /^dm_[A-Za-z0-9]{1,128}_[A-Za-z0-9]{1,128}$/.test(id)
const isAdmin = (g: Group, uid: string) => g.adminIds.includes(uid)
const canPost = (g: Group, uid: string) => !g.onlyAdminsPost || isAdmin(g, uid)
const nameOf = (g: Group, uid: string) => g.memberNames[uid] || 'Membre'

/** Texte d'aperçu d'un message (citation, épinglé, dernier message, notification). */
function previewOf(m: any): string {
  const text = String(m.text || '').trim()
  if (m.type === 'image') return text ? '📷 ' + text : '📷 Photo'
  if (m.type === 'audio') return '🎤 Message vocal'
  return text
}
function lastMessage(text: string, me: PageUser, system: boolean) {
  return { text: text.slice(0, 200), senderId: me.uid, senderName: me.displayName, system, at: new Date() }
}
function systemMessage(db: Firestore, gid: string, me: PageUser, text: string): Write {
  return db.create(`groups/${gid}/messages/${db.newId()}`, {
    senderId: me.uid, senderName: me.displayName, text, system: true, deleted: false, createdAt: FieldValue.serverTimestamp(),
  })
}

/** Le groupe si je suis membre, sinon null (la lecture est réservée aux membres). */
async function loadGroup(db: Firestore, gid: string, uid: string): Promise<Group | null> {
  if (!validGroupId(gid)) return null
  try {
    const d = await db.get(`groups/${gid}`)
    const g = d && toGroup(d)
    return g && g.memberIds.includes(uid) ? g : null
  } catch (e) {
    if (e instanceof FirebaseError && e.denied) return null
    throw e
  }
}

async function myGroups(db: Firestore, uid: string): Promise<Group[]> {
  const docs = await db.query({ collection: 'groups', where: [['memberIds', 'array-contains', uid]] })
  // Tri côté serveur web : pas d'index composite nécessaire
  return docs.map(toGroup).sort((a, b) => (b.updatedAt?.getTime() || 0) - (a.updatedAt?.getTime() || 0))
}

// ── Actions (mêmes écritures que GroupRepository.kt) ───────────────────────

async function addMembers(db: Firestore, g: Group, me: PageUser, users: { uid: string; displayName: string }[]) {
  const fresh = users.filter(u => !g.memberIds.includes(u.uid))
  if (!fresh.length) return
  const sys = `${me.displayName} a ajouté ${fresh.map(u => u.displayName).join(', ')}`
  const update: Record<string, any> = {
    memberIds: FieldValue.arrayUnion(...fresh.map(u => u.uid)),
    lastMessage: lastMessage(sys, me, true),
    updatedAt: FieldValue.serverTimestamp(),
  }
  for (const u of fresh) { update[`memberNames.${u.uid}`] = u.displayName; update[`unread.${u.uid}`] = 0 }
  await db.commit([db.update(`groups/${g.id}`, update), systemMessage(db, g.id, me, sys)])
}

async function deleteGroup(db: Firestore, g: Group) {
  // Firestore ne supprime pas les sous-collections : messages effacés par lots de 400
  for (let guard = 0; guard < 25; guard++) {
    const msgs = await db.query({ collection: 'messages', parent: `groups/${g.id}`, limit: 400 })
    if (!msgs.length) break
    await db.commit(msgs.map(m => db.delete(m.path)))
  }
  await db.commit([db.delete(`invites/${g.inviteCode}`), db.delete(`groups/${g.id}`)])
}

async function leaveGroup(db: Firestore, g: Group, me: PageUser) {
  const others = g.memberIds.filter(u => u !== me.uid)
  if (!others.length) return deleteGroup(db, g)
  const sys = `${me.displayName} a quitté le groupe`
  const update: Record<string, any> = {
    memberIds: FieldValue.arrayRemove(me.uid),
    adminIds: FieldValue.arrayRemove(me.uid),
    [`memberNames.${me.uid}`]: FieldValue.delete(),
    [`unread.${me.uid}`]: FieldValue.delete(),
    mutedBy: FieldValue.arrayRemove(me.uid),
    lastMessage: lastMessage(sys, me, true),
    updatedAt: FieldValue.serverTimestamp(),
  }
  // Le groupe ne reste jamais sans administrateur : le membre le plus ancien est promu
  const remainingAdmins = g.adminIds.filter(u => u !== me.uid)
  const successor = remainingAdmins[0] || others[0]
  if (!remainingAdmins.length) update.adminIds = [successor]
  if (g.ownerId === me.uid) update.ownerId = successor
  // Message système écrit avant de partir (accepté car on est encore membre)
  await db.commit([systemMessage(db, g.id, me, sys), db.update(`groups/${g.id}`, update)])
}

/** Suppression de compte : quitter tous ses groupes. */
export async function leaveAllGroups(db: Firestore, me: PageUser) {
  // Les conversations privées sont supprimées par la fonction serveur cleanupDeletedUser
  for (const g of await myGroups(db, me.uid)) if (!g.direct) await leaveGroup(db, g, me).catch(() => {})
}

/** Ouvre la conversation privée avec quelqu'un (la crée au premier message). */
export async function openDirect(db: Firestore, me: PageUser, otherUid: string): Promise<string> {
  const gid = directId(me.uid, otherUid)
  const existing = await db.get(`groups/${gid}`).catch(() => null)
  if (existing) return gid
  const other = await db.get(`users/${otherUid}`)
  if (!other) throw new Error('Membre introuvable')
  const ids = [me.uid, otherUid].sort()
  const names: Record<string, string> = { [me.uid]: me.displayName, [otherUid]: String(other.data.displayName || other.data.username || 'Membre') }
  await db.commit([db.create(`groups/${gid}`, {
    direct: true, name: '', emoji: '', description: '', ownerId: '', adminIds: [], memberIds: ids,
    memberNames: names, unread: { [ids[0]]: 0, [ids[1]]: 0 }, onlyAdminsPost: false,
    createdAt: FieldValue.serverTimestamp(), updatedAt: FieldValue.serverTimestamp(),
  })])
  return gid
}

// ── Format JSON des messages pour public/static/groups.js ─────────────────
function msgJson(d: Doc) {
  const m = d.data
  return {
    id: d.id,
    user_id: String(m.senderId || ''),
    system: !!m.system,
    name: String(m.senderName || ''),
    username: String(m.senderName || ''),
    content: m.deleted ? '' : String(m.text || ''),
    type: m.deleted ? 'text' : (m.type === 'image' || m.type === 'audio' ? m.type : 'text'),
    media_url: !m.deleted && typeof m.mediaUrl === 'string' && /^https?:\/\//.test(m.mediaUrl) ? m.mediaUrl : '',
    duration_ms: Number(m.durationMs || 0),
    deleted: !!m.deleted,
    created_at: (m.createdAt instanceof Date ? m.createdAt : new Date()).toISOString(),
    reply: m.replyTo && m.replyTo.id ? { id: m.replyTo.id, name: m.replyTo.name || '', content: m.replyTo.text || '' } : null,
  }
}

export function registerGroups(app: Hono<any>, { layout, esc, avatar, ago }: Deps) {
  const needLogin = (c: any, next: string) => c.redirect('/auth?next=' + encodeURIComponent(next))

  // ── Liste des groupes ────────────────────────────────────────────────────
  app.get('/groups', async (c) => {
    const user: PageUser | null = c.get('user')
    if (!user) return needLogin(c, '/groups')
    const groups = await myGroups(c.get('db'), user.uid)
    const err = c.req.query('error') || ''

    const items = groups.map(g => {
      const lm = g.lastMessage
      const unread = Number(g.unread[user.uid] || 0)
      const who = !lm || lm.system ? '' : (lm.senderId === user.uid ? 'Vous : ' : (lm.senderName ? lm.senderName.split(' ')[0] + ' : ' : ''))
      const preview = !lm ? 'Pas encore de message' : (g.direct && who !== 'Vous : ' ? '' : who) + (lm.text || 'Message supprimé')
      const muted = g.mutedBy.includes(user.uid)
      const title = titleOf(g, user.uid)
      return `
      <a href="/groups/${g.id}" class="g-row" data-name="${esc(title.toLowerCase())}">
        ${g.direct ? `<div class="g-emoji g-dm">${avatar(null, title, 48)}</div>` : `<div class="g-emoji">${esc(g.emoji)}</div>`}
        <div class="g-main">
          <div class="g-top"><span class="g-name">${esc(title)}${muted ? ` <span class="g-muted" title="Notifications coupées">${icon('bell-off', 14)}</span>` : ''}</span><span class="g-time ${unread ? 'g-time-new' : ''}">${lm?.at ? ago(lm.at) : ''}</span></div>
          <div class="g-bottom"><span class="g-preview">${esc(preview.length > 70 ? preview.slice(0, 70) + '…' : preview)}</span>${unread ? `<span class="g-badge">${unread > 99 ? '99+' : unread}</span>` : ''}</div>
        </div>
      </a>`
    }).join('')

    const joinForm = `
      <form method="POST" action="/api/groups/join" class="join-form" data-nospin>
        <label for="join-code">${icon('key', 17)} Rejoindre un groupe avec un code</label>
        <div style="display:flex;gap:8px">
          <input id="join-code" name="code" required placeholder="ABCD-2345" autocomplete="off" class="code-input" style="flex:1;min-width:0">
          <button type="submit" class="btn-secondary">Rejoindre</button>
        </div>
      </form>`

    const empty = `
      <div class="card empty">
        ${icon('chat', 36)}
        <h3 style="margin:4px 0 6px;color:var(--ink)">Aucune discussion</h3>
        <p style="font-size:14px;margin-bottom:18px">Écrivez à quelqu'un, ou créez un groupe pour la famille, les amis ou l'équipe. On invite avec un code ou un lien, sans numéro de téléphone.</p>
        <div style="display:flex;gap:8px;justify-content:center;flex-wrap:wrap">
          <a href="/messages/new" class="g-cta g-cta-soft">${icon('compose', 17)} Nouveau message</a>
          <a href="/groups/new" class="g-cta">${icon('plus', 17)} Créer un groupe</a>
        </div>
      </div>`

    const html = `
    ${GROUP_CSS}
    <div class="container">
      <div class="page-head">
        <h1>Discussions</h1>
        <div style="display:flex;gap:6px">
          <a href="/messages/new" class="g-cta g-cta-soft" title="Nouveau message privé">${icon('compose', 17)}<span>Message</span></a>
          <a href="/groups/new" class="g-cta" title="Créer un groupe">${icon('plus', 17)}<span>Groupe</span></a>
        </div>
      </div>
      ${err ? `<div class="error">${esc(err)}</div>` : ''}
      ${groups.length ? `
      <div class="search-box">${icon('search', 18)}<input id="g-search" type="search" placeholder="Rechercher" aria-label="Rechercher une discussion"></div>
      <div class="card" style="padding:4px 0" id="g-list">${items}</div>
      <script>
        document.getElementById('g-search').addEventListener('input',function(e){
          var q=e.target.value.toLowerCase().trim();
          document.querySelectorAll('#g-list .g-row').forEach(function(r){r.style.display=r.dataset.name.indexOf(q)>=0?'':'none'});
        });
      </script>` : empty}
      ${joinForm}
    </div>`
    return c.html(layout('Discussions', html, user))
  })

  // ── Message privé : choisir la personne ──────────────────────────────────
  app.get('/messages/new', async (c) => {
    const user: PageUser | null = c.get('user')
    if (!user) return needLogin(c, '/messages/new')
    const html = `
    ${GROUP_CSS}
    <div class="container" style="max-width:560px">
      <a href="/groups" class="btn-ghost" style="margin:0 0 8px -8px">${icon('back', 18)} Discussions</a>
      <div class="card" style="padding:20px">
        <h2 style="margin-bottom:6px">Nouveau message</h2>
        <p class="muted" style="font-size:14px;margin-bottom:12px">Conversation privée : seule cette personne lira vos messages. Vous pourrez aussi l'appeler.</p>
        <input id="dm-q" type="search" placeholder="Nom d'utilisateur, ex. moussa" autocomplete="off" autocapitalize="none" autofocus aria-label="Nom d'utilisateur">
        <div id="dm-results" class="member-results" style="margin-top:8px"></div>
      </div>
    </div>
    <script>
    (function(){
      var q=document.getElementById('dm-q'), out=document.getElementById('dm-results'), t;
      q.addEventListener('input',function(){
        clearTimeout(t);
        t=setTimeout(function(){
          var v=q.value.trim().replace(/^@/,'').toLowerCase();
          if(!v){out.innerHTML='';return}
          fetch('/api/groups/user-search?q='+encodeURIComponent(v)).then(function(r){return r.json()}).then(function(d){
            out.innerHTML='';
            if(!d.users.length){out.textContent='Aucun membre trouvé';return}
            d.users.forEach(function(u){
              var f=document.createElement('form'); f.method='POST'; f.action='/api/dm/'+encodeURIComponent(u.id);
              var b=document.createElement('button'); b.type='submit'; b.className='member-result';
              var n=document.createElement('b'); n.textContent=u.display_name; var h=document.createElement('small'); h.textContent='@'+u.username;
              b.appendChild(n); b.appendChild(h); f.appendChild(b); out.appendChild(f);
            });
          });
        },200);
      });
    })();
    </script>`
    return c.html(layout('Nouveau message', html, user))
  })

  app.post('/api/dm/:uid', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const other = c.req.param('uid')
    if (!/^[A-Za-z0-9]{1,128}$/.test(other) || other === user.uid) return c.redirect('/groups')
    try {
      return c.redirect(`/groups/${await openDirect(db, user, other)}`)
    } catch (e) {
      if (e instanceof FirebaseError && e.denied) return c.redirect('/groups?error=' + encodeURIComponent('Impossible d\'écrire à ce membre.'))
      if (e instanceof Error && e.message === 'Membre introuvable') return c.redirect('/groups?error=' + encodeURIComponent('Membre introuvable.'))
      throw e
    }
  })

  // ── Création ─────────────────────────────────────────────────────────────
  app.get('/groups/new', async (c) => {
    const user: PageUser | null = c.get('user')
    if (!user) return needLogin(c, '/groups/new')
    const err = c.req.query('error') || ''
    const emojis = GROUP_EMOJIS.map((e, i) => `
      <label class="emoji-pick"><input type="radio" name="emoji" value="${e}" ${i === 0 ? 'checked' : ''}><span>${e}</span></label>`).join('')
    const html = `
    ${GROUP_CSS}
    <div class="container" style="max-width:560px">
      <a href="/groups" class="btn-ghost" style="margin:0 0 8px -8px">${icon('back', 18)} Discussions</a>
      <div class="card" style="padding:20px">
        <h2 style="margin-bottom:16px">Nouveau groupe</h2>
        ${err ? `<div class="error">${esc(err)}</div>` : ''}
        <form method="POST" action="/api/groups">
          <label class="g-label" for="g-name">Nom du groupe</label>
          <input id="g-name" name="name" required maxlength="50" placeholder="ex. Famille Diallo, Foot du dimanche" style="margin-bottom:14px" autofocus>
          <label class="g-label">Icône</label>
          <div class="emoji-grid">${emojis}</div>
          <label class="g-label" for="g-desc">Description <span style="font-weight:400;color:var(--muted)">(facultatif)</span></label>
          <input id="g-desc" name="description" maxlength="200" style="margin-bottom:16px">
          <label class="g-label">Membres <span style="font-weight:400;color:var(--muted)">(facultatif)</span></label>
          <div id="chips" class="chips"></div>
          <input id="member-q" type="search" placeholder="Nom d'utilisateur" autocomplete="off" autocapitalize="none" aria-label="Ajouter un membre par nom d'utilisateur">
          <div id="member-results" class="member-results"></div>
          <p style="font-size:13px;color:var(--muted);margin:10px 0 20px">Après la création, vous aurez un code et un lien d'invitation à envoyer par WhatsApp, SMS ou e-mail. Le code marche aussi dans l'application Android.</p>
          <button type="submit" class="btn-primary">Créer le groupe</button>
        </form>
      </div>
    </div>
    <script>SFGroups.memberPicker()</script>`
    return c.html(layout('Nouveau groupe', html, user))
  })

  // Recherche par début de nom d'utilisateur (comme l'application Android)
  app.get('/api/groups/user-search', async (c) => {
    const user: PageUser = c.get('user')
    const q = (c.req.query('q') || '').trim().replace(/^@/, '').toLowerCase()
    if (!/^[a-z0-9_]{1,30}$/.test(q)) return c.json({ users: [] })
    const docs: Doc[] = await (c.get('db') as Firestore).query({
      collection: 'users', where: [['username', '>=', q], ['username', '<=', q + '\uf8ff']], orderBy: [['username', 'asc']], limit: 9,
    })
    return c.json({
      users: docs.filter(d => d.id !== user.uid).slice(0, 8)
        .map(d => ({ id: d.id, username: String(d.data.username || ''), display_name: String(d.data.displayName || d.data.username || '') })),
    })
  })

  /** Membres choisis dans le sélecteur : uid -> nom affiché (lu dans leur profil). */
  async function pickedUsers(db: Firestore, raw: unknown, exclude: string) {
    const list = raw == null ? [] : Array.isArray(raw) ? raw : [raw]
    const ids = [...new Set(list.map(String).filter(s => /^[A-Za-z0-9]{1,128}$/.test(s) && s !== exclude))].slice(0, 50)
    const docs = await db.getAll(ids.map(id => `users/${id}`))
    return docs.filter((d): d is Doc => !!d).map(d => ({ uid: d.id, displayName: String(d.data.displayName || d.data.username || 'Membre') }))
  }

  app.post('/api/groups', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const body = await c.req.parseBody({ all: true })
    const name = String(body.name || '').trim()
    const description = String(body.description || '').trim().slice(0, 200)
    const emoji = GROUP_EMOJIS.includes(String(body.emoji)) ? String(body.emoji) : '💬'
    if (!name || name.length > 50) return c.redirect('/groups/new?error=' + encodeURIComponent('Le nom est requis (50 caractères max)'))

    const gid = db.newId(), code = newInviteCode()
    const sys = `${user.displayName} a créé le groupe « ${name} »`
    await db.commit([
      db.create(`groups/${gid}`, {
        name, emoji, description, inviteCode: code, ownerId: user.uid,
        adminIds: [user.uid], memberIds: [user.uid], memberNames: { [user.uid]: user.displayName },
        onlyAdminsPost: false, unread: { [user.uid]: 0 }, lastMessage: lastMessage(sys, user, true),
        createdAt: FieldValue.serverTimestamp(), updatedAt: FieldValue.serverTimestamp(),
      }),
      db.create(`invites/${code}`, { groupId: gid, name, emoji, createdBy: user.uid }),
      systemMessage(db, gid, user, sys),
    ])
    const members = await pickedUsers(db, body.members, user.uid)
    if (members.length) {
      const g = await loadGroup(db, gid, user.uid)
      if (g) await addMembers(db, g, user, members)
    }
    return c.redirect(`/groups/${gid}/info?created=1`)
  })

  // ── Rejoindre par code ou par lien ───────────────────────────────────────
  app.get('/g/:code', async (c) => {
    const user: PageUser | null = c.get('user')
    const code = extractCode(c.req.param('code'))
    if (!user) return needLogin(c, `/g/${code || ''}`)
    const db: Firestore = c.get('db')
    const inv = code ? await db.get(`invites/${code}`) : null
    if (!inv) return c.html(layout('Lien invalide', `<div class="container empty" style="padding-top:72px">${icon('link', 36)}<h2 style="margin:4px 0 8px;color:var(--ink)">Ce lien d'invitation n'est plus valide</h2><p>Demandez un nouveau code à un membre du groupe.</p></div>`, user), 404)
    const gid = String(inv.data.groupId || '')
    if (await loadGroup(db, gid, user.uid)) return c.redirect(`/groups/${gid}`)

    const html = `
    <div class="container" style="max-width:420px;padding-top:40px">
      <div class="card" style="text-align:center;padding:32px 24px">
        <div class="g-emoji" style="margin:0 auto;width:72px;height:72px;font-size:36px">${esc(inv.data.emoji || '💬')}</div>
        <p style="color:var(--muted);font-size:14px;margin-top:12px">Vous êtes invité(e) à rejoindre</p>
        <h2 style="margin:4px 0 6px">${esc(inv.data.name || 'Groupe')}</h2>
        <p style="color:var(--muted);font-size:13px;margin-bottom:24px">Code ${esc(prettyCode(code!))}</p>
        <form method="POST" action="/api/groups/join"><input type="hidden" name="code" value="${esc(code!)}"><button class="btn-primary" type="submit">Rejoindre le groupe</button></form>
      </div>
    </div>`
    return c.html(layout(`Rejoindre ${inv.data.name || 'un groupe'}`, html, user))
  })

  app.post('/api/groups/join', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const body = await c.req.parseBody()
    const code = extractCode(String(body.code || ''))
    const fail = (m: string) => c.redirect('/groups?error=' + encodeURIComponent(m))
    if (!code) return fail('Code invalide. Il ressemble à ABCD-2345.')
    const inv = await db.get(`invites/${code}`)
    if (!inv) return fail('Ce code n\'existe pas ou a été remplacé. Demandez un nouveau code.')
    const gid = String(inv.data.groupId || '')
    if (await loadGroup(db, gid, user.uid)) return c.redirect(`/groups/${gid}`)
    const sys = `${user.displayName} a rejoint le groupe avec le code d'invitation`
    try {
      await db.commit([
        db.update(`groups/${gid}`, {
          memberIds: FieldValue.arrayUnion(user.uid),
          [`memberNames.${user.uid}`]: user.displayName,
          [`unread.${user.uid}`]: 0,
          joinCode: code,
          lastMessage: lastMessage(sys, user, true),
          updatedAt: FieldValue.serverTimestamp(),
        }),
        systemMessage(db, gid, user, sys),
      ])
    } catch (e) {
      if (e instanceof FirebaseError && (e.denied || e.status === 404)) return fail('Impossible de rejoindre ce groupe (complet ou code remplacé).')
      throw e
    }
    return c.redirect(`/groups/${gid}`)
  })

  // ── Discussion ───────────────────────────────────────────────────────────
  app.get('/groups/:id', async (c) => {
    const user: PageUser | null = c.get('user')
    if (!user) return needLogin(c, '/groups')
    const g = await loadGroup(c.get('db'), c.req.param('id'), user.uid)
    if (!g) return c.redirect('/groups')
    const admin = isAdmin(g, user.uid)
    const n = g.memberIds.length

    const composer = canPost(g, user.uid) ? `
      <div id="reply-bar" class="reply-bar" hidden>
        <div class="reply-quote"><b id="reply-name"></b><span id="reply-text"></span></div>
        <button type="button" id="reply-cancel" aria-label="Annuler la réponse">${icon('x', 18)}</button>
      </div>
      <div id="upload-status" class="upload-status" hidden></div>
      <div id="rec-bar" class="rec-bar" hidden>
        <button type="button" id="rec-cancel" class="rec-cancel" aria-label="Annuler l'enregistrement">${icon('trash', 20)}</button>
        <span class="rec-dot" aria-hidden="true"></span><b id="rec-time">0:00</b>
        <span class="rec-hint">Enregistrement en cours</span>
        <button type="button" id="rec-send" class="rec-send" aria-label="Envoyer le message vocal">${icon('send', 20)}</button>
      </div>
      <form id="composer" class="composer" data-nospin>
        <label class="c-icon" title="Envoyer une photo" aria-label="Envoyer une photo">${icon('image', 22)}<input type="file" id="photo-input" accept="image/*" hidden></label>
        <textarea id="msg-input" rows="1" maxlength="${MAX_MSG}" placeholder="Écrire un message…" aria-label="Message"></textarea>
        <button type="button" id="mic-btn" aria-label="Enregistrer un message vocal" title="Message vocal">${icon('mic', 21)}</button>
        <button type="submit" id="send-btn" aria-label="Envoyer" hidden>${icon('send', 20)}</button>
      </form>
      <div id="photo-modal" class="photo-modal" hidden role="dialog" aria-label="Envoyer une photo">
        <div class="photo-box">
          <img id="photo-preview" alt="Photo à envoyer">
          <div class="photo-row">
            <input id="photo-caption" maxlength="${MAX_MSG}" placeholder="Ajouter une légende…" aria-label="Légende">
            <button type="button" id="photo-send" aria-label="Envoyer la photo">${icon('send', 20)}</button>
          </div>
          <button type="button" id="photo-cancel" class="photo-cancel" aria-label="Annuler">${icon('x', 18)}</button>
        </div>
      </div>`
      : `<div class="composer-locked">${icon('lock', 15)} Seuls les administrateurs peuvent écrire dans ce groupe</div>`

    const title = titleOf(g, user.uid)
    const head = g.direct ? `
      <header class="chat-head">
        <a href="/groups" class="chat-back" aria-label="Retour aux discussions">${icon('back', 24)}</a>
        <a href="/groups/${g.id}/info" class="chat-title">
          <span class="g-emoji g-emoji-sm g-dm">${avatar(null, title, 36)}</span>
          <span><b>${esc(title)}</b><small>Voir le profil</small></span>
        </a>
        <a href="/call/new?dm=${g.id}&video=0" class="chat-call" title="Appel vocal" aria-label="Appel vocal">${icon('phone', 20)}</a>
        <a href="/call/new?dm=${g.id}&video=1" class="chat-call" title="Appel vidéo" aria-label="Appel vidéo">${icon('video', 21)}</a>
      </header>` : `
      <header class="chat-head">
        <a href="/groups" class="chat-back" aria-label="Retour aux discussions">${icon('back', 24)}</a>
        <a href="/groups/${g.id}/info" class="chat-title">
          <span class="g-emoji g-emoji-sm">${esc(g.emoji)}</span>
          <span><b>${esc(g.name)}</b><small>${n} membre${n > 1 ? 's' : ''}</small></span>
        </a>
        <button type="button" class="chat-invite" id="invite-btn" data-link="/g/${esc(g.inviteCode)}" title="Inviter des personnes" aria-label="Inviter des personnes">${icon('user-plus', 20)}</button>
      </header>`
    const html = `
    ${GROUP_CSS}
    <div class="chat" id="chat" data-group="${g.id}" data-me="${esc(user.uid)}" data-admin="${admin ? 1 : 0}">
      ${head}
      <div id="pinned" class="pinned" hidden>
        ${icon('pin', 16)}<button type="button" id="pinned-text" class="pinned-text"></button>
        ${admin ? `<button type="button" id="unpin" aria-label="Désépingler">${icon('x', 16)}</button>` : ''}
      </div>
      <div id="msgs" class="msgs" aria-live="polite">
        <button type="button" id="load-older" class="load-older" hidden>Charger les messages précédents</button>
      </div>
      <button type="button" id="to-bottom" class="to-bottom" hidden>Nouveaux messages</button>
      ${composer}
    </div>
    <script src="/static/media.js"></script>
    <script>SFGroups.chat()</script>`
    return c.html(layout(title, html, user))
  })

  // Messages (JSON) : ?after=DATE ISO (nouveaux), ?before=DATE ISO (anciens), sinon les 50 derniers.
  // Remet aussi mon compteur de non-lus à zéro (la discussion est affichée).
  app.get('/api/groups/:id/messages', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g) return c.json({ error: 'Pas membre' }, 403)
    const parse = (s?: string) => { const d = s ? new Date(s) : null; return d && !isNaN(d.getTime()) ? d : null }
    const after = parse(c.req.query('after')), before = parse(c.req.query('before'))
    let docs: Doc[]
    if (after) {
      docs = await db.query({ collection: 'messages', parent: `groups/${g.id}`, where: [['createdAt', '>=', after]], orderBy: [['createdAt', 'asc']], limit: 100 })
    } else {
      docs = (await db.query({
        collection: 'messages', parent: `groups/${g.id}`,
        where: before ? [['createdAt', '<', before]] : [], orderBy: [['createdAt', 'desc']], limit: 50,
      })).reverse()
    }
    if (Number(g.unread[user.uid] || 0) > 0) {
      await db.commit([db.update(`groups/${g.id}`, { [`unread.${user.uid}`]: 0 })]).catch(() => {})
    }
    const pinned = g.pinned ? { id: g.pinned.id, name: g.pinned.name || '', content: g.pinned.text || '' } : null
    return c.json({ messages: docs.map(msgJson), pinned, has_more: !after && docs.length === 50 })
  })

  /** Écrit un message (texte, photo ou vocal) avec les mêmes champs que GroupRepository.kt. */
  async function writeMessage(db: Firestore, g: Group, user: PageUser, mid: string, text: string, replyId: unknown, media: Record<string, any> = {}) {
    let replyTo: any = null
    if (typeof replyId === 'string' && /^[A-Za-z0-9]{1,40}$/.test(replyId)) {
      const r = await db.get(`groups/${g.id}/messages/${replyId}`)
      if (r && !r.data.deleted && !r.data.system) replyTo = { id: r.id, name: String(r.data.senderName || ''), text: previewOf(r.data).slice(0, 200) }
    }
    const update: Record<string, any> = {
      lastMessage: lastMessage(previewOf({ text, ...media }), user, false),
      updatedAt: FieldValue.serverTimestamp(),
      [`unread.${user.uid}`]: 0,
    }
    for (const m of g.memberIds) if (m !== user.uid) update[`unread.${m}`] = FieldValue.increment(1)
    await db.commit([
      db.create(`groups/${g.id}/messages/${mid}`, {
        senderId: user.uid, senderName: user.displayName, text, system: false, deleted: false, replyTo,
        ...media,
        createdAt: FieldValue.serverTimestamp(),
      }),
      db.update(`groups/${g.id}`, update),
    ])
    const saved = await db.get(`groups/${g.id}/messages/${mid}`)
    return msgJson(saved!)
  }

  app.post('/api/groups/:id/messages', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g) return c.json({ error: 'Pas membre' }, 403)
    if (!canPost(g, user.uid)) return c.json({ error: 'Seuls les administrateurs peuvent écrire' }, 403)
    const body = await c.req.json().catch(() => ({})) as any
    const text = String(body.content || '').trim()
    if (!text || text.length > MAX_MSG) return c.json({ error: 'Message vide ou trop long' }, 400)
    try {
      return c.json({ message: await writeMessage(db, g, user, db.newId(), text, body.reply_to_id) })
    } catch (e) {
      if (g.direct && e instanceof FirebaseError && e.denied) return c.json({ error: 'Cette personne ne reçoit pas vos messages.' }, 403)
      throw e
    }
  })

  // Photo ou message vocal (formulaire multipart : file, kind, caption, duration_ms, reply_to_id)
  app.post('/api/groups/:id/media', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g) return c.json({ error: 'Pas membre' }, 403)
    if (!canPost(g, user.uid)) return c.json({ error: 'Seuls les administrateurs peuvent écrire' }, 403)
    const form = await c.req.parseBody().catch(() => ({} as Record<string, any>))
    const file = form['file']
    if (!file || typeof file === 'string') return c.json({ error: 'Fichier manquant' }, 400)
    const kind = form['kind'] === 'audio' ? 'audio' : 'image'
    const type = baseType((file as File).type)
    const ext = MEDIA_TYPES[type]
    if (!ext || !type.startsWith(kind === 'audio' ? 'audio/' : 'image/')) return c.json({ error: 'Format non pris en charge' }, 400)
    const size = (file as File).size
    if (!size || size > (kind === 'audio' ? MAX_AUDIO_BYTES : MAX_IMAGE_BYTES)) return c.json({ error: 'Fichier trop lourd' }, 400)
    const caption = kind === 'image' ? String(form['caption'] || '').trim().slice(0, MAX_MSG) : ''
    const mid = db.newId()
    const path = `groups/${g.id}/${user.uid}/${mid}.${ext}`
    const storage = new Storage(c.env, c.get('idToken'))
    const url = await storage.upload(path, await (file as File).arrayBuffer(), type)
    const media: Record<string, any> = { type: kind, mediaUrl: url, mediaPath: path }
    if (kind === 'audio') media.durationMs = Math.max(0, Math.min(600000, Math.round(Number(form['duration_ms']) || 0)))
    try {
      return c.json({ message: await writeMessage(db, g, user, mid, caption, form['reply_to_id'], media) })
    } catch (e) {
      await storage.remove(path)
      if (g.direct && e instanceof FirebaseError && e.denied) return c.json({ error: 'Cette personne ne reçoit pas vos messages.' }, 403)
      throw e
    }
  })

  app.post('/api/groups/:id/messages/:mid/delete', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    const mid = c.req.param('mid')
    if (!g || !/^[A-Za-z0-9]{1,40}$/.test(mid)) return c.json({ error: 'Pas membre' }, 403)
    const m = await db.get(`groups/${g.id}/messages/${mid}`)
    if (!m || m.data.system || (m.data.senderId !== user.uid && !isAdmin(g, user.uid))) return c.json({ ok: false })
    await db.commit([db.update(m.path, { deleted: true, text: '', mediaUrl: '', mediaPath: '' })])
    return c.json({ ok: true })
  })

  app.post('/api/groups/:id/read', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (g && Number(g.unread[user.uid] || 0) > 0) await db.commit([db.update(`groups/${g.id}`, { [`unread.${user.uid}`]: 0 })])
    return c.json({ ok: true })
  })

  app.post('/api/groups/:id/pin', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g || !isAdmin(g, user.uid)) return c.json({ error: 'Réservé aux administrateurs' }, 403)
    const body = await c.req.json().catch(() => ({})) as any
    let pinned: any = FieldValue.delete()
    if (typeof body.message_id === 'string' && /^[A-Za-z0-9]{1,40}$/.test(body.message_id)) {
      const m = await db.get(`groups/${g.id}/messages/${body.message_id}`)
      if (m && !m.data.deleted && !m.data.system) pinned = { id: m.id, name: String(m.data.senderName || ''), text: previewOf(m.data).slice(0, 200) }
    }
    await db.commit([db.update(`groups/${g.id}`, { pinned })])
    return c.json({ ok: true })
  })

  // Total des non-lus (badge de la barre de navigation)
  app.get('/api/groups/unread', async (c) => {
    const user: PageUser = c.get('user')
    const groups = await myGroups(c.get('db'), user.uid)
    return c.json({ unread: groups.reduce((s, g) => s + Number(g.unread[user.uid] || 0), 0) })
  })

  // ── Infos du groupe / administration ─────────────────────────────────────
  app.get('/groups/:id/info', async (c) => {
    const user: PageUser | null = c.get('user')
    if (!user) return needLogin(c, '/groups')
    const db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g) return c.redirect('/groups')
    // Conversation privée : les « infos » sont le profil de la personne
    if (g.direct) {
      const other = await db.get(`users/${otherOf(g, user.uid)}`).catch(() => null)
      return c.redirect(other?.data.username ? `/profile/${encodeURIComponent(String(other.data.username))}` : `/groups/${g.id}`)
    }
    const admin = isAdmin(g, user.uid)
    const owner = g.ownerId === user.uid
    const profiles = await db.getAll(g.memberIds.map(u => `users/${u}`))
    const members = g.memberIds.map((uid, i) => ({
      uid, name: profiles[i]?.data.displayName || nameOf(g, uid), username: String(profiles[i]?.data.username || ''),
      avatarUrl: String(profiles[i]?.data.avatarUrl || ''), admin: isAdmin(g, uid),
    })).sort((a, b) => Number(b.admin) - Number(a.admin) || a.name.localeCompare(b.name, 'fr'))
    const link = new URL(`/g/${g.inviteCode}`, c.req.url).toString()
    const code = prettyCode(g.inviteCode)
    const inviteText = `Rejoins le groupe « ${g.name} » sur SocialFeed\nSur le site : ${link}\nDans l'appli Android : Groupes → Rejoindre → code ${code}`
    const created = c.req.query('created') === '1'
    const err = c.req.query('error') || ''
    const muted = g.mutedBy.includes(user.uid)

    const memberRows = members.map(m => `
      <div class="m-row">
        <a href="${m.username ? `/profile/${esc(m.username)}` : '#'}">${avatar(m.avatarUrl || null, m.name, 40)}</a>
        <div style="flex:1;min-width:0">
          <div style="font-weight:600">${esc(m.name)}${m.uid === user.uid ? ' <span style="color:var(--muted);font-weight:400">(vous)</span>' : ''}</div>
          <div style="font-size:12px;color:var(--muted)">${m.username ? '@' + esc(m.username) : ''}</div>
        </div>
        ${m.uid === g.ownerId ? '<span class="role-tag">Créateur</span>' : m.admin ? '<span class="role-tag">Admin</span>' : ''}
        ${admin && m.uid !== user.uid && m.uid !== g.ownerId ? `
        <details class="m-menu"><summary aria-label="Actions">${icon('more', 20)}</summary>
          <div>
            <form method="POST" action="/api/groups/${g.id}/members/${esc(m.uid)}/role"><button type="submit">${m.admin ? 'Retirer les droits admin' : 'Nommer administrateur'}</button></form>
            <form method="POST" action="/api/groups/${g.id}/members/${esc(m.uid)}/remove" onsubmit="return confirm('Retirer ce membre du groupe ?')"><button type="submit" style="color:var(--danger)">Retirer du groupe</button></form>
          </div>
        </details>` : ''}
      </div>`).join('')

    const emojis = GROUP_EMOJIS.map(e => `<label class="emoji-pick"><input type="radio" name="emoji" value="${e}" ${e === g.emoji ? 'checked' : ''}><span>${e}</span></label>`).join('')

    const html = `
    ${GROUP_CSS}
    <div class="container" style="max-width:600px">
      <a href="/groups/${g.id}" class="btn-ghost" style="margin:0 0 8px -8px">${icon('back', 18)} Discussion</a>
      ${created ? `<div class="success">Groupe créé. Envoyez le code ou le lien ci-dessous à vos proches pour les inviter.</div>` : ''}
      ${err ? `<div class="error">${esc(err)}</div>` : ''}
      <div class="card" style="text-align:center;padding:24px">
        <div class="g-emoji" style="margin:0 auto;width:80px;height:80px;font-size:40px">${esc(g.emoji)}</div>
        <h1 style="margin-top:12px;font-size:22px">${esc(g.name)}</h1>
        ${g.description ? `<p style="color:var(--muted);margin-top:4px">${esc(g.description)}</p>` : ''}
        <p style="color:var(--muted);font-size:13px;margin-top:4px">${members.length} membre${members.length > 1 ? 's' : ''}${g.onlyAdminsPost ? ' · mode annonces' : ''}</p>
      </div>

      <div class="card">
        <h3 class="g-h3">Inviter</h3>
        <p style="font-size:13px;color:var(--muted);margin-bottom:10px">Partagez le lien (site) ou le code (application Android). La personne rejoint en un clic.</p>
        <div style="text-align:center;font-size:28px;font-weight:700;letter-spacing:4px;background:var(--bg-soft);border-radius:12px;padding:12px;margin-bottom:10px;font-family:ui-monospace,Menlo,Consolas,monospace" aria-label="Code d'invitation">${esc(code)}</div>
        <div class="invite-box"><input id="invite-link" readonly value="${esc(link)}" aria-label="Lien d'invitation"></div>
        <div style="display:flex;gap:8px;margin-top:10px;flex-wrap:wrap">
          <button type="button" class="btn-secondary" style="flex:1" id="copy-invite">${icon('copy', 17)} Copier</button>
          <button type="button" class="btn-secondary" style="flex:1" id="share-invite">${icon('share', 17)} Partager</button>
          <a class="btn-secondary" style="flex:1;text-align:center" target="_blank" rel="noopener" href="https://wa.me/?text=${encodeURIComponent(inviteText)}">WhatsApp</a>
        </div>
        ${admin ? `<form method="POST" action="/api/groups/${g.id}/invite/reset" onsubmit="return confirm('L\\'ancien code et l\\'ancien lien ne fonctionneront plus. Continuer ?')" style="margin-top:10px"><button type="submit" class="link-btn">Générer un nouveau code (désactive l'ancien)</button></form>` : ''}
      </div>
      <script>
        (function(){var t=${JSON.stringify(inviteText).replace(/</g, '\\u003c')},l=${JSON.stringify(link).replace(/</g, '\\u003c')},n=${JSON.stringify(g.name).replace(/</g, '\\u003c')};
        document.getElementById('copy-invite').onclick=function(){SFGroups.copy(t,this)};
        document.getElementById('share-invite').onclick=function(){SFGroups.share(l,n)};})();
      </script>

      <div class="card">
        <form method="POST" action="/api/groups/${g.id}/mute">
          <input type="hidden" name="muted" value="${muted ? '0' : '1'}">
          <button type="submit" class="btn-secondary" style="width:100%">${muted ? `${icon('bell-off', 17)} Notifications coupées sur Android · Réactiver` : `${icon('bell', 17)} Notifications activées sur Android · Couper`}</button>
        </form>
      </div>

      <div class="card">
        <h3 class="g-h3">Ajouter un membre</h3>
        <form method="POST" action="/api/groups/${g.id}/members/add">
          <div id="chips" class="chips"></div>
          <input id="member-q" type="search" placeholder="Nom d'utilisateur" autocomplete="off" autocapitalize="none" aria-label="Ajouter un membre par nom d'utilisateur">
          <div id="member-results" class="member-results"></div>
          <button type="submit" class="btn-primary" style="margin-top:10px">Ajouter</button>
        </form>
      </div>

      <div class="card">
        <h3 class="g-h3">Membres <span class="muted" style="font-weight:500">${members.length}</span></h3>
        ${memberRows}
      </div>

      ${admin ? `
      <div class="card">
        <h3 class="g-h3">Paramètres du groupe</h3>
        <form method="POST" action="/api/groups/${g.id}/settings">
          <div class="emoji-grid">${emojis}</div>
          <input name="name" required maxlength="50" value="${esc(g.name)}" style="margin-bottom:10px">
          <input name="description" maxlength="200" value="${esc(g.description)}" placeholder="Description" style="margin-bottom:10px">
          <label class="toggle"><input type="checkbox" name="only_admins_post" value="1" ${g.onlyAdminsPost ? 'checked' : ''}> Mode annonces : seuls les admins peuvent écrire</label>
          <button type="submit" class="btn-primary" style="margin-top:12px">Enregistrer</button>
        </form>
      </div>` : ''}

      <div class="card">
        <form method="POST" action="/api/groups/${g.id}/leave" onsubmit="return confirm('Quitter ce groupe ?')">
          <button type="submit" class="danger-btn">${icon('logout', 17)} Quitter le groupe</button>
        </form>
        ${owner ? `<form method="POST" action="/api/groups/${g.id}/delete" onsubmit="return confirm('Supprimer définitivement le groupe et tous ses messages ?')" style="margin-top:8px">
          <button type="submit" class="danger-btn">${icon('trash', 17)} Supprimer le groupe</button>
        </form>` : ''}
      </div>
    </div>
    <script>SFGroups.memberPicker()</script>`
    return c.html(layout(`Infos · ${g.name}`, html, user))
  })

  app.post('/api/groups/:id/members/add', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g) return c.redirect('/groups')
    const body = await c.req.parseBody({ all: true })
    const users = await pickedUsers(db, body.members, user.uid)
    if (g.memberIds.length + users.length > MAX_MEMBERS) return c.redirect(`/groups/${g.id}/info?error=` + encodeURIComponent(`Limite de ${MAX_MEMBERS} membres atteinte`))
    await addMembers(db, g, user, users)
    return c.redirect(`/groups/${g.id}/info`)
  })

  app.post('/api/groups/:id/mute', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (!g) return c.redirect('/groups')
    const body = await c.req.parseBody()
    const mute = String(body.muted) === '1'
    await db.commit([db.update(`groups/${g.id}`, { mutedBy: mute ? FieldValue.arrayUnion(user.uid) : FieldValue.arrayRemove(user.uid) })])
    return c.redirect(`/groups/${g.id}/info`)
  })

  /** Groupe dont je suis administrateur, sinon null. */
  async function adminGroup(c: any) {
    const user: PageUser = c.get('user')
    const g = await loadGroup(c.get('db'), c.req.param('id'), user.uid)
    return g && isAdmin(g, user.uid) ? g : null
  }

  app.post('/api/groups/:id/members/:uid/remove', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await adminGroup(c)
    if (!g) return c.redirect('/groups')
    const target = c.req.param('uid')
    if (target === g.ownerId || target === user.uid || !g.memberIds.includes(target)) return c.redirect(`/groups/${g.id}/info`)
    const sys = `${nameOf(g, target)} a été retiré(e) du groupe`
    await db.commit([
      db.update(`groups/${g.id}`, {
        memberIds: FieldValue.arrayRemove(target),
        adminIds: FieldValue.arrayRemove(target),
        [`memberNames.${target}`]: FieldValue.delete(),
        [`unread.${target}`]: FieldValue.delete(),
        mutedBy: FieldValue.arrayRemove(target),
        lastMessage: lastMessage(sys, user, true),
        updatedAt: FieldValue.serverTimestamp(),
      }),
      systemMessage(db, g.id, user, sys),
    ])
    return c.redirect(`/groups/${g.id}/info`)
  })

  app.post('/api/groups/:id/members/:uid/role', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await adminGroup(c)
    if (!g) return c.redirect('/groups')
    const target = c.req.param('uid')
    if (target !== g.ownerId && target !== user.uid && g.memberIds.includes(target)) {
      await db.commit([db.update(`groups/${g.id}`, {
        adminIds: isAdmin(g, target) ? FieldValue.arrayRemove(target) : FieldValue.arrayUnion(target),
      })])
    }
    return c.redirect(`/groups/${g.id}/info`)
  })

  app.post('/api/groups/:id/settings', async (c) => {
    const db: Firestore = c.get('db')
    const g = await adminGroup(c)
    if (!g) return c.redirect('/groups')
    const body = await c.req.parseBody()
    const name = String(body.name || '').trim()
    if (!name || name.length > 50) return c.redirect(`/groups/${g.id}/info?error=` + encodeURIComponent('Nom requis (50 caractères max)'))
    const emoji = GROUP_EMOJIS.includes(String(body.emoji)) ? String(body.emoji) : '💬'
    await db.commit([
      db.update(`groups/${g.id}`, { name, emoji, description: String(body.description || '').trim().slice(0, 200), onlyAdminsPost: !!body.only_admins_post }),
      // L'aperçu de l'invitation suit le nouveau nom
      db.update(`invites/${g.inviteCode}`, { name, emoji }),
    ])
    return c.redirect(`/groups/${g.id}/info`)
  })

  app.post('/api/groups/:id/invite/reset', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await adminGroup(c)
    if (!g) return c.redirect('/groups')
    const code = newInviteCode()
    await db.commit([
      db.delete(`invites/${g.inviteCode}`),
      db.create(`invites/${code}`, { groupId: g.id, name: g.name, emoji: g.emoji, createdBy: user.uid }),
      db.update(`groups/${g.id}`, { inviteCode: code }),
    ])
    return c.redirect(`/groups/${g.id}/info`)
  })

  app.post('/api/groups/:id/leave', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (g) await leaveGroup(db, g, user)
    return c.redirect('/groups')
  })

  app.post('/api/groups/:id/delete', async (c) => {
    const user: PageUser = c.get('user'), db: Firestore = c.get('db')
    const g = await loadGroup(db, c.req.param('id'), user.uid)
    if (g && g.ownerId === user.uid) await deleteGroup(db, g)
    return c.redirect('/groups')
  })
}

const GROUP_CSS = `<style>
.g-cta{background:var(--accent);color:#fff;padding:8px 14px;border-radius:999px;font-weight:600;font-size:14px;display:inline-flex;align-items:center;gap:6px}
.g-cta-soft{background:#fff;color:var(--ink);border:1px solid var(--line)}
.g-cta-soft:hover{background:var(--bg-soft)!important}
@media(max-width:420px){.page-head .g-cta span{display:none}.page-head .g-cta{padding:9px}}
.search-box{display:flex;align-items:center;gap:8px;background:#fff;border:1px solid var(--line);border-radius:12px;padding:0 12px;margin-bottom:12px;color:var(--faint)}
.search-box input{border:none;padding:11px 0;background:none;box-shadow:none!important}
.join-form{margin-top:16px;padding:14px 16px;border:1px dashed var(--line);border-radius:var(--radius)}
.join-form label{display:flex;align-items:center;gap:6px;font-size:14px;font-weight:600;color:var(--muted);margin-bottom:8px}
.g-muted{color:var(--faint);display:inline-flex;vertical-align:-2px}
.g-cta:hover{text-decoration:none;background:var(--accent-strong)}
.g-row{display:flex;align-items:center;gap:12px;padding:10px 14px;color:var(--ink);border-bottom:1px solid var(--bg-soft)}
.g-row:last-child{border-bottom:none}
.g-row:hover{background:var(--bg);text-decoration:none}
.g-emoji{width:52px;height:52px;border-radius:16px;background:var(--bg-soft);display:flex;align-items:center;justify-content:center;font-size:26px;flex-shrink:0}
.g-emoji-sm{width:38px;height:38px;font-size:20px}
.g-main{flex:1;min-width:0}
.g-top,.g-bottom{display:flex;justify-content:space-between;align-items:center;gap:8px}
.g-name{font-weight:650;font-size:15.5px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.g-time{font-size:12px;color:var(--muted);flex-shrink:0}
.g-time-new{color:var(--accent);font-weight:700}
.g-preview{font-size:14px;color:var(--muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-top:2px}
.g-badge{background:var(--accent);color:#fff;border-radius:12px;min-width:22px;height:22px;padding:0 7px;font-size:12px;font-weight:700;display:flex;align-items:center;justify-content:center;flex-shrink:0}
.g-label{display:block;font-weight:700;font-size:14px;margin:4px 0 8px}
.g-h3{font-size:16px;margin-bottom:10px}
.emoji-grid{display:grid;grid-template-columns:repeat(6,1fr);gap:8px;margin-bottom:16px}
.emoji-pick{position:relative}
.emoji-pick input{position:absolute;inset:0;width:100%;height:100%;opacity:0;margin:0;pointer-events:none}
.emoji-pick span{display:flex;align-items:center;justify-content:center;height:48px;font-size:26px;border-radius:12px;background:var(--bg-soft);cursor:pointer;border:2px solid transparent}
.emoji-pick input:checked+span{border-color:var(--accent);background:var(--accent-soft)}
.emoji-pick input:focus-visible+span{outline:2px solid var(--accent)}
.chips{display:flex;flex-wrap:wrap;gap:6px;margin-bottom:6px}
.chip{background:var(--accent-soft);color:var(--accent);border-radius:16px;padding:4px 6px 4px 12px;font-size:14px;font-weight:600;display:flex;align-items:center;gap:4px}
.chip button{background:none;padding:0 4px;color:var(--accent);display:flex}
.member-results{border-radius:8px;overflow:hidden}
.member-results button{display:block;width:100%;text-align:left;background:#fff;border-bottom:1px solid var(--bg-soft);border-radius:0;padding:10px 12px;font-weight:400}
.member-results button b{font-weight:600;margin-right:6px}.member-results button small{color:var(--muted)}
.member-results button:hover{background:var(--bg-soft)}
.m-row{display:flex;align-items:center;gap:10px;padding:8px 0;border-bottom:1px solid var(--bg-soft)}
.m-row:last-child{border-bottom:none}
.role-tag{font-size:11px;font-weight:700;color:var(--accent);background:var(--accent-soft);padding:2px 8px;border-radius:10px}
.m-menu{position:relative}
.m-menu summary{list-style:none;cursor:pointer;padding:4px 6px;color:var(--muted);display:flex}
.m-menu summary::-webkit-details-marker{display:none}
.m-menu>div{position:absolute;right:0;top:32px;background:#fff;border:1px solid var(--line);box-shadow:0 8px 24px rgba(28,28,26,.12);border-radius:10px;z-index:5;min-width:200px;overflow:hidden}
.m-menu>div button{display:block;width:100%;text-align:left;background:#fff;border-radius:0;font-weight:500;font-size:14px}
.m-menu>div button:hover{background:var(--bg-soft)}
.invite-box input{background:var(--bg-soft);font-size:14px}
.code-input{text-transform:uppercase;letter-spacing:1px}
.code-input::placeholder{text-transform:none;letter-spacing:0}
.link-btn{background:none;color:var(--accent);padding:4px 0;font-size:13px}
.danger-btn{background:var(--danger-soft);color:var(--danger);width:100%;display:flex;align-items:center;justify-content:center;gap:8px}
.card .btn-secondary{display:inline-flex;align-items:center;justify-content:center;gap:6px}
.toggle{display:flex;gap:8px;align-items:center;font-size:14px;cursor:pointer}
.toggle input{width:auto}
/* Discussion */
.chat{max-width:760px;margin:0 auto;height:calc(100vh - 57px);height:calc(100dvh - 57px);display:flex;flex-direction:column;background:var(--bg);position:relative;border-left:1px solid var(--line);border-right:1px solid var(--line)}
.chat-head{display:flex;align-items:center;gap:8px;padding:8px 10px;background:#fff;border-bottom:1px solid var(--line)}
.chat-back{display:flex;padding:6px;border-radius:50%;color:var(--ink)}
.chat-back:hover{background:var(--bg-soft)}
.chat-title{flex:1;display:flex;align-items:center;gap:10px;color:var(--ink);min-width:0}
.chat-title:hover{text-decoration:none}
.chat-title b{display:block;font-size:16px;font-weight:650;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.chat-title small{display:block;font-size:12px;color:var(--muted)}
.chat-invite,.chat-call{display:flex;align-items:center;justify-content:center;width:40px;height:40px;border-radius:50%;background:none;color:var(--ink);padding:0;flex-shrink:0}
.chat-invite:hover,.chat-call:hover{text-decoration:none;background:var(--bg-soft)}
.g-dm{background:none!important;padding:0!important}
.pinned{display:flex;align-items:center;gap:8px;background:#fff;color:var(--muted);padding:8px 14px;border-bottom:1px solid var(--line);font-size:14px}
.pinned-text{flex:1;text-align:left;background:none;padding:0;font-weight:400;font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:var(--ink)}
.pinned button:last-child{background:none;padding:0 4px;color:var(--muted);display:flex}
.msgs{flex:1;overflow-y:auto;padding:12px 10px;display:flex;flex-direction:column;gap:2px}
.load-older{align-self:center;background:#fff;color:var(--accent);font-size:13px;padding:6px 14px;border-radius:16px;margin-bottom:8px}
.day-sep{align-self:center;color:var(--faint);font-size:12px;font-weight:600;padding:4px 12px;margin:12px 0 6px}
.sys{align-self:center;background:var(--bg-soft);color:var(--muted);font-size:12.5px;padding:5px 12px;border-radius:8px;margin:4px 0;text-align:center;max-width:85%}
.msg{max-width:78%;padding:7px 11px 5px;border-radius:14px;background:#fff;align-self:flex-start;border:1px solid var(--line);position:relative;margin-top:2px}
.msg.mine{align-self:flex-end;background:var(--accent-soft);border-color:#cfe3d9}
.msg.first{margin-top:8px}
.msg .who{font-size:13px;font-weight:650;margin-bottom:2px}
.msg .txt{font-size:15px;line-height:1.4;white-space:pre-wrap;word-wrap:break-word;overflow-wrap:anywhere}
.msg .txt.del{color:var(--faint);font-style:italic}
.msg .meta{display:flex;justify-content:flex-end;align-items:center;gap:6px;font-size:11px;color:var(--muted);margin-top:2px}
.msg .acts{display:none;gap:2px}
.msg:hover .acts,.msg:focus-within .acts,.msg.show-acts .acts{display:flex}
.msg .acts button{background:none;padding:2px 4px;color:var(--muted);display:flex}
.msg .acts button:hover{color:var(--ink)}
.msg .quote{background:rgba(0,0,0,.05);border-left:3px solid var(--accent);border-radius:6px;padding:4px 8px;margin-bottom:4px;font-size:13px;cursor:pointer;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:100%}
.msg .quote b{display:block;color:var(--accent);font-size:12px}
.msg.flash{animation:flash 1.2s}
@keyframes flash{0%,40%{background:#fff3b0}}
.to-bottom{position:absolute;right:16px;bottom:76px;background:var(--accent);color:#fff;border-radius:20px;padding:8px 14px;font-size:13px;box-shadow:0 2px 8px rgba(0,0,0,.2)}
.reply-bar{display:flex;align-items:center;gap:8px;background:var(--bg-soft);padding:8px 12px;border-top:1px solid var(--line)}
.reply-quote{flex:1;border-left:3px solid var(--accent);padding-left:8px;font-size:13px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
.reply-quote b{display:block;color:var(--accent);font-size:12px}
.reply-bar button{background:none;padding:4px 8px;color:var(--muted);display:flex}
.composer{display:flex;gap:6px;align-items:flex-end;padding:8px 10px calc(8px + env(safe-area-inset-bottom));background:#fff;border-top:1px solid var(--line)}
.composer textarea{flex:1;resize:none;border-radius:22px;padding:11px 16px;max-height:140px;background:var(--bg-soft);border:1px solid transparent;font-size:16px;line-height:1.35}
.composer textarea:focus{background:#fff;border-color:var(--line)}
.composer button{width:44px;height:44px;border-radius:50%;background:var(--accent);color:#fff;padding:0;flex-shrink:0;display:flex;align-items:center;justify-content:center}
.composer button[hidden]{display:none}
.composer button:disabled{background:#9cc5b6}
.composer .c-icon{width:44px;height:44px;border-radius:50%;display:flex;align-items:center;justify-content:center;cursor:pointer;flex-shrink:0;color:var(--muted)}
.composer .c-icon:hover{background:var(--bg-soft);color:var(--ink)}
.upload-status{padding:6px 14px;font-size:13px;color:var(--muted);background:var(--bg-soft)}
.rec-bar{display:flex;align-items:center;gap:10px;padding:8px 10px;background:#fff;border-top:1px solid var(--line)}
.rec-bar b{font-variant-numeric:tabular-nums;font-size:16px}
.rec-hint{flex:1;font-size:13px;color:var(--muted);overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
.rec-dot{width:12px;height:12px;border-radius:50%;background:var(--badge);animation:recblink 1s infinite}
@keyframes recblink{50%{opacity:.25}}
.rec-cancel{background:var(--bg-soft);color:var(--danger);width:44px;height:44px;border-radius:50%;padding:0;display:flex;align-items:center;justify-content:center}
.rec-send{background:var(--accent);color:#fff;width:44px;height:44px;border-radius:50%;padding:0;display:flex;align-items:center;justify-content:center}
.m-img{display:block;max-width:100%;width:260px;max-height:320px;object-fit:cover;border-radius:8px;cursor:zoom-in;background:var(--line);margin:2px 0 4px}
.m-audio{display:flex;align-items:center;gap:6px;margin:2px 0;color:var(--muted)}
.m-audio audio{width:230px;max-width:100%;height:40px}
.m-audio small{color:var(--muted);font-size:12px}
.photo-modal,.lightbox{position:fixed;inset:0;background:rgba(0,0,0,.88);z-index:1000;display:flex;align-items:center;justify-content:center;padding:16px}
.photo-modal[hidden]{display:none}
.photo-box{position:relative;width:100%;max-width:520px}
.photo-box img{display:block;width:100%;max-height:65vh;object-fit:contain;border-radius:8px}
.photo-row{display:flex;gap:8px;margin-top:10px}
.photo-row input{flex:1;border-radius:22px;border:none;padding:12px 16px;font-size:16px}
.photo-row button{width:48px;height:48px;border-radius:50%;background:var(--accent);color:#fff;padding:0;display:flex;align-items:center;justify-content:center}
.photo-cancel{position:absolute;top:-6px;right:-6px;width:38px;height:38px;border-radius:50%;background:rgba(0,0,0,.6);color:#fff;padding:0;display:flex;align-items:center;justify-content:center}
.lightbox img{max-width:100%;max-height:100%;object-fit:contain}
.composer-locked{padding:14px;text-align:center;font-size:14px;color:var(--muted);background:#fff;border-top:1px solid var(--line);display:flex;gap:6px;align-items:center;justify-content:center}
@media(max-width:680px){.chat{max-width:none;border:none}.msg{max-width:86%}}
</style>`
