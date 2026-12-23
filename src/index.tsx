import { Hono } from 'hono'
import { getCookie, setCookie, deleteCookie } from 'hono/cookie'
import { serveStatic } from 'hono/cloudflare-workers'
import { registerGroups, leaveAllGroups } from './groups'
import { registerCalls } from './calls'
import { registerSocial, activityWrite, dayOf, followingIds, followCounts, followingFeed, suggestions, followButton, isAdmin, SOCIAL_CSS } from './social'
import { Auth, Firestore, FieldValue, FirebaseError, Storage, MEDIA_TYPES, MAX_IMAGE_BYTES, baseType, verifyIdToken, authMessage, type FirebaseEnv, type Doc } from './firebase'

// Le site partage la base Firebase de l'application Android : mêmes comptes, mêmes publications,
// mêmes groupes. Toutes les lectures/écritures passent par les règles android-app/firestore.rules.

export type SessionUser = { uid: string; username: string; displayName: string; avatarUrl: string; bio: string }
type Bindings = FirebaseEnv
type Variables = { user: SessionUser | null; db: Firestore; idToken: string }

const app = new Hono<{ Bindings: Bindings; Variables: Variables }>()

// Pas de CORS : l'app est servie sur la même origine. En-têtes de sécurité :
app.use('*', async (c, next) => {
  await next()
  c.header('X-Content-Type-Options', 'nosniff')
  c.header('X-Frame-Options', 'DENY')
  c.header('Referrer-Policy', 'strict-origin-when-cross-origin')
  // Micro : messages vocaux et appels ; caméra : appels vidéo (ce site uniquement, jamais les contenus intégrés)
  c.header('Permissions-Policy', 'camera=(self), microphone=(self), geolocation=()')
})
app.use('/static/*', serveStatic({ root: './public' }))

// ─── Helpers ───────────────────────────────────────────────────────────────

/** Redirection limitée au même site (évite les redirections ouvertes via Referer). */
function backTo(c: any, fallback = '/'): string {
  const ref = c.req.header('referer')
  if (!ref) return fallback
  try {
    const u = new URL(ref), self = new URL(c.req.url)
    return u.origin === self.origin ? u.pathname + u.search + u.hash : fallback
  } catch { return fallback }
}

/** Chemin interne sûr pour la redirection après connexion (ex. lien d'invitation de groupe). */
function safeNext(v: unknown): string {
  const s = typeof v === 'string' ? v : ''
  return s.startsWith('/') && !s.startsWith('//') && !s.startsWith('/\\') && s.length < 200 ? s : ''
}

function isHttpUrl(s: string): boolean {
  try { const u = new URL(s); return u.protocol === 'https:' || u.protocol === 'http:' } catch { return false }
}

/** Identifiant de document Firestore acceptable dans une URL. */
export const validId = (s: string) => /^[A-Za-z0-9_-]{1,64}$/.test(s)

function ago(d: Date | string | null | undefined): string {
  if (!d) return 'à l\'instant'
  const s = Math.floor((Date.now() - new Date(d).getTime()) / 1000)
  if (s < 60) return 'à l\'instant'
  if (s < 3600) return `${Math.floor(s/60)}min`
  if (s < 86400) return `${Math.floor(s/3600)}h`
  return `${Math.floor(s/86400)}j`
}

function esc(s: string): string {
  return String(s ?? '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;')
}

function initials(name: string): string {
  return name.split(' ').map(w=>w[0]||'').join('').toUpperCase().slice(0,2) || 'U'
}

function colorFor(s: string): string {
  const colors = ['#1877F2','#E91E63','#9C27B0','#FF5722','#4CAF50','#00BCD4','#FF9800','#3F51B5']
  let h = 0; for (const c of s) h = (h*31 + c.charCodeAt(0)) & 0xffffffff
  return colors[Math.abs(h) % colors.length]
}

function avatar(url: string|null|undefined, name: string, size=40): string {
  if (url && isHttpUrl(url)) return `<img src="${esc(url)}" style="width:${size}px;height:${size}px;border-radius:50%;object-fit:cover;" alt="">`
  const bg = colorFor(name || '?')
  return `<div style="width:${size}px;height:${size}px;border-radius:50%;background:${bg};display:flex;align-items:center;justify-content:center;color:#fff;font-weight:700;font-size:${Math.floor(size*0.35)}px;flex-shrink:0;">${esc(initials(name || '?'))}</div>`
}

// ─── Session (Firebase Authentication) ──────────────────────────────────────
// Cookies httpOnly : sf_t = jeton d'identité (1 h), sf_r = jeton de renouvellement (30 jours).

function setSession(c: any, t: { idToken: string; refreshToken: string; expiresIn: number }) {
  const secure = new URL(c.req.url).protocol === 'https:'
  setCookie(c, 'sf_t', t.idToken, { httpOnly: true, secure, sameSite: 'Lax', maxAge: Math.max(60, t.expiresIn - 60), path: '/' })
  setCookie(c, 'sf_r', t.refreshToken, { httpOnly: true, secure, sameSite: 'Lax', maxAge: 2592000, path: '/' })
}
function clearSession(c: any) {
  deleteCookie(c, 'sf_t', { path: '/' })
  deleteCookie(c, 'sf_r', { path: '/' })
}

function toUser(uid: string, d: Record<string, any>): SessionUser {
  return {
    uid,
    username: String(d.username || ''),
    displayName: String(d.displayName || '').trim() || 'Utilisateur',
    avatarUrl: String(d.avatarUrl || ''),
    bio: String(d.bio || ''),
  }
}

app.use('*', async (c, next) => {
  c.set('user', null)
  c.set('db', new Firestore(c.env))
  c.set('idToken', '')
  if (c.req.path.startsWith('/static/') || c.req.path === '/favicon.ico' || c.req.path === '/manifest.json') return next()

  let token = getCookie(c, 'sf_t') || ''
  const refresh = getCookie(c, 'sf_r') || ''
  let claims = token ? await verifyIdToken(c.env, token) : null
  if (!claims && refresh) {
    try {
      const t = await new Auth(c.env).refresh(refresh)
      setSession(c, t)
      token = t.idToken
      claims = await verifyIdToken(c.env, token)
    } catch { clearSession(c) }
  }
  if (claims) {
    const db = new Firestore(c.env, token)
    const profile = await db.get(`users/${claims.uid}`).catch(() => null)
    c.set('db', db)
    c.set('idToken', token)
    if (profile) {
      c.set('user', toUser(claims.uid, profile.data))
      // Rétention : « actif aujourd'hui », enregistré une fois par jour (cookie sf_d)
      const today = dayOf(Date.now())
      if (getCookie(c, 'sf_d') !== today) {
        const p = db.commit([activityWrite(db, claims.uid, 'web')]).catch(() => {})
        try { c.executionCtx.waitUntil(p) } catch { await p }
        setCookie(c, 'sf_d', today, { httpOnly: true, sameSite: 'Lax', maxAge: 172800, path: '/' })
      }
    }
  }
  return next()
})

// API : connexion obligatoire (sauf /api/auth)
app.use('/api/*', async (c, next) => {
  if (c.req.path.startsWith('/api/auth')) return next()
  if (c.get('user')) return next()
  const wantsJson = (c.req.header('accept') || '').includes('application/json')
  return wantsJson ? c.json({ error: 'Non connecté' }, 401) : c.redirect('/auth')
})

function needLogin(c: any) {
  return c.redirect('/auth?next=' + encodeURIComponent(new URL(c.req.url).pathname))
}

// ─── Layout ────────────────────────────────────────────────────────────────

function layout(title: string, body: string, user?: {username:string;displayName:string;avatarUrl:string}): string {
  const nav = user ? `
  <nav style="background:#1877F2;padding:0 16px;height:56px;display:flex;align-items:center;justify-content:space-between;position:sticky;top:0;z-index:100;box-shadow:0 2px 8px rgba(0,0,0,.2);">
    <a href="/" style="color:#fff;font-weight:900;font-size:20px;text-decoration:none;">📱 SocialFeed</a>
    <div style="display:flex;gap:8px;align-items:center;">
      <a href="/groups" title="Discussions" aria-label="Discussions" style="position:relative;color:#fff;text-decoration:none;padding:8px;border-radius:50%;background:rgba(255,255,255,.15);">💬<span id="nav-groups-badge" hidden style="position:absolute;top:-4px;right:-6px;background:#E41E3F;color:#fff;border-radius:10px;font-size:11px;font-weight:700;min-width:18px;height:18px;padding:0 5px;display:flex;align-items:center;justify-content:center;border:2px solid #1877F2"></span></a>
      <a href="/analytics" title="Statistiques" style="color:#fff;text-decoration:none;padding:8px;border-radius:50%;background:rgba(255,255,255,.15);">📊</a>
      <a href="/notifications" title="Notifications" style="position:relative;color:#fff;text-decoration:none;padding:8px;border-radius:50%;background:rgba(255,255,255,.15);">🔔<span id="nav-notif-badge" hidden style="position:absolute;top:-4px;right:-6px;background:#E41E3F;color:#fff;border-radius:10px;font-size:11px;font-weight:700;min-width:18px;height:18px;padding:0 5px;display:flex;align-items:center;justify-content:center;border:2px solid #1877F2"></span></a>
      <a href="/profile/${esc(user.username)}" style="text-decoration:none;display:flex;align-items:center;gap:8px;background:rgba(255,255,255,.15);padding:4px 10px 4px 4px;border-radius:20px;">
        ${avatar(user.avatarUrl||null, user.displayName, 28)}
        <span style="color:#fff;font-weight:600;font-size:14px;">${esc(user.displayName)}</span>
      </a>
      <a href="/logout" style="color:#fff;text-decoration:none;padding:8px;border-radius:50%;background:rgba(255,255,255,.15);" title="Déconnexion">🚪</a>
    </div>
  </nav>` : `
  <nav style="background:#1877F2;padding:0 16px;height:56px;display:flex;align-items:center;justify-content:space-between;position:sticky;top:0;z-index:100;">
    <span style="color:#fff;font-weight:900;font-size:20px;">📱 SocialFeed</span>
    <a href="/auth" style="color:#fff;text-decoration:none;font-weight:600;">Connexion</a>
  </nav>`

  return `<!DOCTYPE html>
<html lang="fr">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<meta name="theme-color" content="#1877F2">
<title>${esc(title)} - SocialFeed</title>
<link rel="manifest" href="/manifest.json">
<link rel="icon" href="/favicon.ico" type="image/svg+xml">
${user ? '<script src="/static/groups.js"></script>' : ''}
<style>
*{box-sizing:border-box;margin:0;padding:0}
[hidden]{display:none!important}
body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;background:#f0f2f5;min-height:100vh}
.container{max-width:680px;margin:0 auto;padding:16px}
.card{background:#fff;border-radius:12px;padding:16px;margin-bottom:12px;box-shadow:0 1px 3px rgba(0,0,0,.1)}
input,textarea{width:100%;padding:12px;border:1.5px solid #ddd;border-radius:8px;font-size:15px;font-family:inherit;outline:none;transition:border .2s}
input:focus,textarea:focus{border-color:#1877F2}
button{cursor:pointer;border:none;border-radius:8px;padding:10px 20px;font-size:15px;font-weight:600;transition:all .15s}
.btn-primary{background:#1877F2;color:#fff;width:100%;padding:14px}
.btn-primary:hover{background:#166FE5}
.btn-secondary{background:#e7f3ff;color:#1877F2}
.btn-like{background:none;border:none;cursor:pointer;font-size:14px;color:#65676B;padding:6px 12px;border-radius:6px;}
.btn-like:hover,.btn-like.liked{color:#1877F2;background:#e7f3ff}
.btn-comment{background:none;border:none;cursor:pointer;font-size:14px;color:#65676B;padding:6px 12px;border-radius:6px;}
.btn-comment:hover{color:#1877F2;background:#e7f3ff}
.btn-delete{background:none;border:none;cursor:pointer;color:#c0392b;font-size:13px;padding:4px 8px}
a{color:#1877F2;text-decoration:none}
a:hover{text-decoration:underline}
.error{background:#fff5f5;border:1px solid #f87171;color:#c0392b;padding:12px;border-radius:8px;margin-bottom:12px}
.success{background:#f0fff4;border:1px solid #86efac;color:#166534;padding:12px;border-radius:8px;margin-bottom:12px}
.spinner{display:inline-block;width:20px;height:20px;border:3px solid #e7f3ff;border-top:3px solid #1877F2;border-radius:50%;animation:spin .8s linear infinite}
@keyframes spin{to{transform:rotate(360deg)}}
.divider{border:none;border-top:1px solid #e4e6eb;margin:8px 0}
@media(max-width:680px){.container{padding:8px}}
.post-header{display:flex;align-items:center;gap:10px;margin-bottom:10px}
.post-actions{display:flex;gap:4px;border-top:1px solid #e4e6eb;padding-top:8px;margin-top:8px}
.post-stats{display:flex;justify-content:space-between;font-size:13px;color:#65676B;padding:4px 0}
.comment-item{display:flex;gap:8px;margin-bottom:10px;align-items:flex-start}
.comment-bubble{background:#f0f2f5;border-radius:12px;padding:8px 12px;flex:1}
</style>
</head>
<body>
${nav}
${body}
<script>
// Animations légères
document.querySelectorAll('form:not([data-nospin])').forEach(f=>{
  f.addEventListener('submit',()=>{
    const btn=f.querySelector('button[type=submit]')
    if(btn){btn.disabled=true;btn.innerHTML='<span class="spinner"></span>'}
  })
})
</script>
</body>
</html>`
}


// ─── Publications : lecture ─────────────────────────────────────────────────

type Post = {
  id: string; userId: string; username: string; displayName: string; avatarUrl: string
  content: string; imageUrl: string; likesCount: number; commentsCount: number; createdAt: Date | null
}
function toPost(d: Doc): Post {
  const x = d.data
  return {
    id: d.id, userId: String(x.userId || ''), username: String(x.username || ''),
    displayName: String(x.displayName || '') || 'Utilisateur', avatarUrl: String(x.userAvatarUrl || ''),
    content: String(x.content || ''), imageUrl: String(x.imageUrl || ''),
    likesCount: Math.max(0, Number(x.likesCount || 0)), commentsCount: Math.max(0, Number(x.commentsCount || 0)),
    createdAt: x.createdAt instanceof Date ? x.createdAt : null,
  }
}

async function blockedIds(db: Firestore, uid: string): Promise<Set<string>> {
  const docs = await db.query({ collection: 'blocked', parent: `users/${uid}` }).catch(() => [])
  return new Set(docs.map(d => d.id))
}

// ─── Page d'accueil (Feed) ──────────────────────────────────────────────────

app.get('/', async (c) => {
  const user = c.get('user')
  if (!user) {
    return c.html(layout('Accueil', `
    <div class="container" style="max-width:480px;padding-top:40px">
      <div class="card" style="text-align:center;padding:40px 24px">
        <div style="font-size:64px;margin-bottom:16px">📱</div>
        <h1 style="color:#1877F2;font-size:28px;margin-bottom:8px">SocialFeed</h1>
        <p style="color:#65676B;margin-bottom:24px">Rejoignez la communauté. Partagez, aimez, commentez.<br>Le même compte sur le site et sur l'application Android.</p>
        <a href="/auth" style="display:block;background:#1877F2;color:#fff;padding:14px;border-radius:8px;font-weight:700;font-size:16px;margin-bottom:12px">Se connecter</a>
        <a href="/auth?mode=register" style="display:block;background:#42B72A;color:#fff;padding:14px;border-radius:8px;font-weight:700;font-size:16px">Créer un compte</a>
      </div>
    </div>`))
  }

  const db = c.get('db')
  const tab = c.req.query('tab') === 'abonnements' ? 'abonnements' : 'tous'
  const [following, blocked] = await Promise.all([followingIds(db, user.uid), blockedIds(db, user.uid)])
  const followSet = new Set(following)
  const [docs, sugg] = await Promise.all([
    tab === 'abonnements'
      ? followingFeed(db, following)
      : db.query({ collection: 'posts', orderBy: [['createdAt', 'desc']], limit: 30 }),
    suggestions(db, user.uid, new Set([...following, ...blocked]), 5).catch(() => []),
  ])
  const posts = docs.map(toPost).filter(p => !blocked.has(p.userId))
  const liked = await db.getAll(posts.map(p => `userLikes/${user.uid}/likedPosts/${p.id}`))

  const postsHtml = posts.length === 0
    ? (tab === 'abonnements'
      ? `<div class="card" style="text-align:center;padding:40px;color:#65676B">
        <div style="font-size:40px;margin-bottom:12px">👋</div>
        <p>${following.length ? 'Les personnes que vous suivez n\'ont rien publié pour l\'instant.' : 'Vous ne suivez encore personne.'}<br>Abonnez-vous à des membres pour voir leurs publications ici.</p>
       </div>`
      : `<div class="card" style="text-align:center;padding:40px;color:#65676B">
        <div style="font-size:40px;margin-bottom:12px">🌟</div>
        <p>Aucune publication pour l'instant.<br>Soyez le premier à publier !</p>
       </div>`)
    : posts.map((p, i) => {
      const likedByMe = !!liked[i]
      return `
    <div class="card" id="post-${p.id}">
      <div class="post-header">
        <a href="/profile/${esc(p.username)}">${avatar(p.avatarUrl, p.displayName)}</a>
        <div style="flex:1">
          <a href="/profile/${esc(p.username)}" style="font-weight:700;color:#050505">${esc(p.displayName)}</a>
          <div style="font-size:12px;color:#65676B">@${esc(p.username)} · ${ago(p.createdAt)}</div>
        </div>
        ${p.userId === user.uid ? `<form method="POST" action="/api/posts/${p.id}/delete" style="display:inline" onsubmit="return confirm('Supprimer ?')"><button class="btn-delete" type="submit" aria-label="Supprimer">🗑️</button></form>` : (followSet.has(p.userId) ? '' : followButton(p.userId, false, true))}
      </div>
      <p style="font-size:15px;line-height:1.5;white-space:pre-wrap;margin-bottom:10px">${esc(p.content)}</p>
      ${p.imageUrl && isHttpUrl(p.imageUrl) ? `<img src="${esc(p.imageUrl)}" style="width:100%;border-radius:8px;margin-bottom:10px;max-height:400px;object-fit:cover;" loading="lazy" alt="">` : ''}
      <div class="post-stats">
        <span>${p.likesCount} J'aime</span>
        <span>${p.commentsCount} commentaire${p.commentsCount>1?'s':''}</span>
      </div>
      <div class="post-actions">
        <form method="POST" action="/api/posts/${p.id}/like" style="flex:1">
          <button class="btn-like ${likedByMe?'liked':''}" type="submit" style="width:100%">
            ${likedByMe ? '❤️' : '🤍'} J'aime
          </button>
        </form>
        <button class="btn-comment" onclick="toggleComments('${p.id}')" style="flex:1">
          💬 Commenter
        </button>
      </div>
      <div id="comments-${p.id}" style="display:none;margin-top:12px">
        <form method="POST" action="/api/posts/${p.id}/comment" style="display:flex;gap:8px;margin-bottom:12px">
          ${avatar(user.avatarUrl||null, user.displayName, 32)}
          <input name="content" placeholder="Écrire un commentaire…" required maxlength="1000" style="flex:1;padding:8px 12px;border-radius:20px;border:1.5px solid #ddd">
          <button type="submit" style="background:#1877F2;color:#fff;border:none;border-radius:20px;padding:8px 16px;cursor:pointer" aria-label="Envoyer">→</button>
        </form>
        <div id="comments-list-${p.id}">
          <a href="/post/${p.id}" style="font-size:13px;color:#65676B">Voir les ${p.commentsCount} commentaire${p.commentsCount>1?'s':''}…</a>
        </div>
      </div>
    </div>`}).join('')

  const html = `
  <div class="container">
    <!-- Créer un post -->
    <div class="card">
      <div style="display:flex;gap:10px;align-items:flex-start">
        ${avatar(user.avatarUrl||null, user.displayName)}
        <div style="flex:1">
          <form method="POST" action="/api/posts" enctype="multipart/form-data" id="post-form">
            <textarea name="content" placeholder="Quoi de neuf, ${esc(user.displayName)} ?" rows="3" maxlength="2000" style="resize:none;border-radius:20px;background:#f0f2f5;border:1.5px solid #e4e6eb;padding:10px 16px;font-size:15px"></textarea>
            <div id="post-preview" hidden style="position:relative;margin-top:8px">
              <img alt="Photo choisie" style="width:100%;max-height:300px;object-fit:cover;border-radius:12px">
              <button type="button" id="post-photo-remove" aria-label="Retirer la photo" style="position:absolute;top:8px;right:8px;background:rgba(0,0,0,.6);color:#fff;border:none;border-radius:50%;width:32px;height:32px;cursor:pointer;font-size:16px">✕</button>
            </div>
            ${c.req.query('err') === 'photo' ? '<div class="error" style="margin-top:8px">Cette photo n\'a pas pu être envoyée (format JPEG, PNG ou WebP, 10 Mo maximum).</div>' : ''}
            <div style="display:flex;justify-content:space-between;align-items:center;margin-top:8px">
              <label style="cursor:pointer;color:#45bd62;font-weight:600;padding:8px 12px;border-radius:20px;background:#f0f2f5">📷 Photo
                <input type="file" name="image" accept="image/jpeg,image/png,image/webp" id="post-photo" hidden>
              </label>
              <button type="submit" id="post-submit" style="background:#1877F2;color:#fff;border:none;border-radius:20px;padding:8px 20px;font-weight:600;cursor:pointer">Publier</button>
            </div>
          </form>
        </div>
      </div>
    </div>
    <nav class="tabs" aria-label="Fil">
      <a href="/" class="${tab === 'tous' ? 'on' : ''}" ${tab === 'tous' ? 'aria-current="page"' : ''}>🌍 Pour vous</a>
      <a href="/?tab=abonnements" class="${tab === 'abonnements' ? 'on' : ''}" ${tab === 'abonnements' ? 'aria-current="page"' : ''}>👥 Abonnements${following.length ? ` (${following.length})` : ''}</a>
    </nav>
    ${sugg.length ? `<div class="card sugg">
      <h3>✨ Personnes à suivre</h3>
      ${sugg.map(s => `<div class="sugg-row">
        <a href="/profile/${esc(s.username)}">${avatar(s.avatarUrl, s.displayName, 40)}</a>
        <div style="flex:1;min-width:0"><a href="/profile/${esc(s.username)}" style="font-weight:700;color:#050505">${esc(s.displayName)}</a><small>${esc(s.reason)}</small></div>
        ${followButton(s.uid, false, true)}
      </div>`).join('')}
    </div>` : ''}
    ${postsHtml}
  </div>
  ${SOCIAL_CSS}
  <script src="/static/media.js"></script>
  <script>
  SFMedia.postForm(document.getElementById('post-form'))
  function toggleComments(id) {
    const el = document.getElementById('comments-'+id)
    el.style.display = el.style.display === 'none' ? 'block' : 'none'
  }
  </script>`

  return c.html(layout('Fil d\'actualité', html, user))
})

// ─── Auth ───────────────────────────────────────────────────────────────────

app.get('/auth', (c) => {
  const mode = c.req.query('mode') || 'login'
  const err = c.req.query('error') || ''
  const deleted = c.req.query('deleted') === '1'
  const isReg = mode === 'register'
  const next = safeNext(c.req.query('next'))
  const nextQs = next ? `&next=${encodeURIComponent(next)}` : ''

  const html = `
  <div class="container" style="max-width:460px;padding-top:32px">
    <div class="card" style="padding:32px">
      <div style="text-align:center;margin-bottom:24px">
        <div style="font-size:48px">📱</div>
        <h1 style="color:#1877F2;font-size:24px;margin-top:8px">${isReg ? 'Créer un compte' : 'Connexion'}</h1>
        <p style="color:#65676B;font-size:14px;margin-top:4px">${isReg ? 'Rejoignez SocialFeed' : 'Bienvenue sur SocialFeed'}</p>
        <p style="color:#65676B;font-size:13px;margin-top:4px">Le même compte fonctionne sur le site et sur l'application Android.</p>
      </div>
      ${deleted ? `<div class="success">Votre compte a été supprimé. Au revoir !</div>` : ''}
      ${err ? `<div class="error">${esc(err)}</div>` : ''}
      ${next.startsWith('/g/') ? `<div class="success">👥 Connectez-vous ou créez un compte pour rejoindre le groupe.</div>` : ''}
      <form method="POST" action="/api/auth/${isReg ? 'register' : 'login'}">
        ${next ? `<input type="hidden" name="next" value="${esc(next)}">` : ''}
        ${isReg ? `
        <div style="margin-bottom:12px">
          <input name="display_name" placeholder="Prénom et Nom" required maxlength="60" autocomplete="name">
        </div>
        <div style="margin-bottom:12px">
          <input name="username" placeholder="Nom d'utilisateur (sans espaces)" required pattern="[a-zA-Z0-9_]{3,30}" title="3 à 30 lettres, chiffres ou _" autocomplete="username">
        </div>` : ''}
        <div style="margin-bottom:12px">
          <input name="email" type="email" placeholder="Adresse email" required autocomplete="email">
        </div>
        <div style="margin-bottom:20px">
          <input name="password" type="password" placeholder="Mot de passe" required minlength="8" autocomplete="${isReg?'new-password':'current-password'}">
        </div>
        <button type="submit" class="btn-primary">${isReg ? 'Créer mon compte' : 'Se connecter'}</button>
      </form>
      <hr class="divider" style="margin:20px 0">
      <a href="/auth?mode=${isReg?'login':'register'}${nextQs}" style="display:block;text-align:center;background:${isReg?'#f0f2f5':'#42B72A'};color:${isReg?'#1877F2':'#fff'};padding:12px;border-radius:8px;font-weight:600">
        ${isReg ? 'Déjà un compte ? Se connecter' : 'Créer un nouveau compte'}
      </a>
    </div>
  </div>`

  return c.html(layout(isReg ? 'Inscription' : 'Connexion', html))
})

/** Pseudo libre ? (lecture limitée à 1 résultat : autorisée sans connexion par les règles) */
async function usernameTaken(db: Firestore, username: string) {
  const r = await db.query({ collection: 'users', where: [['username', '==', username]], limit: 1 })
  return r.length > 0
}

app.post('/api/auth/login', async (c) => {
  const body = await c.req.parseBody()
  const next = safeNext(body.next)
  const nq = next ? `&next=${encodeURIComponent(next)}` : ''
  const email = (body.email as string || '').trim().toLowerCase()
  const password = body.password as string || ''
  if (!email || !password) return c.redirect(`/auth?error=Champs manquants${nq}`)

  let t
  try { t = await new Auth(c.env).signIn(email, password) }
  catch (e) { return c.redirect(`/auth?error=${encodeURIComponent(authMessage(e))}${nq}`) }

  const db = new Firestore(c.env, t.idToken)
  const profile = await db.get(`users/${t.uid}`)
  if (!profile) {
    // Compte sans profil (inscription interrompue) : on crée un profil avec un pseudo libre
    let base = email.split('@')[0].toLowerCase().replace(/[^a-z0-9_]/g, '').slice(0, 20)
    if (base.length < 3) base = 'membre'
    let username = base
    for (let i = 0; i < 5 && await usernameTaken(db, username); i++) username = base + Math.floor(Math.random() * 9000 + 1000)
    await db.commit([db.set(`users/${t.uid}`, {
      uid: t.uid, username, displayName: base, bio: '', avatarUrl: '', coverUrl: '', postsCount: 0, createdAt: new Date(),
    })])
  } else if ('email' in profile.data) {
    // Confidentialité : l'e-mail n'a pas à figurer dans le profil public (il reste dans Firebase Auth)
    await db.commit([db.update(`users/${t.uid}`, { email: FieldValue.delete() })]).catch(() => {})
  }
  setSession(c, t)
  return c.redirect(next || '/')
})

app.post('/api/auth/register', async (c) => {
  const body = await c.req.parseBody()
  const next = safeNext(body.next)
  const nq = next ? `&next=${encodeURIComponent(next)}` : ''
  const displayName = (body.display_name as string || '').trim()
  const username = (body.username as string || '').trim().toLowerCase()
  const email = (body.email as string || '').trim().toLowerCase()
  const password = body.password as string || ''
  const fail = (m: string) => c.redirect(`/auth?mode=register&error=${encodeURIComponent(m)}${nq}`)

  if (!displayName || !username || !email || !password) return fail('Tous les champs sont requis')
  if (!/^[a-z0-9_]{3,30}$/.test(username)) return fail('Nom d\'utilisateur : 3 à 30 lettres, chiffres ou _')
  if (displayName.length > 60) return fail('Nom trop long (60 max)')
  if (password.length < 8) return fail('Mot de passe trop court (8 min)')

  if (await usernameTaken(new Firestore(c.env), username)) return fail('Ce nom d\'utilisateur est déjà pris')

  let t
  try { t = await new Auth(c.env).signUp(email, password) }
  catch (e) { return fail(authMessage(e)) }

  // Même structure que l'application Android (sans l'e-mail, qui reste privé dans Firebase Auth)
  const db = new Firestore(c.env, t.idToken)
  await db.commit([db.set(`users/${t.uid}`, {
    uid: t.uid, username, displayName, bio: '', avatarUrl: '', coverUrl: '', postsCount: 0, createdAt: new Date(),
  })])
  await new Auth(c.env).setDisplayName(t.idToken, displayName).catch(() => {})
  setSession(c, t)
  return c.redirect(next || '/')
})

app.get('/logout', (c) => {
  clearSession(c)
  deleteCookie(c, 'sid', { path: '/' }) // ancien cookie de session
  return c.redirect('/auth')
})

// ─── API Posts ──────────────────────────────────────────────────────────────

app.post('/api/posts', async (c) => {
  const user = c.get('user')!, db = c.get('db')
  const body = await c.req.parseBody()
  const content = (typeof body.content === 'string' ? body.content : '').trim()
  const image = body.image && typeof body.image !== 'string' && (body.image as File).size > 0 ? body.image as File : null
  if ((!content && !image) || content.length > 2000) return c.redirect('/')
  const pid = db.newId()
  // Photo : même emplacement et mêmes champs que l'appli Android (posts/{uid}/{id}.jpg)
  let imageUrl = '', imagePath = ''
  const storage = new Storage(c.env, c.get('idToken'))
  if (image) {
    const type = baseType(image.type), ext = MEDIA_TYPES[type]
    if (!ext || !type.startsWith('image/') || image.size > MAX_IMAGE_BYTES) return c.redirect('/?err=photo')
    imagePath = `posts/${user.uid}/${pid}.${ext}`
    imageUrl = await storage.upload(imagePath, await image.arrayBuffer(), type)
  }
  try {
    await db.commit([
      db.create(`posts/${pid}`, {
        userId: user.uid, username: user.username, displayName: user.displayName, userAvatarUrl: user.avatarUrl,
        content, imageUrl, imagePath, likesCount: 0, commentsCount: 0, createdAt: FieldValue.serverTimestamp(),
      }),
      db.update(`users/${user.uid}`, { postsCount: FieldValue.increment(1) }),
    ])
  } catch (e) {
    if (imagePath) await storage.remove(imagePath)
    throw e
  }
  return c.redirect('/')
})

app.post('/api/posts/:id/like', async (c) => {
  const user = c.get('user')!, db = c.get('db')
  const pid = c.req.param('id')
  if (!validId(pid)) return c.redirect('/')
  const mine = `userLikes/${user.uid}/likedPosts/${pid}`
  const [existing, post] = await db.getAll([mine, `posts/${pid}`])
  if (!post) return c.redirect(backTo(c))
  if (existing) {
    await db.commit([
      db.delete(mine),
      db.delete(`posts/${pid}/likes/${user.uid}`),
      db.update(`posts/${pid}`, { likesCount: FieldValue.increment(-1) }),
    ])
  } else {
    await db.commit([
      db.set(mine, { timestamp: FieldValue.serverTimestamp() }),
      // Qui a aimé quoi : sert aux notifications et aux statistiques de l'auteur
      db.set(`posts/${pid}/likes/${user.uid}`, {
        userId: user.uid, username: user.username, displayName: user.displayName,
        postOwnerId: String(post.data.userId || ''), createdAt: FieldValue.serverTimestamp(),
      }),
      db.update(`posts/${pid}`, { likesCount: FieldValue.increment(1) }),
    ])
  }
  return c.redirect(backTo(c))
})

app.post('/api/posts/:id/comment', async (c) => {
  const user = c.get('user')!, db = c.get('db')
  const pid = c.req.param('id')
  const body = await c.req.parseBody()
  const content = (body.content as string || '').trim()
  if (!validId(pid) || !content || content.length > 1000) return c.redirect(backTo(c))
  const post = await db.get(`posts/${pid}`)
  if (!post) return c.redirect(backTo(c))
  await db.commit([
    db.create(`posts/${pid}/comments/${db.newId()}`, {
      userId: user.uid, username: user.username, displayName: user.displayName, userAvatarUrl: user.avatarUrl,
      content, postOwnerId: String(post.data.userId || ''), createdAt: FieldValue.serverTimestamp(),
    }),
    db.update(`posts/${pid}`, { commentsCount: FieldValue.increment(1) }),
  ])
  return c.redirect(backTo(c))
})

app.post('/api/posts/:id/delete', async (c) => {
  const user = c.get('user')!, db = c.get('db')
  const pid = c.req.param('id')
  if (!validId(pid)) return c.redirect('/')
  const post = await db.get(`posts/${pid}`)
  // Seul l'auteur peut supprimer (vérifié aussi par les règles Firestore).
  // Les commentaires et « J'aime » sont effacés par la fonction serveur cleanupDeletedPost.
  if (post && post.data.userId === user.uid) {
    await db.commit([db.delete(`posts/${pid}`), db.update(`users/${user.uid}`, { postsCount: FieldValue.increment(-1) })])
  }
  return c.redirect('/')
})

// ─── Page post détail ───────────────────────────────────────────────────────

app.get('/post/:id', async (c) => {
  const user = c.get('user')
  if (!user) return needLogin(c)
  const db = c.get('db')
  const pid = c.req.param('id')
  const notFound = () => c.html(layout('Post introuvable', '<div class="container"><div class="card" style="text-align:center;padding:40px">Post introuvable</div></div>', user), 404)
  if (!validId(pid)) return notFound()
  const [doc, likedDoc] = await db.getAll([`posts/${pid}`, `userLikes/${user.uid}/likedPosts/${pid}`])
  if (!doc) return notFound()
  const post = toPost(doc)
  const [comments, blocked] = await Promise.all([
    db.query({ collection: 'comments', parent: `posts/${pid}`, orderBy: [['createdAt', 'asc']], limit: 200 }),
    blockedIds(db, user.uid),
  ])

  const commentsHtml = comments.filter(cm => !blocked.has(cm.data.userId)).map(({ data: cm }) => `
    <div class="comment-item">
      <a href="/profile/${esc(cm.username)}">${avatar(cm.userAvatarUrl, cm.displayName || 'Utilisateur', 32)}</a>
      <div class="comment-bubble">
        <div style="font-weight:700;font-size:13px">${esc(cm.displayName || 'Utilisateur')} <span style="font-weight:400;color:#65676B">· ${ago(cm.createdAt)}</span></div>
        <div style="font-size:14px;margin-top:2px;white-space:pre-wrap">${esc(cm.content)}</div>
      </div>
    </div>`).join('')

  const html = `
  <div class="container" style="max-width:600px">
    <a href="/" style="display:inline-flex;align-items:center;gap:4px;margin-bottom:12px;color:#65676B">← Retour</a>
    <div class="card">
      <div class="post-header">
        <a href="/profile/${esc(post.username)}">${avatar(post.avatarUrl, post.displayName)}</a>
        <div>
          <a href="/profile/${esc(post.username)}" style="font-weight:700;color:#050505">${esc(post.displayName)}</a>
          <div style="font-size:12px;color:#65676B">@${esc(post.username)} · ${ago(post.createdAt)}</div>
        </div>
      </div>
      <p style="font-size:16px;line-height:1.6;white-space:pre-wrap">${esc(post.content)}</p>
      ${post.imageUrl && isHttpUrl(post.imageUrl) ? `<img src="${esc(post.imageUrl)}" style="width:100%;border-radius:8px;margin-top:12px" alt="">` : ''}
      <div class="post-stats" style="margin-top:12px">
        <span>${post.likesCount} J'aime</span>
        <span>${post.commentsCount} commentaire${post.commentsCount>1?'s':''}</span>
      </div>
      <div class="post-actions">
        <form method="POST" action="/api/posts/${post.id}/like" style="flex:1">
          <button class="btn-like ${likedDoc?'liked':''}" type="submit" style="width:100%">${likedDoc?'❤️':'🤍'} J'aime</button>
        </form>
      </div>
    </div>

    <div class="card">
      <h3 style="margin-bottom:16px;font-size:16px">💬 Commentaires (${post.commentsCount})</h3>
      ${commentsHtml || '<p style="color:#65676B;text-align:center;padding:20px 0">Aucun commentaire. Soyez le premier !</p>'}
      <hr class="divider" style="margin:16px 0">
      <form method="POST" action="/api/posts/${post.id}/comment" style="display:flex;gap:8px;align-items:center">
        ${avatar(user.avatarUrl||null, user.displayName, 36)}
        <input name="content" placeholder="Écrire un commentaire…" required maxlength="1000" style="flex:1;border-radius:20px;padding:10px 16px">
        <button type="submit" style="background:#1877F2;color:#fff;border:none;border-radius:20px;padding:10px 18px;cursor:pointer;font-weight:600">Envoyer</button>
      </form>
    </div>
  </div>`

  return c.html(layout('Publication', html, user))
})

// ─── Profil ─────────────────────────────────────────────────────────────────

app.get('/profile/:username', async (c) => {
  const viewer = c.get('user')
  if (!viewer) return needLogin(c)
  const db = c.get('db')
  const username = c.req.param('username').toLowerCase()
  const found = /^[a-z0-9_]{1,30}$/.test(username)
    ? await db.query({ collection: 'users', where: [['username', '==', username]], limit: 1 }) : []
  if (!found.length) return c.html(layout('Profil introuvable', '<div class="container"><div class="card" style="padding:40px;text-align:center">Profil introuvable</div></div>', viewer), 404)
  const profileUser = toUser(found[0].id, found[0].data)
  const createdAt: Date | null = found[0].data.createdAt instanceof Date ? found[0].data.createdAt : null

  const userPosts = (await db.query({
    collection: 'posts', where: [['userId', '==', profileUser.uid]], orderBy: [['createdAt', 'desc']], limit: 20,
  })).map(toPost)

  const isOwn = viewer.uid === profileUser.uid
  const [counts, followsThem, totalPosts] = await Promise.all([
    followCounts(db, profileUser.uid),
    isOwn ? Promise.resolve(null) : db.get(`users/${viewer.uid}/following/${profileUser.uid}`).catch(() => null),
    db.count({ collection: 'posts', where: [['userId', '==', profileUser.uid]] }).catch(() => userPosts.length),
  ])
  const postsHtml = userPosts.map(p => `
    <a href="/post/${p.id}" style="display:block;text-decoration:none;color:inherit">
      <div class="card" style="margin-bottom:8px">
        <p style="font-size:15px;line-height:1.4;margin-bottom:8px;white-space:pre-wrap">${esc(p.content)}</p>
        <div style="font-size:13px;color:#65676B;display:flex;gap:16px">
          <span>❤️ ${p.likesCount}</span>
          <span>💬 ${p.commentsCount}</span>
          <span>${ago(p.createdAt)}</span>
        </div>
      </div>
    </a>`).join('')

  const html = `
  <div class="container" style="max-width:600px">
    <div class="card" style="padding:0;overflow:hidden">
      <div style="background:linear-gradient(135deg,#1877F2,#42B72A);height:120px;position:relative">
        <div style="position:absolute;bottom:-30px;left:20px">
          ${avatar(profileUser.avatarUrl, profileUser.displayName, 80)}
        </div>
        ${isOwn ? `<a href="/settings" style="position:absolute;top:12px;right:12px;background:rgba(255,255,255,.9);color:#050505;padding:6px 12px;border-radius:20px;font-size:13px;font-weight:600">✏️ Modifier</a>` : ''}
      </div>
      <div style="padding:48px 20px 20px">
        <h2 style="font-size:20px;font-weight:800">${esc(profileUser.displayName)}</h2>
        <p style="color:#65676B;margin-bottom:4px">@${esc(profileUser.username)}</p>
        ${profileUser.bio ? `<p style="margin-top:8px;font-size:14px">${esc(profileUser.bio)}</p>` : ''}
        ${createdAt ? `<p style="margin-top:8px;font-size:13px;color:#65676B">Membre depuis ${createdAt.toLocaleDateString('fr-FR')}</p>` : ''}
        <div class="counts">
          <span><b>${totalPosts}</b> publication${totalPosts > 1 ? 's' : ''}</span>
          <a href="/profile/${esc(profileUser.username)}/abonnes"><b>${counts.followers}</b> abonné${counts.followers > 1 ? 's' : ''}</a>
          <a href="/profile/${esc(profileUser.username)}/abonnements"><b>${counts.following}</b> abonnement${counts.following > 1 ? 's' : ''}</a>
        </div>
        ${isOwn ? '' : `<div style="margin-top:14px;display:flex;gap:8px;flex-wrap:wrap;align-items:center">${followButton(profileUser.uid, !!followsThem)}
          <form method="POST" action="/api/dm/${profileUser.uid}" style="display:inline"><button type="submit" class="btn-msg">💬 Message</button></form></div>`}
      </div>
    </div>
    ${SOCIAL_CSS}
    <h3 style="margin:16px 0 8px;font-size:16px">Publications (${totalPosts})</h3>
    ${postsHtml || '<div class="card" style="text-align:center;padding:32px;color:#65676B">Aucune publication</div>'}
  </div>`

  return c.html(layout(`Profil de ${profileUser.displayName}`, html, viewer))
})

// ─── Paramètres profil et compte ────────────────────────────────────────────

app.get('/settings', async (c) => {
  const user = c.get('user')
  if (!user) return needLogin(c)
  const err = c.req.query('error') || ''
  const ok = c.req.query('ok') || ''

  const db = c.get('db')
  const [profile, admin] = await Promise.all([db.get(`users/${user.uid}`).catch(() => null), isAdmin(db, user.uid)])
  const notifyActivity = profile?.data.notifyActivity !== false
  const avatarErr = c.req.query('photo') === 'err'
  const html = `
  <div class="container" style="max-width:520px">
    <div class="card" id="photo">
      <h2 style="margin-bottom:14px">📷 Photo de profil</h2>
      ${avatarErr ? '<div class="error">Cette photo n\'a pas pu être envoyée (JPEG, PNG ou WebP, 5 Mo maximum).</div>' : ''}
      <div style="display:flex;align-items:center;gap:16px;flex-wrap:wrap">
        <div id="avatar-preview">${avatar(user.avatarUrl, user.displayName, 96)}</div>
        <div style="display:flex;flex-direction:column;gap:8px;flex:1;min-width:180px">
          <form method="POST" action="/api/settings/avatar" enctype="multipart/form-data" id="avatar-form">
            <label class="btn-primary" style="display:block;text-align:center;cursor:pointer;padding:10px 16px;border-radius:8px">
              <span id="avatar-label">${user.avatarUrl ? 'Changer de photo' : 'Choisir une photo'}</span>
              <input type="file" name="photo" id="avatar-input" accept="image/jpeg,image/png,image/webp" hidden>
            </label>
          </form>
          ${user.avatarUrl ? `<form method="POST" action="/api/settings/avatar" onsubmit="return confirm('Retirer votre photo de profil ?')">
            <input type="hidden" name="action" value="remove">
            <button type="submit" style="width:100%;background:#f0f2f5;color:#050505">Retirer la photo</button>
          </form>` : ''}
        </div>
      </div>
      <p style="font-size:13px;color:#65676B;margin-top:10px">Visible sur votre profil, vos publications et vos commentaires, sur le site et dans l'appli.</p>
    </div>
    <script src="/static/media.js"></script>
    <script>SFMedia.avatarForm(document.getElementById('avatar-form'))</script>

    <div class="card">
      <h2 style="margin-bottom:20px">✏️ Modifier mon profil</h2>
      ${err ? `<div class="error">${esc(err)}</div>` : ''}
      ${ok ? `<div class="success">✅ Profil mis à jour !</div>` : ''}
      <form method="POST" action="/api/settings">
        <div style="margin-bottom:12px">
          <label style="display:block;font-weight:600;margin-bottom:6px">Nom d'affichage</label>
          <input name="display_name" value="${esc(user.displayName)}" required maxlength="60">
        </div>
        <div style="margin-bottom:12px">
          <label style="display:block;font-weight:600;margin-bottom:6px">Bio</label>
          <textarea name="bio" rows="3" maxlength="300" style="resize:none">${esc(user.bio)}</textarea>
        </div>
        <label style="display:flex;gap:10px;align-items:flex-start;margin-bottom:20px;cursor:pointer">
          <input type="checkbox" name="notify_activity" value="1" ${notifyActivity ? 'checked' : ''} style="width:20px;height:20px;flex-shrink:0;margin-top:2px">
          <span><b>Notifications d'activité sur le téléphone</b><br><span style="font-size:13px;color:#65676B">« J'aime », commentaires et nouveaux abonnés (application Android)</span></span>
        </label>
        <button type="submit" class="btn-primary">Enregistrer</button>
      </form>
      ${admin ? '<p style="margin-top:14px;text-align:center"><a href="/admin">🛡️ Administration</a></p>' : ''}
      <hr class="divider" style="margin:20px 0">
      <a href="/profile/${esc(user.username)}" style="display:block;text-align:center;color:#65676B">← Voir mon profil</a>
    </div>

    <div class="card" id="delete">
      <h3 style="margin-bottom:8px;color:#c0392b">🗑 Supprimer mon compte</h3>
      <p style="font-size:14px;color:#65676B;margin-bottom:12px">
        Seront supprimés définitivement : votre profil, vos publications, vos commentaires, vos « J'aime »
        et le contenu de vos messages de groupe. Vous quitterez tous vos groupes.
        Cela vaut aussi pour l'application Android (c'est le même compte). Action irréversible.
      </p>
      <form method="POST" action="/api/account/delete" onsubmit="return confirm('Supprimer définitivement votre compte ?')">
        <input name="password" type="password" required placeholder="Votre mot de passe, pour confirmer" autocomplete="current-password" style="margin-bottom:10px">
        <button type="submit" style="background:#fff5f5;color:#c0392b;width:100%">Supprimer définitivement mon compte</button>
      </form>
    </div>
  </div>`

  return c.html(layout('Paramètres', html, user))
})

app.post('/api/settings', async (c) => {
  const user = c.get('user')!, db = c.get('db')
  const body = await c.req.parseBody()
  const displayName = (body.display_name as string || '').trim()
  const bio = (body.bio as string || '').trim()

  if (!displayName) return c.redirect('/settings?error=Le nom ne peut pas être vide')
  if (displayName.length > 60 || bio.length > 300) return c.redirect('/settings?error=Nom (60) ou bio (300) trop long')

  await db.commit([db.update(`users/${user.uid}`, { displayName, bio, notifyActivity: body.notify_activity === '1' })])
  return c.redirect('/settings?ok=1')
})

// Photo de profil : avatars/{uid}/{horodatage}.jpg dans Storage (même emplacement que l'appli).
// La fonction serveur syncAvatar la recopie sur les publications et efface l'ancienne.
const MAX_AVATAR_BYTES = 5 * 1024 * 1024
app.post('/api/settings/avatar', async (c) => {
  const user = c.get('user')!, db = c.get('db')
  const body = await c.req.parseBody()
  const json = (c.req.header('accept') || '').includes('application/json')
  const fail = () => json ? c.json({ ok: false }, 400) : c.redirect('/settings?photo=err#photo')
  if (body.action === 'remove') {
    await db.commit([db.update(`users/${user.uid}`, { avatarUrl: '', avatarPath: '' })])
    return json ? c.json({ ok: true, url: '' }) : c.redirect('/settings#photo')
  }
  const file = body.photo
  if (!(file instanceof File) || !file.size) return fail()
  const type = baseType(file.type), ext = MEDIA_TYPES[type]
  if (!ext || !type.startsWith('image/') || file.size > MAX_AVATAR_BYTES) return fail()
  const path = `avatars/${user.uid}/${Date.now()}.${ext}`
  const storage = new Storage(c.env, c.get('idToken'))
  let url: string
  try { url = await storage.upload(path, await file.arrayBuffer(), type) } catch { return fail() }
  try {
    await db.commit([db.update(`users/${user.uid}`, { avatarUrl: url, avatarPath: path })])
  } catch (e) {
    await storage.remove(path)
    throw e
  }
  return json ? c.json({ ok: true, url }) : c.redirect('/settings#photo')
})

app.post('/api/account/delete', async (c) => {
  const user = c.get('user')!
  const body = await c.req.parseBody()
  const password = String(body.password || '')
  const auth = new Auth(c.env)
  // 1. Confirmation par mot de passe (donne aussi un jeton récent, exigé pour supprimer un compte)
  let t
  try {
    const email = await auth.lookupEmail(c.get('idToken'))
    t = await auth.signIn(email, password)
    if (t.uid !== user.uid) throw new Error()
  } catch {
    return c.redirect('/settings?error=' + encodeURIComponent('Mot de passe incorrect') + '#delete')
  }
  // 2. Nettoyage (même logique que l'application Android)
  const db = new Firestore(c.env, t.idToken)
  await leaveAllGroups(db, user).catch(() => {})
  // Chaque catégorie est supprimée séparément : un refus n'empêche pas le reste
  const remove = async (paths: string[]) => {
    for (let i = 0; i < paths.length; i += 400) await db.commit(paths.slice(i, i + 400).map(p => db.delete(p))).catch(() => {})
  }
  const posts = await db.query({ collection: 'posts', where: [['userId', '==', user.uid]], limit: 300 }).catch((): Doc[] => [])
  await remove(posts.map(d => d.path))
  for (const sub of ['devices', 'blocked', 'following', 'followers', 'activity']) {
    const docs = await db.query({ collection: sub, parent: `users/${user.uid}`, limit: 2000 }).catch((): Doc[] => [])
    // Se retirer aussi des listes d'abonnés des personnes suivies
    if (sub === 'following') await remove(docs.map(d => `users/${d.id}/followers/${user.uid}`))
    await remove(docs.map(d => d.path))
  }
  await db.commit([db.delete(`users/${user.uid}`)]).catch(() => {})
  // 3. Suppression du compte ; la fonction serveur cleanupDeletedUser termine le ménage
  await auth.deleteAccount(t.idToken)
  clearSession(c)
  return c.redirect('/auth?deleted=1')
})

// Page publique exigée par Google Play : comment supprimer son compte
app.get('/suppression-compte', (c) => {
  const user = c.get('user')
  return c.html(layout('Supprimer son compte', `
  <div class="container" style="max-width:600px">
    <div class="card" style="padding:24px">
      <h2 style="margin-bottom:12px">Supprimer votre compte SocialFeed</h2>
      <p style="margin-bottom:12px">Votre compte est le même sur le site et sur l'application Android. Vous pouvez le supprimer à tout moment :</p>
      <ol style="margin:0 0 12px 20px;line-height:1.8">
        <li><b>Sur le site</b> : connectez-vous, puis <a href="/settings#delete">Paramètres → Supprimer mon compte</a>.</li>
        <li><b>Dans l'application Android</b> : bouton Profil → <b>Supprimer mon compte</b>.</li>
      </ol>
      <p style="margin-bottom:8px"><b>Données supprimées</b> : profil, publications, commentaires, « J'aime », contenu des messages de groupe, appareils enregistrés pour les notifications, liste des personnes bloquées.</p>
      <p style="margin-bottom:8px"><b>Données conservées</b> : les signalements que vous avez envoyés (sans votre profil) peuvent être conservés le temps de leur traitement par la modération.</p>
      <p>La suppression est immédiate et définitive.</p>
      ${user ? '' : '<a href="/auth?next=/settings" class="btn-primary" style="display:block;text-align:center;margin-top:16px;border-radius:8px">Se connecter pour supprimer mon compte</a>'}
    </div>
  </div>`, user || undefined))
})

// ─── Notifications ──────────────────────────────────────────────────────────

app.get('/notifications', async (c) => {
  const user = c.get('user')
  if (!user) return needLogin(c)
  const db = c.get('db')

  // « J'aime » et commentaires reçus sur mes publications (requêtes sur toutes les publications)
  const [likes, comments, followers, mine] = await Promise.all([
    db.query({ collection: 'likes', group: true, where: [['postOwnerId', '==', user.uid]], orderBy: [['createdAt', 'desc']], limit: 30 }),
    db.query({ collection: 'comments', group: true, where: [['postOwnerId', '==', user.uid]], orderBy: [['createdAt', 'desc']], limit: 30 }),
    db.query({ collection: 'followers', parent: `users/${user.uid}`, orderBy: [['createdAt', 'desc']], limit: 30 }),
    followingIds(db, user.uid),
  ])
  // Les notifications sont « vues » : la pastille 🔔 repart de zéro
  await db.commit([db.update(`users/${user.uid}`, { notificationsSeenAt: FieldValue.serverTimestamp() })]).catch(() => {})
  const iFollow = new Set(mine)
  const postIdOf = (d: Doc) => d.path.split('/')[1]
  const notifs = [
    ...likes.map(d => ({ type: 'like', d })),
    ...comments.map(d => ({ type: 'comment', d })),
    ...followers.map(d => ({ type: 'follow', d })),
  ].filter(n => n.d.data.userId !== user.uid)
    .sort((a, b) => (b.d.data.createdAt?.getTime?.() || 0) - (a.d.data.createdAt?.getTime?.() || 0)).slice(0, 30)

  const notifsHtml = notifs.length === 0
    ? '<div class="card" style="text-align:center;padding:40px;color:#65676B">Aucune notification</div>'
    : notifs.map(({ type, d }) => {
      const n = d.data
      const name = n.displayName || 'Quelqu\'un'
      return `
      <div class="card" style="display:flex;align-items:center;gap:12px;padding:12px 16px">
        <a href="/profile/${esc(n.username)}">${avatar(n.userAvatarUrl, name, 44)}</a>
        <div style="flex:1">
          <span style="font-weight:700">${esc(name)}</span>
          ${type === 'like'
            ? ` a aimé votre <a href="/post/${postIdOf(d)}">publication</a>`
            : type === 'follow' ? ' s\'est abonné(e) à vous'
            : ` a commenté : <em>"${esc(n.content)}"</em> sur votre <a href="/post/${postIdOf(d)}">publication</a>`}
          <div style="font-size:12px;color:#65676B;margin-top:2px">${ago(n.createdAt)}</div>
        </div>
        ${type === 'follow' && !iFollow.has(n.userId) ? followButton(n.userId, false, true) : `<span style="font-size:20px">${type==='like'?'❤️':type==='follow'?'👤':'💬'}</span>`}
      </div>`}).join('')

  const html = `
  <div class="container" style="max-width:600px">
    <h2 style="margin-bottom:16px">🔔 Notifications</h2>
    ${notifsHtml}
  </div>
  ${SOCIAL_CSS}`

  return c.html(layout('Notifications', html, user))
})

// ─── Analytics (statistiques du créateur) ───────────────────────────────────

app.get('/analytics', async (c) => {
  const user = c.get('user')
  if (!user) return needLogin(c)
  const db = c.get('db')

  const [myPosts, likeDocs, commentDocs, followerDocs, admin] = await Promise.all([
    db.query({ collection: 'posts', where: [['userId', '==', user.uid]], limit: 500 }),
    db.query({ collection: 'likes', group: true, where: [['postOwnerId', '==', user.uid]], limit: 3000 }),
    db.query({ collection: 'comments', group: true, where: [['postOwnerId', '==', user.uid]], limit: 3000 }),
    db.query({ collection: 'followers', parent: `users/${user.uid}`, limit: 5000 }),
    isAdmin(db, user.uid),
  ])
  // Interactions des autres membres uniquement
  type Ev = { postId: string; uid: string; username: string; name: string; at: number; kind: 'like' | 'comment' }
  const events: Ev[] = [
    ...likeDocs.map(d => ({ d, kind: 'like' as const })),
    ...commentDocs.map(d => ({ d, kind: 'comment' as const })),
  ].filter(({ d }) => d.data.userId && d.data.userId !== user.uid).map(({ d, kind }) => ({
    postId: d.path.split('/')[1], uid: d.data.userId, username: String(d.data.username || ''),
    name: String(d.data.displayName || 'Membre'), at: d.data.createdAt instanceof Date ? d.data.createdAt.getTime() : 0, kind,
  }))

  const now = Date.now(), DAY = 86400000
  const t = {
    posts: myPosts.length,
    likes: events.filter(e => e.kind === 'like').length,
    comments: events.filter(e => e.kind === 'comment').length,
    reach: new Set(events.map(e => e.uid)).size,
  }
  const cur = events.filter(e => e.at >= now - 7 * DAY).length
  const prev = events.filter(e => e.at >= now - 14 * DAY && e.at < now - 7 * DAY).length
  const perPost = t.posts ? ((t.likes + t.comments) / t.posts) : 0
  const followedAt = followerDocs.map(d => (d.data.createdAt instanceof Date ? d.data.createdAt.getTime() : 0))
  const newFollowers = followedAt.filter(x => x >= now - 7 * DAY).length
  const prevFollowers = followedAt.filter(x => x >= now - 14 * DAY && x < now - 7 * DAY).length
  const delta = prev ? Math.round((cur - prev) / prev * 100) : null

  // Série journalière complète (jours sans activité = 0), en UTC
  const byDay = new Map<string, number>()
  for (const e of events) { const d = new Date(e.at).toISOString().slice(0, 10); byDay.set(d, (byDay.get(d) || 0) + 1) }
  const days: { d: string; n: number }[] = []
  for (let i = 13; i >= 0; i--) {
    const d = new Date(now - i * DAY).toISOString().slice(0, 10)
    days.push({ d, n: byDay.get(d) || 0 })
  }
  const max = Math.max(1, ...days.map(x => x.n))
  const fmtDay = (d: string) => new Date(d + 'T00:00:00Z').toLocaleDateString('fr-FR', { day: 'numeric', month: 'short', timeZone: 'UTC' })

  const tile = (label: string, value: string, sub = '') => `
    <div class="stat-tile">
      <div class="stat-label">${label}</div>
      <div class="stat-value">${value}</div>
      ${sub ? `<div class="stat-sub">${sub}</div>` : ''}
    </div>`

  const trend = delta === null ? 'pas de période de comparaison'
    : `${delta >= 0 ? '▲' : '▼'} ${Math.abs(delta)} % vs 7 jours précédents`

  const bars = days.map(x => `
      <div class="bar-col" tabindex="0" data-tip="${fmtDay(x.d)} : ${x.n} interaction${x.n > 1 ? 's' : ''}">
        <div class="bar" style="height:${x.n ? Math.max(4, Math.round(x.n / max * 100)) : 0}%"></div>
      </div>`).join('')

  // Meilleures publications : commentaire = 2 points, « J'aime » = 1
  const score = new Map<string, { likes: number; comments: number }>()
  for (const e of events) {
    const s = score.get(e.postId) || { likes: 0, comments: 0 }
    e.kind === 'like' ? s.likes++ : s.comments++
    score.set(e.postId, s)
  }
  const top = myPosts.map(d => ({ id: d.id, content: String(d.data.content || ''), at: d.data.createdAt?.getTime?.() || 0, ...(score.get(d.id) || { likes: 0, comments: 0 }) }))
    .sort((a, b) => (b.likes + 2 * b.comments) - (a.likes + 2 * a.comments) || b.at - a.at).slice(0, 5)

  const fanMap = new Map<string, { username: string; name: string; n: number }>()
  for (const e of events) {
    const f = fanMap.get(e.uid) || { username: e.username, name: e.name, n: 0 }
    f.n++; fanMap.set(e.uid, f)
  }
  const fans = [...fanMap.values()].sort((a, b) => b.n - a.n).slice(0, 5)

  const topHtml = top.length === 0
    ? '<p class="muted">Publiez pour voir vos meilleures publications ici.</p>'
    : top.map((p, i) => `
      <a href="/post/${p.id}" class="rank-row">
        <span class="rank">${i + 1}</span>
        <span class="rank-text">${esc(p.content.length > 80 ? p.content.slice(0, 80) + '…' : p.content)}</span>
        <span class="rank-meta">${p.likes} ❤️ · ${p.comments} 💬</span>
      </a>`).join('')

  const fansHtml = fans.length === 0
    ? '<p class="muted">Aucune interaction pour l\'instant.</p>'
    : fans.map(f => `
      <a href="/profile/${esc(f.username)}" class="rank-row">
        ${avatar(null, f.name, 32)}
        <span class="rank-text">${esc(f.name)}</span>
        <span class="rank-meta">${f.n} interaction${f.n > 1 ? 's' : ''}</span>
      </a>`).join('')

  const html = `
  <style>
    .stat-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:12px;margin-bottom:12px}
    .stat-tile{background:#fff;border-radius:12px;padding:14px 16px;box-shadow:0 1px 3px rgba(0,0,0,.1)}
    .stat-label{font-size:13px;color:#65676B}
    .stat-value{font-size:28px;font-weight:800;color:#050505;margin-top:4px;font-variant-numeric:tabular-nums}
    .stat-sub{font-size:12px;color:#65676B;margin-top:2px}
    .chart{position:relative;display:flex;align-items:flex-end;gap:2px;height:160px;border-bottom:1px solid #e4e6eb;padding-top:8px}
    .bar-col{flex:1;height:100%;display:flex;align-items:flex-end;cursor:default;outline:none}
    .bar{width:100%;background:#1877F2;border-radius:4px 4px 0 0}
    .bar-col:hover .bar,.bar-col:focus .bar{background:#0B5ED7}
    .axis{display:flex;justify-content:space-between;font-size:11px;color:#65676B;margin-top:6px}
    .tip{position:absolute;pointer-events:none;background:#050505;color:#fff;font-size:12px;padding:4px 8px;border-radius:6px;white-space:nowrap;transform:translate(-50%,-120%);display:none}
    .rank-row{display:flex;align-items:center;gap:10px;padding:8px 0;border-bottom:1px solid #f0f2f5;color:#050505}
    .rank-row:last-child{border-bottom:none}
    .rank{width:22px;height:22px;border-radius:50%;background:#e7f3ff;color:#1877F2;font-weight:700;font-size:12px;display:flex;align-items:center;justify-content:center;flex-shrink:0}
    .rank-text{flex:1;font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
    .rank-meta{font-size:12px;color:#65676B;white-space:nowrap}
    .muted{color:#65676B;font-size:14px}
    details summary{cursor:pointer;font-size:13px;color:#1877F2;margin-top:10px}
    table{width:100%;border-collapse:collapse;font-size:13px;margin-top:8px}
    td,th{padding:4px 6px;text-align:left;border-bottom:1px solid #f0f2f5}
    td:last-child,th:last-child{text-align:right;font-variant-numeric:tabular-nums}
  </style>
  <div class="container">
    <h2 style="margin-bottom:16px">📊 Mes statistiques</h2>
    <div class="stat-grid">
      ${tile('Interactions (7 j)', String(cur), trend)}
      ${tile('Publications', String(t.posts))}
      ${tile('J\'aime reçus', String(t.likes))}
      ${tile('Commentaires reçus', String(t.comments))}
      ${tile('Engagement / post', perPost.toFixed(1), 'likes + commentaires')}
      ${tile('Audience touchée', String(t.reach), 'membres uniques ayant interagi')}
      ${tile('Abonnés', String(followerDocs.length), `+${newFollowers} en 7 j (${prevFollowers} les 7 j précédents)`)}
    </div>
    ${admin ? '<p style="margin-bottom:12px"><a href="/admin">🛡️ Tableau de bord administrateur →</a></p>' : ''}

    <div class="card">
      <h3 style="font-size:16px;margin-bottom:4px">Interactions reçues par jour</h3>
      <p class="muted" style="font-size:13px;margin-bottom:8px">J'aime + commentaires sur vos publications, 14 derniers jours</p>
      <div class="chart" id="chart">${bars}<div class="tip" id="tip"></div></div>
      <div class="axis"><span>${fmtDay(days[0].d)}</span><span>${fmtDay(days[13].d)}</span></div>
      <details>
        <summary>Voir les données</summary>
        <table><thead><tr><th>Jour</th><th>Interactions</th></tr></thead>
        <tbody>${days.map(x => `<tr><td>${fmtDay(x.d)}</td><td>${x.n}</td></tr>`).join('')}</tbody></table>
      </details>
    </div>

    <div class="card">
      <h3 style="font-size:16px;margin-bottom:8px">🏆 Meilleures publications</h3>
      ${topHtml}
    </div>

    <div class="card">
      <h3 style="font-size:16px;margin-bottom:8px">🤝 Membres les plus engagés</h3>
      ${fansHtml}
    </div>
  </div>
  <script>
    (function(){
      var chart=document.getElementById('chart'),tip=document.getElementById('tip');
      function show(el){var r=el.getBoundingClientRect(),cr=chart.getBoundingClientRect();
        tip.textContent=el.dataset.tip;tip.style.display='block';var hw=tip.offsetWidth/2;tip.style.left=Math.min(Math.max(r.left-cr.left+r.width/2,hw),cr.width-hw)+'px';
        tip.style.top=(el.querySelector('.bar').getBoundingClientRect().top-cr.top)+'px';tip.style.display='block'}
      chart.querySelectorAll('.bar-col').forEach(function(el){
        el.addEventListener('mouseenter',function(){show(el)});el.addEventListener('focus',function(){show(el)});
        el.addEventListener('mouseleave',function(){tip.style.display='none'});el.addEventListener('blur',function(){tip.style.display='none'});
      });
    })();
  </script>`

  return c.html(layout('Statistiques', html, user))
})

registerGroups(app, { layout, esc, avatar, ago })
registerSocial(app, { layout, esc, avatar, ago })
registerCalls(app, { layout, esc, avatar })

// ─── Manifest PWA ───────────────────────────────────────────────────────────

app.get('/manifest.json', (c) => {
  return c.json({
    name: 'SocialFeed',
    short_name: 'SocialFeed',
    description: 'Réseau social - Partagez et connectez-vous',
    start_url: '/',
    display: 'standalone',
    background_color: '#f0f2f5',
    theme_color: '#1877F2',
    orientation: 'portrait',
    icons: [
      { src: '/static/icon-192.png', sizes: '192x192', type: 'image/png' },
      { src: '/static/icon-512.png', sizes: '512x512', type: 'image/png' }
    ]
  })
})

// ─── Favicon ─────────────────────────────────────────────────────────────────

app.get('/favicon.ico', (c) => {
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32"><rect width="32" height="32" rx="6" fill="#1877F2"/><text y="24" x="16" text-anchor="middle" font-size="22" fill="white">📱</text></svg>`
  return new Response(svg, { headers: { 'Content-Type': 'image/svg+xml', 'Cache-Control': 'public,max-age=86400' } })
})

// ─── Erreurs ─────────────────────────────────────────────────────────────────

app.onError((err, c) => {
  const denied = err instanceof FirebaseError && err.denied
  if (!denied) console.error(err)
  const wantsJson = (c.req.header('accept') || '').includes('application/json')
  const msg = denied ? 'Action non autorisée' : 'Service momentanément indisponible, réessayez dans un instant'
  if (wantsJson) return c.json({ error: msg }, denied ? 403 : 503)
  return c.html(layout('Erreur', `
    <div class="container" style="text-align:center;padding-top:60px">
      <div style="font-size:64px;margin-bottom:16px">${denied ? '🔒' : '⚠️'}</div>
      <h2 style="margin-bottom:12px">${msg}</h2>
      <a href="/" class="btn-secondary" style="display:inline-block;padding:12px 24px;border-radius:8px">← Retour à l'accueil</a>
    </div>`, c.get('user') || undefined), denied ? 403 : 503)
})

app.notFound((c) => {
  return c.html(layout('Page introuvable', `
    <div class="container" style="text-align:center;padding-top:60px">
      <div style="font-size:64px;margin-bottom:16px">🔍</div>
      <h2 style="margin-bottom:12px">Page introuvable</h2>
      <a href="/" class="btn-secondary" style="display:inline-block;padding:12px 24px;border-radius:8px">← Retour à l'accueil</a>
    </div>`, c.get('user') || undefined), 404)
})

export default app
