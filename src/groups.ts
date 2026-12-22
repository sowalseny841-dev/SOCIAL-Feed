// ─── Groupes de discussion ──────────────────────────────────────────────────
// Onglet « Groupes » : discussions de groupe simples, rejoignables par un lien
// (pas de numéro de téléphone), avec réponses, épinglage, mode annonces et
// compteurs de non-lus.

import type { Hono } from 'hono'
import { getCookie } from 'hono/cookie'

type PageUser = { id: number; username: string; displayName: string; avatarUrl: string }
type Deps = {
  layout: (title: string, body: string, user?: { username: string; displayName: string; avatarUrl: string }) => string
  esc: (s: string) => string
  avatar: (url: string | null, name: string, size?: number) => string
  ago: (d: string) => string
}

export const GROUP_EMOJIS = ['💬', '👨‍👩‍👧', '⚽', '🎓', '💼', '🎉', '🙏', '🏘️', '🎮', '🎵', '🍲', '✈️']
const MAX_MEMBERS = 500
const MAX_MSG = 2000

function inviteCode(): string {
  const abc = 'abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789'
  const b = crypto.getRandomValues(new Uint8Array(10))
  return Array.from(b, x => abc[x % abc.length]).join('')
}

async function pageUser(c: any): Promise<PageUser | null> {
  const sid = getCookie(c, 'sid')
  if (!sid) return null
  const r = await c.env.DB.prepare(
    'SELECT u.id,u.username,u.display_name,u.avatar_url FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.id=? AND s.expires_at>datetime("now")'
  ).bind(sid).first()
  return r ? { id: r.id, username: r.username, displayName: r.display_name, avatarUrl: r.avatar_url || '' } : null
}

async function membership(DB: any, gid: number, uid: number): Promise<{ role: string } | null> {
  return DB.prepare('SELECT role FROM group_members WHERE group_id=? AND user_id=?').bind(gid, uid).first()
}

function sysMsg(DB: any, gid: number, text: string) {
  return DB.prepare("INSERT INTO group_messages(group_id,user_id,kind,content) VALUES(?,NULL,'system',?)").bind(gid, text)
}

const MSG_SELECT = `
  SELECT m.id, m.user_id, m.kind, m.content, m.deleted, m.created_at, m.reply_to_id,
         u.username, u.display_name,
         r.content AS r_content, r.deleted AS r_deleted, ru.display_name AS r_name
  FROM group_messages m
  LEFT JOIN users u ON u.id = m.user_id
  LEFT JOIN group_messages r ON r.id = m.reply_to_id
  LEFT JOIN users ru ON ru.id = r.user_id`

function toJson(m: any) {
  return {
    id: m.id,
    user_id: m.user_id,
    system: m.kind === 'system',
    name: m.display_name || (m.kind === 'system' ? '' : 'Ancien membre'),
    username: m.username || '',
    content: m.deleted ? '' : m.content,
    deleted: !!m.deleted,
    created_at: m.created_at,
    reply: m.reply_to_id ? { id: m.reply_to_id, name: m.r_name || '', content: m.r_deleted ? 'Message supprimé' : (m.r_content || '') } : null,
  }
}

export function registerGroups(app: Hono<any>, { layout, esc, avatar, ago }: Deps) {
  const gid = (c: any) => {
    const n = parseInt(c.req.param('id'))
    return Number.isInteger(n) ? n : -1
  }

  // ── Liste des groupes ────────────────────────────────────────────────────
  app.get('/groups', async (c) => {
    const user = await pageUser(c)
    if (!user) return c.redirect('/auth?next=/groups')
    const { results } = await c.env.DB.prepare(`
      SELECT g.id, g.name, g.emoji,
        (SELECT COUNT(*) FROM group_members WHERE group_id=g.id) AS members,
        lm.content AS last_content, lm.kind AS last_kind, lm.deleted AS last_deleted, lm.created_at AS last_at,
        lm.user_id AS last_uid, lu.display_name AS last_name,
        (SELECT COUNT(*) FROM group_messages WHERE group_id=g.id AND id>gm.last_read_id AND kind='text' AND user_id!=?1) AS unread
      FROM group_members gm
      JOIN chat_groups g ON g.id=gm.group_id
      LEFT JOIN group_messages lm ON lm.id=(SELECT MAX(id) FROM group_messages WHERE group_id=g.id)
      LEFT JOIN users lu ON lu.id=lm.user_id
      WHERE gm.user_id=?1
      ORDER BY COALESCE(lm.id,0) DESC, g.id DESC`).bind(user.id).all()

    const items = (results as any[]).map(g => {
      const who = g.last_kind === 'system' ? '' : (g.last_uid === user.id ? 'Vous : ' : (g.last_name ? g.last_name.split(' ')[0] + ' : ' : ''))
      const preview = g.last_content == null ? 'Aucun message — dites bonjour 👋'
        : g.last_deleted ? who + 'Message supprimé' : who + g.last_content
      return `
      <a href="/groups/${g.id}" class="g-row" data-name="${esc(g.name.toLowerCase())}">
        <div class="g-emoji">${esc(g.emoji)}</div>
        <div class="g-main">
          <div class="g-top"><span class="g-name">${esc(g.name)}</span><span class="g-time ${g.unread ? 'g-time-new' : ''}">${g.last_at ? ago(g.last_at) : ''}</span></div>
          <div class="g-bottom"><span class="g-preview">${esc(preview.length > 70 ? preview.slice(0, 70) + '…' : preview)}</span>${g.unread ? `<span class="g-badge">${g.unread > 99 ? '99+' : g.unread}</span>` : ''}</div>
        </div>
      </a>`
    }).join('')

    const empty = `
      <div class="card" style="text-align:center;padding:40px 20px">
        <div style="font-size:56px">👥</div>
        <h3 style="margin:12px 0 6px">Aucun groupe pour l'instant</h3>
        <p style="color:#65676B;font-size:14px;margin-bottom:16px">Créez un groupe pour votre famille, vos amis ou votre équipe.<br>Invitez-les avec un simple lien, sans numéro de téléphone.</p>
        <a href="/groups/new" class="g-cta">＋ Créer mon premier groupe</a>
      </div>`

    const html = `
    ${GROUP_CSS}
    <div class="container">
      <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:12px">
        <h2>👥 Groupes</h2>
        <a href="/groups/new" class="g-cta">＋ Nouveau groupe</a>
      </div>
      ${results.length ? `
      <input id="g-search" type="search" placeholder="🔍 Rechercher un groupe" style="margin-bottom:12px;border-radius:20px;background:#fff">
      <div class="card" style="padding:4px 0" id="g-list">${items}</div>
      <script>
        document.getElementById('g-search').addEventListener('input',function(e){
          var q=e.target.value.toLowerCase().trim();
          document.querySelectorAll('#g-list .g-row').forEach(function(r){r.style.display=r.dataset.name.indexOf(q)>=0?'':'none'});
        });
      </script>` : empty}
    </div>`
    return c.html(layout('Groupes', html, user))
  })

  // ── Création ─────────────────────────────────────────────────────────────
  app.get('/groups/new', async (c) => {
    const user = await pageUser(c)
    if (!user) return c.redirect('/auth?next=/groups/new')
    const err = c.req.query('error') || ''
    const emojis = GROUP_EMOJIS.map((e, i) => `
      <label class="emoji-pick"><input type="radio" name="emoji" value="${e}" ${i === 0 ? 'checked' : ''}><span>${e}</span></label>`).join('')
    const html = `
    ${GROUP_CSS}
    <div class="container" style="max-width:560px">
      <a href="/groups" style="display:inline-block;margin-bottom:8px">← Groupes</a>
      <div class="card" style="padding:20px">
        <h2 style="margin-bottom:16px">Nouveau groupe</h2>
        ${err ? `<div class="error">${esc(err)}</div>` : ''}
        <form method="POST" action="/api/groups">
          <label class="g-label">1. Choisissez une icône</label>
          <div class="emoji-grid">${emojis}</div>
          <label class="g-label" for="g-name">2. Donnez-lui un nom</label>
          <input id="g-name" name="name" required maxlength="50" placeholder="Ex. : Famille Diallo, Foot du dimanche…" style="margin-bottom:12px" autofocus>
          <input name="description" maxlength="200" placeholder="Description (facultatif)" style="margin-bottom:16px">
          <label class="g-label">3. Ajoutez des membres <span style="font-weight:400;color:#65676B">(facultatif)</span></label>
          <div id="chips" class="chips"></div>
          <input id="member-q" type="search" placeholder="Rechercher un nom ou @utilisateur" autocomplete="off">
          <div id="member-results" class="member-results"></div>
          <p style="font-size:13px;color:#65676B;margin:10px 0 20px">💡 Vous recevrez aussi un <b>lien d'invitation</b> à partager sur WhatsApp, SMS ou e-mail.</p>
          <button type="submit" class="btn-primary">Créer le groupe</button>
        </form>
      </div>
    </div>
    <script>SFGroups.memberPicker()</script>`
    return c.html(layout('Nouveau groupe', html, user))
  })

  app.get('/api/groups/user-search', async (c) => {
    const q = (c.req.query('q') || '').trim().replace(/^@/, '').replace(/[%_]/g, '')
    if (q.length < 1) return c.json({ users: [] })
    const { results } = await c.env.DB.prepare(
      "SELECT id, username, display_name FROM users WHERE id!=? AND (username LIKE ?2 OR display_name LIKE ?2) ORDER BY display_name LIMIT 8"
    ).bind(c.get('userId'), `%${q}%`).all()
    return c.json({ users: results })
  })

  app.post('/api/groups', async (c) => {
    const uid = c.get('userId') as number
    const body = await c.req.parseBody({ all: true })
    const name = String(body.name || '').trim()
    const description = String(body.description || '').trim().slice(0, 200)
    const emoji = GROUP_EMOJIS.includes(String(body.emoji)) ? String(body.emoji) : '💬'
    if (!name || name.length > 50) return c.redirect('/groups/new?error=Le nom est requis (50 caractères max)')
    const rawMembers = body.members == null ? [] : Array.isArray(body.members) ? body.members : [body.members]
    const memberIds = [...new Set(rawMembers.map(x => parseInt(String(x))).filter(n => Number.isInteger(n) && n !== uid))].slice(0, 50)

    const DB = c.env.DB
    const g = await DB.prepare('INSERT INTO chat_groups(name,emoji,description,invite_code,owner_id) VALUES(?,?,?,?,?) RETURNING id')
      .bind(name, emoji, description, inviteCode(), uid).first<{ id: number }>()
    if (!g) return c.redirect('/groups/new?error=Erreur, réessayez')
    const me = await DB.prepare('SELECT display_name FROM users WHERE id=?').bind(uid).first<{ display_name: string }>()
    const stmts = [
      DB.prepare("INSERT INTO group_members(group_id,user_id,role) VALUES(?,?,'admin')").bind(g.id, uid),
      sysMsg(DB, g.id, `${me?.display_name || 'Quelqu\'un'} a créé le groupe « ${name} »`),
    ]
    for (const m of memberIds) {
      stmts.push(DB.prepare("INSERT OR IGNORE INTO group_members(group_id,user_id,role) SELECT ?,id,'member' FROM users WHERE id=?").bind(g.id, m))
    }
    if (memberIds.length) {
      const ph = memberIds.map(() => '?').join(',')
      const names = await DB.prepare(`SELECT display_name FROM users WHERE id IN (${ph})`).bind(...memberIds).all<{ display_name: string }>()
      if (names.results.length) stmts.push(sysMsg(DB, g.id, `${me?.display_name} a ajouté ${names.results.map(n => n.display_name).join(', ')}`))
    }
    await DB.batch(stmts)
    return c.redirect(`/groups/${g.id}/info?created=1`)
  })

  // ── Rejoindre par lien ───────────────────────────────────────────────────
  app.get('/g/:code', async (c) => {
    const code = c.req.param('code')
    const user = await pageUser(c)
    const g = await c.env.DB.prepare(
      'SELECT g.id,g.name,g.emoji,g.description,(SELECT COUNT(*) FROM group_members WHERE group_id=g.id) AS members FROM chat_groups g WHERE invite_code=?'
    ).bind(code).first<any>()
    if (!g) return c.html(layout('Lien invalide', `<div class="container" style="text-align:center;padding-top:60px"><div style="font-size:56px">🔗</div><h2 style="margin:12px 0">Ce lien d'invitation n'est plus valide</h2><p style="color:#65676B">Demandez un nouveau lien à un membre du groupe.</p></div>`, user || undefined), 404)
    if (user && await membership(c.env.DB, g.id, user.id)) return c.redirect(`/groups/${g.id}`)

    const action = user
      ? `<form method="POST" action="/api/groups/join/${esc(code)}"><button class="btn-primary" type="submit">Rejoindre le groupe</button></form>`
      : `<a class="btn-primary" style="display:block;text-align:center;border-radius:8px;font-weight:700" href="/auth?mode=register&next=/g/${esc(code)}">Créer un compte et rejoindre</a>
         <a style="display:block;text-align:center;margin-top:12px" href="/auth?next=/g/${esc(code)}">J'ai déjà un compte</a>`
    const html = `
    <div class="container" style="max-width:420px;padding-top:40px">
      <div class="card" style="text-align:center;padding:32px 24px">
        <div style="font-size:64px;line-height:1">${esc(g.emoji)}</div>
        <p style="color:#65676B;font-size:14px;margin-top:12px">Vous êtes invité(e) à rejoindre</p>
        <h2 style="margin:4px 0 6px">${esc(g.name)}</h2>
        ${g.description ? `<p style="font-size:14px;margin-bottom:6px">${esc(g.description)}</p>` : ''}
        <p style="color:#65676B;font-size:13px;margin-bottom:24px">👥 ${g.members} membre${g.members > 1 ? 's' : ''}</p>
        ${action}
      </div>
    </div>`
    return c.html(layout(`Rejoindre ${g.name}`, html, user || undefined))
  })

  app.post('/api/groups/join/:code', async (c) => {
    const uid = c.get('userId') as number
    const DB = c.env.DB
    const g = await DB.prepare('SELECT id,(SELECT COUNT(*) FROM group_members WHERE group_id=chat_groups.id) AS members FROM chat_groups WHERE invite_code=?')
      .bind(c.req.param('code')).first<{ id: number; members: number }>()
    if (!g) return c.redirect('/groups')
    if (!(await membership(DB, g.id, uid))) {
      if (g.members >= MAX_MEMBERS) return c.redirect(`/g/${c.req.param('code')}`)
      const me = await DB.prepare('SELECT display_name FROM users WHERE id=?').bind(uid).first<{ display_name: string }>()
      await DB.batch([
        DB.prepare("INSERT OR IGNORE INTO group_members(group_id,user_id,role,last_read_id) VALUES(?,?,'member',(SELECT COALESCE(MAX(id),0) FROM group_messages WHERE group_id=?))").bind(g.id, uid, g.id),
        sysMsg(DB, g.id, `${me?.display_name} a rejoint le groupe via le lien d'invitation`),
      ])
    }
    return c.redirect(`/groups/${g.id}`)
  })

  // ── Discussion ───────────────────────────────────────────────────────────
  app.get('/groups/:id', async (c) => {
    const user = await pageUser(c)
    if (!user) return c.redirect('/auth?next=/groups')
    const id = gid(c)
    const g = await c.env.DB.prepare(
      'SELECT g.*, gm.role, (SELECT COUNT(*) FROM group_members WHERE group_id=g.id) AS members FROM chat_groups g JOIN group_members gm ON gm.group_id=g.id AND gm.user_id=? WHERE g.id=?'
    ).bind(user.id, id).first<any>()
    if (!g) return c.redirect('/groups')
    const isAdmin = g.role === 'admin'
    const canPost = !g.only_admins_post || isAdmin

    const composer = canPost ? `
      <div id="reply-bar" class="reply-bar" hidden>
        <div class="reply-quote"><b id="reply-name"></b><span id="reply-text"></span></div>
        <button type="button" id="reply-cancel" aria-label="Annuler la réponse">✕</button>
      </div>
      <form id="composer" class="composer" data-nospin>
        <textarea id="msg-input" rows="1" maxlength="${MAX_MSG}" placeholder="Écrire un message…" aria-label="Message"></textarea>
        <button type="submit" id="send-btn" aria-label="Envoyer">➤</button>
      </form>`
      : `<div class="composer-locked">📢 Seuls les administrateurs peuvent écrire dans ce groupe</div>`

    const html = `
    ${GROUP_CSS}
    <div class="chat" id="chat" data-group="${g.id}" data-me="${user.id}" data-admin="${isAdmin ? 1 : 0}">
      <header class="chat-head">
        <a href="/groups" class="chat-back" aria-label="Retour">←</a>
        <a href="/groups/${g.id}/info" class="chat-title">
          <span class="g-emoji g-emoji-sm">${esc(g.emoji)}</span>
          <span><b>${esc(g.name)}</b><small>${g.members} membre${g.members > 1 ? 's' : ''} · touchez pour les infos</small></span>
        </a>
        <button type="button" class="chat-invite" id="invite-btn" data-link="/g/${esc(g.invite_code)}" title="Inviter">＋👤</button>
      </header>
      <div id="pinned" class="pinned" hidden>
        <span>📌</span><button type="button" id="pinned-text" class="pinned-text"></button>
        ${isAdmin ? '<button type="button" id="unpin" aria-label="Désépingler">✕</button>' : ''}
      </div>
      <div id="msgs" class="msgs" aria-live="polite">
        <button type="button" id="load-older" class="load-older" hidden>Charger les messages précédents</button>
      </div>
      <button type="button" id="to-bottom" class="to-bottom" hidden>↓ Nouveaux messages</button>
      ${composer}
    </div>
    <script>SFGroups.chat()</script>`
    return c.html(layout(g.name, html, user))
  })

  // Messages (JSON) : ?after=ID (nouveaux), ?before=ID (anciens), sinon les 50 derniers
  app.get('/api/groups/:id/messages', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    if (!(await membership(DB, id, uid))) return c.json({ error: 'Pas membre' }, 403)
    const after = parseInt(c.req.query('after') || '')
    const before = parseInt(c.req.query('before') || '')
    let rows: any[]
    if (Number.isInteger(after)) {
      rows = (await DB.prepare(`${MSG_SELECT} WHERE m.group_id=? AND m.id>? ORDER BY m.id LIMIT 100`).bind(id, after).all()).results
    } else {
      const cond = Number.isInteger(before) ? 'AND m.id<?' : ''
      const st = DB.prepare(`${MSG_SELECT} WHERE m.group_id=? ${cond} ORDER BY m.id DESC LIMIT 50`)
      rows = (await (Number.isInteger(before) ? st.bind(id, before) : st.bind(id)).all()).results.reverse()
    }
    const g = await DB.prepare(`SELECT g.pinned_message_id AS pid, pm.content, pm.deleted, pu.display_name AS name
      FROM chat_groups g LEFT JOIN group_messages pm ON pm.id=g.pinned_message_id LEFT JOIN users pu ON pu.id=pm.user_id WHERE g.id=?`).bind(id).first<any>()
    const pinned = g?.pid && g.content != null && !g.deleted ? { id: g.pid, name: g.name || '', content: g.content } : null
    return c.json({ messages: rows.map(toJson), pinned, has_more: !Number.isInteger(after) && rows.length === 50 })
  })

  app.post('/api/groups/:id/messages', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    const m = await membership(DB, id, uid)
    if (!m) return c.json({ error: 'Pas membre' }, 403)
    const g = await DB.prepare('SELECT only_admins_post FROM chat_groups WHERE id=?').bind(id).first<any>()
    if (g?.only_admins_post && m.role !== 'admin') return c.json({ error: 'Seuls les administrateurs peuvent écrire' }, 403)
    const body = await c.req.json().catch(() => ({})) as any
    const content = String(body.content || '').trim()
    if (!content || content.length > MAX_MSG) return c.json({ error: 'Message vide ou trop long' }, 400)
    const replyTo = Number.isInteger(body.reply_to_id) ? body.reply_to_id : null
    const row = await DB.prepare(
      'INSERT INTO group_messages(group_id,user_id,content,reply_to_id) VALUES(?,?,?,(SELECT id FROM group_messages WHERE id=? AND group_id=?)) RETURNING id'
    ).bind(id, uid, content, replyTo, id).first<{ id: number }>()
    await DB.prepare('UPDATE group_members SET last_read_id=? WHERE group_id=? AND user_id=?').bind(row!.id, id, uid).run()
    const full = await DB.prepare(`${MSG_SELECT} WHERE m.id=?`).bind(row!.id).first()
    return c.json({ message: toJson(full) })
  })

  app.post('/api/groups/:id/messages/:mid/delete', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    const m = await membership(DB, id, uid)
    if (!m) return c.json({ error: 'Pas membre' }, 403)
    const mid = parseInt(c.req.param('mid'))
    const r = await DB.prepare(`UPDATE group_messages SET deleted=1 WHERE id=? AND group_id=? AND kind='text' AND (user_id=? OR ?=1)`)
      .bind(mid, id, uid, m.role === 'admin' ? 1 : 0).run()
    return c.json({ ok: !!r.meta.changes })
  })

  app.post('/api/groups/:id/read', async (c) => {
    const uid = c.get('userId') as number, id = gid(c)
    const body = await c.req.json().catch(() => ({})) as any
    const last = parseInt(body.last_id)
    if (Number.isInteger(last)) {
      await c.env.DB.prepare('UPDATE group_members SET last_read_id=MAX(last_read_id,?) WHERE group_id=? AND user_id=?').bind(last, id, uid).run()
    }
    return c.json({ ok: true })
  })

  app.post('/api/groups/:id/pin', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    const m = await membership(DB, id, uid)
    if (m?.role !== 'admin') return c.json({ error: 'Réservé aux administrateurs' }, 403)
    const body = await c.req.json().catch(() => ({})) as any
    const mid = Number.isInteger(body.message_id) ? body.message_id : null
    await DB.prepare("UPDATE chat_groups SET pinned_message_id=(SELECT id FROM group_messages WHERE id=? AND group_id=? AND kind='text' AND deleted=0) WHERE id=?")
      .bind(mid, id, id).run()
    return c.json({ ok: true })
  })

  // Total des non-lus (badge de la barre de navigation)
  app.get('/api/groups/unread', async (c) => {
    const r = await c.env.DB.prepare(`
      SELECT COUNT(*) AS n FROM group_members gm
      JOIN group_messages m ON m.group_id=gm.group_id AND m.id>gm.last_read_id AND m.kind='text' AND m.user_id!=gm.user_id
      WHERE gm.user_id=?`).bind(c.get('userId')).first<{ n: number }>()
    return c.json({ unread: r?.n || 0 })
  })

  // ── Infos du groupe / administration ─────────────────────────────────────
  app.get('/groups/:id/info', async (c) => {
    const user = await pageUser(c)
    if (!user) return c.redirect('/auth?next=/groups')
    const id = gid(c), DB = c.env.DB
    const g = await DB.prepare('SELECT g.*, gm.role FROM chat_groups g JOIN group_members gm ON gm.group_id=g.id AND gm.user_id=? WHERE g.id=?').bind(user.id, id).first<any>()
    if (!g) return c.redirect('/groups')
    const isAdmin = g.role === 'admin'
    const isOwner = g.owner_id === user.id
    const { results: members } = await DB.prepare(`
      SELECT u.id,u.username,u.display_name,u.avatar_url,gm.role FROM group_members gm JOIN users u ON u.id=gm.user_id
      WHERE gm.group_id=? ORDER BY gm.role='admin' DESC, u.display_name`).bind(id).all<any>()
    const link = new URL(`/g/${g.invite_code}`, c.req.url).toString()
    const created = c.req.query('created') === '1'
    const err = c.req.query('error') || ''

    const memberRows = members.map(m => `
      <div class="m-row">
        <a href="/profile/${esc(m.username)}">${avatar(m.avatar_url, m.display_name, 40)}</a>
        <div style="flex:1;min-width:0">
          <div style="font-weight:600">${esc(m.display_name)}${m.id === user.id ? ' <span style="color:#65676B;font-weight:400">(vous)</span>' : ''}</div>
          <div style="font-size:12px;color:#65676B">@${esc(m.username)}</div>
        </div>
        ${m.role === 'admin' ? '<span class="role-tag">Admin</span>' : ''}
        ${isAdmin && m.id !== user.id && m.id !== g.owner_id ? `
        <details class="m-menu"><summary aria-label="Actions">⋯</summary>
          <div>
            <form method="POST" action="/api/groups/${id}/members/${m.id}/role"><button type="submit">${m.role === 'admin' ? 'Retirer les droits admin' : 'Nommer administrateur'}</button></form>
            <form method="POST" action="/api/groups/${id}/members/${m.id}/remove" onsubmit="return confirm('Retirer ${esc(m.display_name).replace(/'/g, '')} du groupe ?')"><button type="submit" style="color:#c0392b">Retirer du groupe</button></form>
          </div>
        </details>` : ''}
      </div>`).join('')

    const emojis = GROUP_EMOJIS.map(e => `<label class="emoji-pick"><input type="radio" name="emoji" value="${e}" ${e === g.emoji ? 'checked' : ''}><span>${e}</span></label>`).join('')

    const html = `
    ${GROUP_CSS}
    <div class="container" style="max-width:600px">
      <a href="/groups/${id}" style="display:inline-block;margin-bottom:8px">← Retour à la discussion</a>
      ${created ? `<div class="success">🎉 Groupe créé ! Partagez le lien ci-dessous pour inviter vos proches.</div>` : ''}
      ${err ? `<div class="error">${esc(err)}</div>` : ''}
      <div class="card" style="text-align:center;padding:24px">
        <div style="font-size:64px;line-height:1">${esc(g.emoji)}</div>
        <h2 style="margin-top:8px">${esc(g.name)}</h2>
        ${g.description ? `<p style="color:#65676B;margin-top:4px">${esc(g.description)}</p>` : ''}
        <p style="color:#65676B;font-size:13px;margin-top:4px">👥 ${members.length} membre${members.length > 1 ? 's' : ''}${g.only_admins_post ? ' · 📢 mode annonces' : ''}</p>
      </div>

      <div class="card">
        <h3 class="g-h3">🔗 Inviter avec un lien</h3>
        <p style="font-size:13px;color:#65676B;margin-bottom:10px">Toute personne ayant ce lien peut rejoindre en un clic, même sans compte.</p>
        <div class="invite-box"><input id="invite-link" readonly value="${esc(link)}"></div>
        <div style="display:flex;gap:8px;margin-top:10px;flex-wrap:wrap">
          <button type="button" class="btn-secondary" style="flex:1" onclick="SFGroups.copy('${esc(link)}',this)">📋 Copier</button>
          <button type="button" class="btn-secondary" style="flex:1" onclick="SFGroups.share('${esc(link)}','${esc(g.name).replace(/'/g, '')}')">📤 Partager</button>
          <a class="btn-secondary" style="flex:1;text-align:center;padding:10px;border-radius:8px;font-weight:600" target="_blank" rel="noopener" href="https://wa.me/?text=${encodeURIComponent(`Rejoins le groupe « ${g.name} » sur SocialFeed : ${link}`)}">WhatsApp</a>
        </div>
        ${isAdmin ? `<form method="POST" action="/api/groups/${id}/invite/reset" onsubmit="return confirm('L\\'ancien lien ne fonctionnera plus. Continuer ?')" style="margin-top:10px"><button type="submit" class="link-btn">↻ Générer un nouveau lien (désactive l'ancien)</button></form>` : ''}
      </div>

      <div class="card">
        <h3 class="g-h3">➕ Ajouter un membre</h3>
        <form method="POST" action="/api/groups/${id}/members/add">
          <div id="chips" class="chips"></div>
          <input id="member-q" type="search" placeholder="Rechercher un nom ou @utilisateur" autocomplete="off">
          <div id="member-results" class="member-results"></div>
          <button type="submit" class="btn-primary" style="margin-top:10px">Ajouter</button>
        </form>
      </div>

      <div class="card">
        <h3 class="g-h3">👥 Membres (${members.length})</h3>
        ${memberRows}
      </div>

      ${isAdmin ? `
      <div class="card">
        <h3 class="g-h3">⚙️ Paramètres du groupe</h3>
        <form method="POST" action="/api/groups/${id}/settings">
          <div class="emoji-grid">${emojis}</div>
          <input name="name" required maxlength="50" value="${esc(g.name)}" style="margin-bottom:10px">
          <input name="description" maxlength="200" value="${esc(g.description)}" placeholder="Description" style="margin-bottom:10px">
          <label class="toggle"><input type="checkbox" name="only_admins_post" value="1" ${g.only_admins_post ? 'checked' : ''}> 📢 Mode annonces : seuls les admins peuvent écrire</label>
          <button type="submit" class="btn-primary" style="margin-top:12px">Enregistrer</button>
        </form>
      </div>` : ''}

      <div class="card">
        <form method="POST" action="/api/groups/${id}/leave" onsubmit="return confirm('Quitter ce groupe ?')">
          <button type="submit" class="danger-btn">🚪 Quitter le groupe</button>
        </form>
        ${isOwner ? `<form method="POST" action="/api/groups/${id}/delete" onsubmit="return confirm('Supprimer définitivement le groupe et tous ses messages ?')" style="margin-top:8px">
          <button type="submit" class="danger-btn">🗑️ Supprimer le groupe</button>
        </form>` : ''}
      </div>
    </div>
    <script>SFGroups.memberPicker()</script>`
    return c.html(layout(`Infos · ${g.name}`, html, user))
  })

  app.post('/api/groups/:id/members/add', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    if (!(await membership(DB, id, uid))) return c.redirect('/groups')
    const body = await c.req.parseBody({ all: true })
    const raw = body.members == null ? [] : Array.isArray(body.members) ? body.members : [body.members]
    const ids = [...new Set(raw.map(x => parseInt(String(x))).filter(n => Number.isInteger(n)))].slice(0, 50)
    if (!ids.length) return c.redirect(`/groups/${id}/info`)
    const count = await DB.prepare('SELECT COUNT(*) AS n FROM group_members WHERE group_id=?').bind(id).first<{ n: number }>()
    if ((count?.n || 0) + ids.length > MAX_MEMBERS) return c.redirect(`/groups/${id}/info?error=Limite de ${MAX_MEMBERS} membres atteinte`)
    const ph = ids.map(() => '?').join(',')
    const newOnes = (await DB.prepare(`SELECT id, display_name FROM users WHERE id IN (${ph}) AND id NOT IN (SELECT user_id FROM group_members WHERE group_id=?)`)
      .bind(...ids, id).all<{ id: number; display_name: string }>()).results
    if (newOnes.length) {
      const me = await DB.prepare('SELECT display_name FROM users WHERE id=?').bind(uid).first<{ display_name: string }>()
      await DB.batch([
        ...newOnes.map(u => DB.prepare("INSERT OR IGNORE INTO group_members(group_id,user_id,role) VALUES(?,?,'member')").bind(id, u.id)),
        sysMsg(DB, id, `${me?.display_name} a ajouté ${newOnes.map(u => u.display_name).join(', ')}`),
      ])
    }
    return c.redirect(`/groups/${id}/info`)
  })

  // Actions d'administration : vérification commune
  async function requireAdmin(c: any): Promise<{ id: number; uid: number; owner: number | null } | null> {
    const uid = c.get('userId') as number, id = gid(c)
    const r = await c.env.DB.prepare('SELECT gm.role, g.owner_id FROM group_members gm JOIN chat_groups g ON g.id=gm.group_id WHERE gm.group_id=? AND gm.user_id=?')
      .bind(id, uid).first()
    return r?.role === 'admin' ? { id, uid, owner: r.owner_id } : null
  }

  app.post('/api/groups/:id/members/:uid/remove', async (c) => {
    const a = await requireAdmin(c)
    if (!a) return c.redirect('/groups')
    const target = parseInt(c.req.param('uid'))
    if (target === a.owner || target === a.uid) return c.redirect(`/groups/${a.id}/info`)
    const DB = c.env.DB
    const t = await DB.prepare('SELECT u.display_name FROM group_members gm JOIN users u ON u.id=gm.user_id WHERE gm.group_id=? AND gm.user_id=?').bind(a.id, target).first<any>()
    if (t) await DB.batch([
      DB.prepare('DELETE FROM group_members WHERE group_id=? AND user_id=?').bind(a.id, target),
      sysMsg(DB, a.id, `${t.display_name} a été retiré(e) du groupe`),
    ])
    return c.redirect(`/groups/${a.id}/info`)
  })

  app.post('/api/groups/:id/members/:uid/role', async (c) => {
    const a = await requireAdmin(c)
    if (!a) return c.redirect('/groups')
    const target = parseInt(c.req.param('uid'))
    if (target !== a.owner && target !== a.uid) {
      await c.env.DB.prepare("UPDATE group_members SET role=CASE role WHEN 'admin' THEN 'member' ELSE 'admin' END WHERE group_id=? AND user_id=?").bind(a.id, target).run()
    }
    return c.redirect(`/groups/${a.id}/info`)
  })

  app.post('/api/groups/:id/settings', async (c) => {
    const a = await requireAdmin(c)
    if (!a) return c.redirect('/groups')
    const body = await c.req.parseBody()
    const name = String(body.name || '').trim()
    if (!name || name.length > 50) return c.redirect(`/groups/${a.id}/info?error=Nom requis (50 caractères max)`)
    const emoji = GROUP_EMOJIS.includes(String(body.emoji)) ? String(body.emoji) : '💬'
    await c.env.DB.prepare('UPDATE chat_groups SET name=?,emoji=?,description=?,only_admins_post=? WHERE id=?')
      .bind(name, emoji, String(body.description || '').trim().slice(0, 200), body.only_admins_post ? 1 : 0, a.id).run()
    return c.redirect(`/groups/${a.id}/info`)
  })

  app.post('/api/groups/:id/invite/reset', async (c) => {
    const a = await requireAdmin(c)
    if (!a) return c.redirect('/groups')
    await c.env.DB.prepare('UPDATE chat_groups SET invite_code=? WHERE id=?').bind(inviteCode(), a.id).run()
    return c.redirect(`/groups/${a.id}/info`)
  })

  app.post('/api/groups/:id/leave', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    const me = await DB.prepare('SELECT gm.role, u.display_name, g.owner_id FROM group_members gm JOIN users u ON u.id=gm.user_id JOIN chat_groups g ON g.id=gm.group_id WHERE gm.group_id=? AND gm.user_id=?')
      .bind(id, uid).first<any>()
    if (!me) return c.redirect('/groups')
    const stmts = [
      DB.prepare('DELETE FROM group_members WHERE group_id=? AND user_id=?').bind(id, uid),
      sysMsg(DB, id, `${me.display_name} a quitté le groupe`),
    ]
    // Le groupe ne reste jamais sans administrateur : on promeut le membre le plus ancien.
    stmts.push(DB.prepare(`UPDATE group_members SET role='admin' WHERE group_id=?1 AND NOT EXISTS(SELECT 1 FROM group_members WHERE group_id=?1 AND role='admin')
      AND user_id=(SELECT user_id FROM group_members WHERE group_id=?1 ORDER BY joined_at, user_id LIMIT 1)`).bind(id))
    if (me.owner_id === uid) {
      stmts.push(DB.prepare("UPDATE chat_groups SET owner_id=(SELECT user_id FROM group_members WHERE group_id=?1 AND role='admin' ORDER BY joined_at LIMIT 1) WHERE id=?1").bind(id))
    }
    await DB.batch(stmts)
    // Dernier membre parti : on supprime le groupe
    const left = await DB.prepare('SELECT COUNT(*) AS n FROM group_members WHERE group_id=?').bind(id).first<{ n: number }>()
    if (!left?.n) await DB.batch([
      DB.prepare('DELETE FROM group_messages WHERE group_id=?').bind(id),
      DB.prepare('DELETE FROM chat_groups WHERE id=?').bind(id),
    ])
    return c.redirect('/groups')
  })

  app.post('/api/groups/:id/delete', async (c) => {
    const uid = c.get('userId') as number, id = gid(c), DB = c.env.DB
    const g = await DB.prepare('SELECT 1 FROM chat_groups WHERE id=? AND owner_id=?').bind(id, uid).first()
    if (g) await DB.batch([
      DB.prepare('DELETE FROM group_messages WHERE group_id=?').bind(id),
      DB.prepare('DELETE FROM group_members WHERE group_id=?').bind(id),
      DB.prepare('DELETE FROM chat_groups WHERE id=?').bind(id),
    ])
    return c.redirect('/groups')
  })
}

const GROUP_CSS = `<style>
.g-cta{background:#1877F2;color:#fff;padding:9px 16px;border-radius:20px;font-weight:700;font-size:14px;display:inline-block}
.g-cta:hover{text-decoration:none;background:#166FE5}
.g-row{display:flex;align-items:center;gap:12px;padding:10px 14px;color:#050505;border-bottom:1px solid #f0f2f5}
.g-row:last-child{border-bottom:none}
.g-row:hover{background:#f7f8fa;text-decoration:none}
.g-emoji{width:52px;height:52px;border-radius:50%;background:#e7f3ff;display:flex;align-items:center;justify-content:center;font-size:26px;flex-shrink:0}
.g-emoji-sm{width:38px;height:38px;font-size:20px}
.g-main{flex:1;min-width:0}
.g-top,.g-bottom{display:flex;justify-content:space-between;align-items:center;gap:8px}
.g-name{font-weight:700;font-size:16px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.g-time{font-size:12px;color:#65676B;flex-shrink:0}
.g-time-new{color:#1877F2;font-weight:700}
.g-preview{font-size:14px;color:#65676B;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-top:2px}
.g-badge{background:#1877F2;color:#fff;border-radius:12px;min-width:22px;height:22px;padding:0 7px;font-size:12px;font-weight:700;display:flex;align-items:center;justify-content:center;flex-shrink:0}
.g-label{display:block;font-weight:700;font-size:14px;margin:4px 0 8px}
.g-h3{font-size:16px;margin-bottom:10px}
.emoji-grid{display:grid;grid-template-columns:repeat(6,1fr);gap:8px;margin-bottom:16px}
.emoji-pick{position:relative}
.emoji-pick input{position:absolute;inset:0;width:100%;height:100%;opacity:0;margin:0;pointer-events:none}
.emoji-pick span{display:flex;align-items:center;justify-content:center;height:48px;font-size:26px;border-radius:12px;background:#f0f2f5;cursor:pointer;border:2px solid transparent}
.emoji-pick input:checked+span{border-color:#1877F2;background:#e7f3ff}
.emoji-pick input:focus-visible+span{outline:2px solid #1877F2}
.chips{display:flex;flex-wrap:wrap;gap:6px;margin-bottom:6px}
.chip{background:#e7f3ff;color:#1877F2;border-radius:16px;padding:4px 6px 4px 12px;font-size:14px;font-weight:600;display:flex;align-items:center;gap:4px}
.chip button{background:none;padding:0 6px;color:#1877F2;font-size:14px}
.member-results{border-radius:8px;overflow:hidden}
.member-results button{display:block;width:100%;text-align:left;background:#fff;border-bottom:1px solid #f0f2f5;border-radius:0;padding:10px 12px;font-weight:400}
.member-results button:hover{background:#f0f2f5}
.m-row{display:flex;align-items:center;gap:10px;padding:8px 0;border-bottom:1px solid #f0f2f5}
.m-row:last-child{border-bottom:none}
.role-tag{font-size:11px;font-weight:700;color:#1877F2;background:#e7f3ff;padding:2px 8px;border-radius:10px}
.m-menu{position:relative}
.m-menu summary{list-style:none;cursor:pointer;font-size:20px;padding:0 8px;color:#65676B}
.m-menu summary::-webkit-details-marker{display:none}
.m-menu>div{position:absolute;right:0;top:28px;background:#fff;box-shadow:0 4px 16px rgba(0,0,0,.15);border-radius:8px;z-index:5;min-width:200px;overflow:hidden}
.m-menu>div button{display:block;width:100%;text-align:left;background:#fff;border-radius:0;font-weight:500;font-size:14px}
.m-menu>div button:hover{background:#f0f2f5}
.invite-box input{background:#f0f2f5;font-size:14px}
.link-btn{background:none;color:#1877F2;padding:4px 0;font-size:13px}
.danger-btn{background:#fff5f5;color:#c0392b;width:100%}
.toggle{display:flex;gap:8px;align-items:center;font-size:14px;cursor:pointer}
.toggle input{width:auto}
/* Discussion */
.chat{max-width:760px;margin:0 auto;height:calc(100vh - 56px);height:calc(100dvh - 56px);display:flex;flex-direction:column;background:#efeae2;position:relative}
.chat-head{display:flex;align-items:center;gap:8px;padding:8px 10px;background:#fff;border-bottom:1px solid #e4e6eb}
.chat-back{font-size:22px;padding:4px 8px;color:#050505}
.chat-title{flex:1;display:flex;align-items:center;gap:10px;color:#050505;min-width:0}
.chat-title:hover{text-decoration:none}
.chat-title b{display:block;font-size:16px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.chat-title small{display:block;font-size:12px;color:#65676B}
.chat-invite{background:#e7f3ff;color:#1877F2;padding:8px 10px;font-size:14px;border-radius:20px}
.pinned{display:flex;align-items:center;gap:8px;background:#fff;padding:8px 14px;border-bottom:1px solid #e4e6eb;font-size:14px}
.pinned-text{flex:1;text-align:left;background:none;padding:0;font-weight:400;font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:#050505}
.pinned button:last-child{background:none;padding:0 4px;color:#65676B}
.msgs{flex:1;overflow-y:auto;padding:12px 10px;display:flex;flex-direction:column;gap:2px}
.load-older{align-self:center;background:#fff;color:#1877F2;font-size:13px;padding:6px 14px;border-radius:16px;margin-bottom:8px}
.day-sep{align-self:center;background:#fff;color:#54656f;font-size:12px;padding:4px 12px;border-radius:8px;margin:10px 0 6px;box-shadow:0 1px 1px rgba(0,0,0,.06)}
.sys{align-self:center;background:#fff7d6;color:#54656f;font-size:12.5px;padding:5px 12px;border-radius:8px;margin:4px 0;text-align:center;max-width:85%}
.msg{max-width:78%;padding:6px 10px 4px;border-radius:10px;background:#fff;align-self:flex-start;box-shadow:0 1px 1px rgba(0,0,0,.08);position:relative;margin-top:2px}
.msg.mine{align-self:flex-end;background:#d9fdd3}
.msg.first{margin-top:8px}
.msg .who{font-size:13px;font-weight:700;margin-bottom:2px}
.msg .txt{font-size:15px;line-height:1.4;white-space:pre-wrap;word-wrap:break-word;overflow-wrap:anywhere}
.msg .txt.del{color:#8696a0;font-style:italic}
.msg .meta{display:flex;justify-content:flex-end;align-items:center;gap:6px;font-size:11px;color:#667781;margin-top:2px}
.msg .acts{display:none;gap:2px}
.msg:hover .acts,.msg:focus-within .acts,.msg.show-acts .acts{display:flex}
.msg .acts button{background:none;padding:0 4px;font-size:13px;color:#667781}
.msg .quote{background:rgba(0,0,0,.05);border-left:3px solid #1877F2;border-radius:6px;padding:4px 8px;margin-bottom:4px;font-size:13px;cursor:pointer;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:100%}
.msg .quote b{display:block;color:#1877F2;font-size:12px}
.msg.flash{animation:flash 1.2s}
@keyframes flash{0%,40%{background:#fff3b0}}
.to-bottom{position:absolute;right:16px;bottom:76px;background:#1877F2;color:#fff;border-radius:20px;padding:8px 14px;font-size:13px;box-shadow:0 2px 8px rgba(0,0,0,.2)}
.reply-bar{display:flex;align-items:center;gap:8px;background:#f0f2f5;padding:8px 12px;border-top:1px solid #e4e6eb}
.reply-quote{flex:1;border-left:3px solid #1877F2;padding-left:8px;font-size:13px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
.reply-quote b{display:block;color:#1877F2;font-size:12px}
.reply-bar button{background:none;padding:4px 8px;color:#65676B}
.composer{display:flex;gap:8px;align-items:flex-end;padding:8px 10px;background:#f0f2f5}
.composer textarea{flex:1;resize:none;border-radius:22px;padding:11px 16px;max-height:140px;background:#fff;border:none;font-size:16px;line-height:1.35}
.composer button{width:46px;height:46px;border-radius:50%;background:#1877F2;color:#fff;font-size:18px;padding:0;flex-shrink:0}
.composer button:disabled{background:#9ec3f7}
.composer-locked{padding:14px;text-align:center;font-size:14px;color:#54656f;background:#f0f2f5}
@media(max-width:680px){.chat{max-width:none}.msg{max-width:86%}}
</style>`
