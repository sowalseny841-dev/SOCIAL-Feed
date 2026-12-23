// ─── Abonnements, fidélisation et tableau de bord administrateur ─────────────
// Même modèle Firestore que l'application Android (android-app/.../social/Social.kt) :
//   users/{moi}/following/{lui}     { userId, username, displayName, createdAt }
//   users/{lui}/followers/{moi}     { userId, username, displayName, createdAt }
//   users/{uid}/activity/{AAAA-MM-JJ}  { day, at, platforms }   (rétention)
//   admins/{uid}                    créé à la main dans la console Firebase
import type { Hono } from 'hono'
import { Firestore, FieldValue, FirebaseError, type Doc, type Write } from './firebase'
import { icon } from './ui'

type U = { uid: string; username: string; displayName: string; avatarUrl: string }
type Deps = {
  layout: (title: string, body: string, user?: any) => string
  esc: (s: string) => string
  avatar: (url: string | null | undefined, name: string, size?: number) => string
  ago: (d: Date | string | null | undefined) => string
}

const DAY = 86400000
export const dayOf = (t: number | Date) => new Date(t).toISOString().slice(0, 10)
const validUid = (s: string) => /^[A-Za-z0-9_-]{1,128}$/.test(s)

/** Enregistre « actif aujourd'hui » (un document par jour ; sert aux statistiques de rétention). */
export function activityWrite(db: Firestore, uid: string, platform: 'web' | 'android' = 'web'): Write {
  const day = dayOf(Date.now())
  return db.upsert(`users/${uid}/activity/${day}`, {
    day, at: FieldValue.serverTimestamp(), platforms: FieldValue.arrayUnion(platform),
  })
}

export async function followingIds(db: Firestore, uid: string): Promise<string[]> {
  const docs = await db.query({ collection: 'following', parent: `users/${uid}`, limit: 1000 }).catch((): Doc[] => [])
  return docs.map(d => d.id)
}

export async function followCounts(db: Firestore, uid: string) {
  const [followers, following] = await Promise.all([
    db.count({ collection: 'followers', parent: `users/${uid}` }).catch(() => 0),
    db.count({ collection: 'following', parent: `users/${uid}` }).catch(() => 0),
  ])
  return { followers, following }
}

/** Publications des personnes suivies (requêtes « in » par paquets de 30, fusionnées). */
export async function followingFeed(db: Firestore, ids: string[], limit = 30): Promise<Doc[]> {
  const chunks: string[][] = []
  for (let i = 0; i < ids.length && chunks.length < 10; i += 30) chunks.push(ids.slice(i, i + 30))
  const lists = await Promise.all(chunks.map(ch => db.query({
    collection: 'posts', where: [['userId', 'in', ch]], orderBy: [['createdAt', 'desc']], limit,
  })))
  const time = (d: Doc) => (d.data.createdAt instanceof Date ? d.data.createdAt.getTime() : 0)
  return lists.flat().sort((a, b) => time(b) - time(a)).slice(0, limit)
}

/**
 * Personnes à suivre : d'abord les membres de mes groupes (des gens que je connais),
 * puis les personnes qui publient en ce moment.
 */
export async function suggestions(db: Firestore, me: string, exclude: Set<string>, max = 5) {
  const [groups, recent] = await Promise.all([
    db.query({ collection: 'groups', where: [['memberIds', 'array-contains', me]], limit: 30 }).catch((): Doc[] => []),
    db.query({ collection: 'posts', orderBy: [['createdAt', 'desc']], limit: 50 }).catch((): Doc[] => []),
  ])
  const reason = new Map<string, string>()
  for (const g of groups) for (const m of (g.data.memberIds || []) as string[]) if (!reason.has(m)) reason.set(m, g.data.direct === true ? 'Vous discutez ensemble' : `Dans le groupe « ${String(g.data.name || '')} »`)
  for (const p of recent) { const u = String(p.data.userId || ''); if (u && !reason.has(u)) reason.set(u, 'A publié récemment') }
  const ids = [...reason.keys()].filter(u => u !== me && !exclude.has(u)).slice(0, max * 2)
  const profiles = await db.getAll(ids.map(u => `users/${u}`))
  return profiles.filter((p): p is Doc => !!p && !!p.data.username).slice(0, max).map(p => ({
    uid: p.id, username: String(p.data.username), displayName: String(p.data.displayName || p.data.username),
    avatarUrl: String(p.data.avatarUrl || ''), reason: reason.get(p.id) || '',
  }))
}

export async function isAdmin(db: Firestore, uid: string) {
  return !!(await db.get(`admins/${uid}`).catch(() => null))
}

export function registerSocial(app: Hono<any>, { layout, esc, avatar, ago }: Deps) {
  const back = (c: any, fallback: string) => {
    const ref = c.req.header('referer') || ''
    try { const u = new URL(ref); if (u.host === new URL(c.req.url).host) return u.pathname + u.search } catch {}
    return fallback
  }

  // ── S'abonner / se désabonner ──────────────────────────────────────────────
  app.post('/api/users/:uid/follow', async (c) => {
    const me: U = c.get('user'), db: Firestore = c.get('db')
    const other = c.req.param('uid')
    const body = await c.req.parseBody().catch(() => ({} as Record<string, any>))
    const wantJson = (c.req.header('accept') || '').includes('application/json')
    const done = (ok: boolean, following: boolean, error = '') =>
      wantJson ? c.json({ ok, following, error }, ok ? 200 : 400) : c.redirect(back(c, '/'))
    if (!validUid(other) || other === me.uid) return done(false, false, 'Action impossible')
    const mine = `users/${me.uid}/following/${other}`, theirs = `users/${other}/followers/${me.uid}`
    if (body.action === 'unfollow') {
      await db.commit([db.delete(mine), db.delete(theirs)])
      return done(true, false)
    }
    const target = await db.get(`users/${other}`)
    if (!target) return done(false, false, 'Membre introuvable')
    try {
      await db.commit([
        db.set(mine, { userId: other, username: String(target.data.username || ''), displayName: String(target.data.displayName || ''), createdAt: FieldValue.serverTimestamp() }),
        db.set(theirs, { userId: me.uid, username: me.username, displayName: me.displayName, createdAt: FieldValue.serverTimestamp() }),
      ])
    } catch (e) {
      // Refusé par les règles : la personne vous a bloqué
      if (e instanceof FirebaseError && e.denied) return done(false, false, 'Impossible de suivre ce membre')
      throw e
    }
    return done(true, true)
  })

  // ── Listes d'abonnés / d'abonnements ───────────────────────────────────────
  for (const [slug, sub, title] of [['abonnes', 'followers', 'Abonnés'], ['abonnements', 'following', 'Abonnements']] as const) {
    app.get(`/profile/:username/${slug}`, async (c) => {
      const viewer: U | null = c.get('user')
      if (!viewer) return c.redirect('/auth?next=' + encodeURIComponent(new URL(c.req.url).pathname))
      const db: Firestore = c.get('db')
      const username = c.req.param('username').toLowerCase()
      const found = /^[a-z0-9_]{1,30}$/.test(username) ? await db.query({ collection: 'users', where: [['username', '==', username]], limit: 1 }) : []
      if (!found.length) return c.redirect('/')
      const owner = found[0]
      const docs = await db.query({ collection: sub, parent: `users/${owner.id}`, orderBy: [['createdAt', 'desc']], limit: 200 })
      const mineIds = new Set(await followingIds(db, viewer.uid))
      const rows = docs.map(d => {
        const x = d.data, name = String(x.displayName || x.username || 'Membre')
        const btn = d.id === viewer.uid ? '' : followButton(d.id, mineIds.has(d.id), true)
        return `<div class="card person-row">
          <a href="/profile/${esc(String(x.username || ''))}">${avatar(null, name, 44)}</a>
          <div style="flex:1;min-width:0"><a href="/profile/${esc(String(x.username || ''))}" class="post-author">${esc(name)}</a>
          <div style="font-size:13px;color:var(--muted)">@${esc(String(x.username || ''))} · depuis ${ago(x.createdAt)}</div></div>${btn}</div>`
      }).join('')
      const name = String(owner.data.displayName || owner.data.username)
      return c.html(layout(`${title} de ${name}`, `${SOCIAL_CSS}
        <div class="container" style="max-width:600px">
          <a href="/profile/${esc(username)}" class="btn-ghost" style="margin:0 0 8px -8px">${icon('back', 18)} ${esc(name)}</a>
          <h2 style="margin-bottom:12px">${title} (${docs.length})</h2>
          ${rows || `<div class="card empty">${sub === 'followers' ? 'Aucun abonné pour l\'instant' : 'Aucun abonnement pour l\'instant'}</div>`}
        </div>`, viewer))
    })
  }

  // ── Pastille 🔔 : nouveautés depuis la dernière visite des notifications ──
  app.get('/api/notifications/count', async (c) => {
    const me: U = c.get('user'), db: Firestore = c.get('db')
    const profile = await db.get(`users/${me.uid}`)
    const seen: Date = profile?.data.notificationsSeenAt instanceof Date ? profile.data.notificationsSeenAt : new Date(Date.now() - 7 * DAY)
    const [likes, comments, follows] = await Promise.all([
      db.count({ collection: 'likes', group: true, where: [['postOwnerId', '==', me.uid], ['createdAt', '>', seen]] }).catch(() => 0),
      db.count({ collection: 'comments', group: true, where: [['postOwnerId', '==', me.uid], ['createdAt', '>', seen]] }).catch(() => 0),
      db.count({ collection: 'followers', parent: `users/${me.uid}`, where: [['createdAt', '>', seen]] }).catch(() => 0),
    ])
    return c.json({ count: likes + comments + follows })
  })

  // ── Tableau de bord administrateur ─────────────────────────────────────────
  app.get('/admin', async (c) => {
    const me: U | null = c.get('user')
    if (!me) return c.redirect('/auth?next=%2Fadmin')
    const db: Firestore = c.get('db')
    if (!(await isAdmin(db, me.uid))) {
      return c.html(layout('Accès réservé', `<div class="container"><div class="card" style="text-align:center;padding:40px">
        <h2 style="margin:8px 0">Accès réservé aux administrateurs</h2>
        <p style="color:var(--muted)">Pour devenir administrateur : Console Firebase → Firestore → collection <code>admins</code>,
        document dont l'identifiant est votre UID (Authentication → Utilisateurs).</p></div></div>`, me), 403)
    }
    const now = Date.now()
    const since56 = dayOf(now - 55 * DAY)
    const [totalUsers, totalPosts, activity, newUsers, recentPosts, reports] = await Promise.all([
      db.count({ collection: 'users' }),
      db.count({ collection: 'posts' }),
      db.query({ collection: 'activity', group: true, where: [['day', '>=', since56]], limit: 20000 }),
      db.query({ collection: 'users', where: [['createdAt', '>=', new Date(now - 56 * DAY)]], limit: 5000 }),
      db.query({ collection: 'posts', where: [['createdAt', '>=', new Date(now - 28 * DAY)]], limit: 5000 }),
      db.query({ collection: 'reports', where: [['status', '==', 'open']], orderBy: [['createdAt', 'desc']], limit: 50 }).catch((): Doc[] => []),
    ])
    const stats = computeAdminStats(now, activity.map(d => ({ uid: d.path.split('/')[1], day: String(d.data.day) })),
      newUsers.map(d => ({ uid: d.id, created: d.data.createdAt instanceof Date ? d.data.createdAt.getTime() : now })),
      recentPosts.map(d => (d.data.createdAt instanceof Date ? d.data.createdAt.getTime() : now)))

    const tile = (label: string, value: string, sub = '') => `<div class="stat-tile"><div class="stat-label">${label}</div><div class="stat-value">${value}</div>${sub ? `<div class="stat-sub">${sub}</div>` : ''}</div>`
    const max = Math.max(1, ...stats.daily.map(d => d.active))
    const fmt = (d: string) => new Date(d + 'T00:00:00Z').toLocaleDateString('fr-FR', { day: 'numeric', month: 'short', timeZone: 'UTC' })
    const bars = stats.daily.map(d => `<div class="bar-col" title="${fmt(d.day)} : ${d.active} actifs, ${d.signups} inscriptions, ${d.posts} publications">
        <div class="bar" style="height:${d.active ? Math.max(3, Math.round(d.active / max * 100)) : 0}%"></div></div>`).join('')
    const pct = (v: number | null) => v === null ? '<span class="na">—</span>' : `<span class="heat" style="--p:${v}">${v} %</span>`
    const cohortRows = stats.cohorts.map(co => `<tr><td>${co.label}</td><td>${co.size}</td><td>${pct(co.d1)}</td><td>${pct(co.w1)}</td><td>${pct(co.w2)}</td><td>${pct(co.w4)}</td></tr>`).join('')
    const reportRows = reports.map(r => {
      const x = r.data
      const target = x.type === 'post' ? `<a href="/post/${esc(String(x.targetId))}">publication</a>` : x.type === 'message' ? 'message de groupe' : 'profil'
      return `<div class="card report"><div><b>${esc(String(x.reason || ''))}</b> · ${target} · ${ago(x.createdAt)}
        ${x.excerpt ? `<div class="excerpt">« ${esc(String(x.excerpt))} »</div>` : ''}
        <div class="muted">Membre visé : <code>${esc(String(x.targetUserId || ''))}</code></div></div>
        <form method="POST" action="/api/admin/reports/${r.id}" class="report-actions">
          <button name="status" value="resolved" class="btn-ok">Traité</button>
          <button name="status" value="dismissed" class="btn-no">Rejeter</button></form></div>`
    }).join('')

    return c.html(layout('Administration', `${SOCIAL_CSS}
      <div class="container" style="max-width:860px">
        <h2 style="margin-bottom:4px">Administration</h2>
        <p class="muted" style="margin-bottom:14px">Actif = a ouvert l'appli ou le site ce jour-là. Les contenus des groupes restent privés et ne sont pas comptés ici.</p>
        <div class="stat-grid">
          ${tile('Actifs aujourd\'hui', String(stats.dau), 'DAU')}
          ${tile('Actifs 7 jours', String(stats.wau), 'WAU')}
          ${tile('Actifs 28 jours', String(stats.mau), 'MAU')}
          ${tile('Fidélité', stats.mau ? Math.round(stats.dau / stats.mau * 100) + ' %' : '—', 'DAU / MAU')}
          ${tile('Membres', String(totalUsers), `+${stats.signups7} cette semaine`)}
          ${tile('Publications', String(totalPosts), `+${stats.posts7} cette semaine`)}
        </div>
        <div class="card">
          <h3 style="font-size:16px">Membres actifs par jour</h3>
          <p class="muted" style="margin-bottom:8px">28 derniers jours (survolez une barre pour le détail)</p>
          <div class="chart">${bars}</div>
          <div class="axis"><span>${fmt(stats.daily[0].day)}</span><span>${fmt(stats.daily[stats.daily.length - 1].day)}</span></div>
        </div>
        <div class="card">
          <h3 style="font-size:16px">Rétention par semaine d'inscription</h3>
          <p class="muted" style="margin-bottom:8px">Part des nouveaux membres revenus : le lendemain (J1), pendant leur 1re semaine (jours 1 à 7),
            leur 2e semaine (8 à 14) et leur 4e semaine (22 à 28). « — » : pas encore mesurable.</p>
          <div style="overflow-x:auto"><table class="cohorts"><thead><tr><th>Inscrits</th><th>Membres</th><th>J1</th><th>Sem. 1</th><th>Sem. 2</th><th>Sem. 4</th></tr></thead>
          <tbody>${cohortRows}</tbody></table></div>
        </div>
        <h3 style="margin:16px 0 8px">Signalements à traiter (${reports.length})</h3>
        ${reportRows || '<div class="card muted" style="text-align:center;padding:24px">Aucun signalement en attente.</div>'}
        ${activity.length >= 20000 ? '<p class="muted">Attention : plus de 20 000 jours d\'activité : chiffres partiels. Au-delà, exporter vers BigQuery.</p>' : ''}
      </div>`, me))
  })

  app.post('/api/admin/reports/:id', async (c) => {
    const me: U = c.get('user'), db: Firestore = c.get('db')
    const id = c.req.param('id')
    const body = await c.req.parseBody()
    const status = body.status === 'dismissed' ? 'dismissed' : 'resolved'
    if (/^[A-Za-z0-9]{1,40}$/.test(id)) {
      await db.commit([db.update(`reports/${id}`, { status, resolvedBy: me.uid, resolvedAt: FieldValue.serverTimestamp() })])
    }
    return c.redirect('/admin')
  })
}

/** Bouton « S'abonner » / « Abonné » (formulaire : fonctionne aussi sans JavaScript). */
export function followButton(uid: string, following: boolean, small = false) {
  return `<form method="POST" action="/api/users/${uid}/follow" class="follow-form">
    <input type="hidden" name="action" value="${following ? 'unfollow' : 'follow'}">
    <button type="submit" class="btn-follow${following ? ' on' : ''}${small ? ' sm' : ''}" aria-pressed="${following}">${following ? 'Abonné' : 'S\'abonner'}</button>
  </form>`
}

/** Calculs du tableau de bord (fonction pure, testée séparément). */
export function computeAdminStats(now: number, activity: { uid: string; day: string }[],
  signups: { uid: string; created: number }[], posts: number[]) {
  const daysOf = new Map<string, Set<string>>() // uid → jours actifs
  const usersOn = new Map<string, Set<string>>() // jour → uids
  for (const a of activity) {
    if (!daysOf.has(a.uid)) daysOf.set(a.uid, new Set())
    daysOf.get(a.uid)!.add(a.day)
    if (!usersOn.has(a.day)) usersOn.set(a.day, new Set())
    usersOn.get(a.day)!.add(a.uid)
  }
  const activeBetween = (from: number, to: number) => {
    const s = new Set<string>()
    for (let t = from; t <= to; t += DAY) usersOn.get(dayOf(t))?.forEach(u => s.add(u))
    return s.size
  }
  const daily = []
  for (let i = 27; i >= 0; i--) {
    const day = dayOf(now - i * DAY)
    daily.push({
      day, active: usersOn.get(day)?.size || 0,
      signups: signups.filter(s => dayOf(s.created) === day).length,
      posts: posts.filter(p => dayOf(p) === day).length,
    })
  }
  // Cohortes hebdomadaires (semaine 0 = 7 derniers jours)
  const cohorts = []
  for (let w = 7; w >= 0; w--) {
    const from = now - (w + 1) * 7 * DAY, to = now - w * 7 * DAY
    const members = signups.filter(s => s.created > from && s.created <= to)
    const rate = (a: number, b: number) => {
      // mesurable seulement si la période est terminée pour tous les membres de la cohorte
      if (to + (b + 1) * DAY > now) return null
      if (!members.length) return null
      let n = 0
      for (const m of members) {
        const days = daysOf.get(m.uid)
        if (!days) continue
        const start = Date.parse(dayOf(m.created) + 'T00:00:00Z')
        for (let k = a; k <= b; k++) if (days.has(dayOf(start + k * DAY))) { n++; break }
      }
      return Math.round(n / members.length * 100)
    }
    const fmt = (t: number) => new Date(t).toLocaleDateString('fr-FR', { day: 'numeric', month: 'short', timeZone: 'UTC' })
    cohorts.push({ label: `${fmt(from + DAY)} – ${fmt(to)}`, size: members.length, d1: rate(1, 1), w1: rate(1, 7), w2: rate(8, 14), w4: rate(22, 28) })
  }
  return {
    dau: usersOn.get(dayOf(now))?.size || 0,
    wau: activeBetween(now - 6 * DAY, now),
    mau: activeBetween(now - 27 * DAY, now),
    signups7: signups.filter(s => s.created > now - 7 * DAY).length,
    posts7: posts.filter(p => p > now - 7 * DAY).length,
    daily, cohorts: cohorts.filter(c => c.size > 0),
  }
}

export const SOCIAL_CSS = `<style>
.btn-follow{background:var(--accent);color:#fff;border-radius:999px;padding:8px 18px;font-size:14px;white-space:nowrap;border:1px solid var(--accent)}
.btn-follow:hover{background:var(--accent-strong)}
.btn-follow.on{background:#fff;color:var(--ink);border-color:var(--line)}
.btn-follow.on:hover{background:var(--bg-soft)}
.btn-msg{display:inline-flex;align-items:center;gap:6px;background:#fff;color:var(--ink);border:1px solid var(--line);border-radius:999px;padding:8px 16px;font-size:14px;white-space:nowrap}
.btn-msg:hover{background:var(--bg-soft)}
.btn-follow.sm{padding:5px 13px;font-size:13px}
.follow-form{display:inline}
.person-row{display:flex;align-items:center;gap:12px;padding:12px 16px}
.counts{display:flex;gap:20px;margin-top:14px;font-size:14px;color:var(--muted)}
.counts a,.counts span{color:var(--muted)}
.counts b{color:var(--ink)}
.counts b{font-size:16px}
.tabs{display:flex;gap:4px;margin:4px 0 12px;padding:4px;background:var(--bg-soft);border-radius:12px}
.tabs a{flex:1;text-align:center;padding:8px;font-weight:600;font-size:14px;color:var(--muted);border-radius:9px}
.tabs a.on{color:var(--ink);background:#fff;box-shadow:0 1px 2px rgba(28,28,26,.08)}
.tabs a:hover{text-decoration:none;color:var(--ink)}
.sugg h3{font-size:15px;margin-bottom:8px}
.sugg-row{display:flex;align-items:center;gap:10px;padding:8px 0;border-bottom:1px solid var(--bg-soft)}
.sugg-row:last-child{border-bottom:none}
.sugg-row small{display:block;color:var(--muted);font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.stat-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:12px;margin-bottom:12px}
.stat-tile{background:#fff;border:1px solid var(--line);border-radius:var(--radius);padding:14px 16px}
.stat-label{font-size:13px;color:var(--muted)}
.stat-value{font-size:26px;font-weight:700;letter-spacing:-.02em;margin-top:4px;font-variant-numeric:tabular-nums}
.stat-sub{font-size:12px;color:var(--muted);margin-top:2px}
.chart{display:flex;align-items:flex-end;gap:2px;height:150px;border-bottom:1px solid var(--line)}
.bar-col{flex:1;height:100%;display:flex;align-items:flex-end}
.bar{width:100%;background:var(--accent);border-radius:3px 3px 0 0}
.bar-col:hover .bar{background:var(--accent-strong)}
.axis{display:flex;justify-content:space-between;font-size:11px;color:var(--muted);margin-top:6px}
.muted{color:var(--muted);font-size:13px}
table.cohorts{width:100%;border-collapse:collapse;font-size:13px}
.cohorts th,.cohorts td{padding:6px 8px;text-align:center;border-bottom:1px solid var(--bg-soft);white-space:nowrap}
.cohorts th:first-child,.cohorts td:first-child{text-align:left}
.heat{display:inline-block;min-width:52px;padding:3px 6px;border-radius:6px;font-variant-numeric:tabular-nums;
  background:color-mix(in srgb,var(--accent) calc(var(--p) * .55%),var(--bg-soft));color:var(--ink)}
.na{color:#bcc0c4}
.report{display:flex;justify-content:space-between;gap:12px;align-items:center;flex-wrap:wrap}
.report .excerpt{font-style:italic;color:#444;margin:4px 0}
.report-actions{display:flex;gap:6px}
.btn-ok{background:var(--accent-soft);color:var(--accent);padding:8px 12px}
.btn-no{background:var(--bg-soft);color:var(--ink);padding:8px 12px}
</style>`
