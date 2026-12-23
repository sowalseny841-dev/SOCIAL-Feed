// ─── Client Firebase (REST) pour Cloudflare Workers ─────────────────────────
// Le site appelle Firebase Authentication et Firestore AVEC LE JETON DE L'UTILISATEUR :
// ce sont donc les règles de sécurité Firestore (android-app/firestore.rules), les mêmes
// que pour l'application Android, qui décident de ce qui est autorisé.

export type FirebaseEnv = {
  FIREBASE_PROJECT_ID: string
  FIREBASE_API_KEY: string
  /** Développement / tests uniquement, ex. "127.0.0.1:9099" */
  FIREBASE_AUTH_EMULATOR_HOST?: string
  /** Développement / tests uniquement, ex. "127.0.0.1:8080" */
  FIRESTORE_EMULATOR_HOST?: string
  /** Bucket Storage (Console Firebase → Storage), ex. "mon-projet.firebasestorage.app".
   *  Par défaut : "<ID du projet>.appspot.com" (anciens projets). */
  FIREBASE_STORAGE_BUCKET?: string
  /** Développement / tests uniquement, ex. "127.0.0.1:9199" */
  FIREBASE_STORAGE_EMULATOR_HOST?: string
}

export class FirebaseError extends Error {
  constructor(public status: number, public code: string, message?: string) { super(message || code) }
  get denied() { return this.status === 403 || this.code === 'PERMISSION_DENIED' }
}

// ── Valeurs spéciales (équivalents de FieldValue) ──────────────────────────
class Sentinel { constructor(public kind: 'serverTime' | 'increment' | 'union' | 'remove' | 'delete', public value?: any) {} }
export const FieldValue = {
  serverTimestamp: () => new Sentinel('serverTime'),
  increment: (n: number) => new Sentinel('increment', n),
  arrayUnion: (...v: any[]) => new Sentinel('union', v),
  arrayRemove: (...v: any[]) => new Sentinel('remove', v),
  delete: () => new Sentinel('delete'),
}

// ── Encodage des valeurs Firestore ─────────────────────────────────────────
function enc(v: any): any {
  if (v === null || v === undefined) return { nullValue: null }
  if (typeof v === 'boolean') return { booleanValue: v }
  if (typeof v === 'number') return Number.isInteger(v) ? { integerValue: String(v) } : { doubleValue: v }
  if (typeof v === 'string') return { stringValue: v }
  if (v instanceof Date) return { timestampValue: v.toISOString() }
  if (Array.isArray(v)) return { arrayValue: { values: v.map(enc) } }
  if (typeof v === 'object') return { mapValue: { fields: encFields(v) } }
  throw new Error('Valeur non prise en charge')
}
function encFields(o: Record<string, any>) {
  const f: Record<string, any> = {}
  for (const [k, v] of Object.entries(o)) if (!(v instanceof Sentinel)) f[k] = enc(v)
  return f
}
function dec(v: any): any {
  if ('nullValue' in v) return null
  if ('booleanValue' in v) return v.booleanValue
  if ('integerValue' in v) return Number(v.integerValue)
  if ('doubleValue' in v) return v.doubleValue
  if ('stringValue' in v) return v.stringValue
  if ('timestampValue' in v) return new Date(v.timestampValue)
  if ('arrayValue' in v) return (v.arrayValue.values || []).map(dec)
  if ('mapValue' in v) return decFields(v.mapValue.fields || {})
  if ('referenceValue' in v) return v.referenceValue
  return null
}
function decFields(f: Record<string, any>) {
  const o: Record<string, any> = {}
  for (const [k, v] of Object.entries(f)) o[k] = dec(v)
  return o
}

/** Chemin de champ Firestore : les segments non standards (ex. un uid qui commence par un chiffre) sont entre backticks. */
function fieldPath(path: string) {
  return path.split('.').map(s => /^[A-Za-z_][A-Za-z_0-9]*$/.test(s) ? s : '`' + s.replace(/[`\\]/g, m => '\\' + m) + '`').join('.')
}

export type Doc = { id: string; path: string; data: Record<string, any> }
export type Write = Record<string, any>
type Op = '==' | '!=' | '<' | '<=' | '>' | '>=' | 'array-contains' | 'in'
const OPS: Record<Op, string> = {
  '==': 'EQUAL', '!=': 'NOT_EQUAL', '<': 'LESS_THAN', '<=': 'LESS_THAN_OR_EQUAL', '>': 'GREATER_THAN',
  '>=': 'GREATER_THAN_OR_EQUAL', 'array-contains': 'ARRAY_CONTAINS', 'in': 'IN',
}
export type Query = {
  collection: string
  /** Document parent pour une sous-collection, ex. "posts/abc" */
  parent?: string
  /** Requête sur toutes les collections de ce nom (collection group) */
  group?: boolean
  where?: [string, Op, any][]
  orderBy?: [string, 'asc' | 'desc'][]
  limit?: number
}

export class Firestore {
  private root: string
  private base: string
  constructor(private env: FirebaseEnv, private token?: string) {
    this.root = `projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents`
    this.base = env.FIRESTORE_EMULATOR_HOST ? `http://${env.FIRESTORE_EMULATOR_HOST}/v1` : 'https://firestore.googleapis.com/v1'
  }

  name(path: string) { return `${this.root}/${path}` }
  /** Identifiant aléatoire de 20 caractères (comme les SDK Firebase). */
  newId() {
    const abc = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
    return Array.from(crypto.getRandomValues(new Uint8Array(20)), b => abc[b % 62]).join('')
  }

  private async call(method: string, url: string, body?: any) {
    const headers: Record<string, string> = { 'Content-Type': 'application/json' }
    if (this.token) headers.Authorization = `Bearer ${this.token}`
    const r = await fetch(`${this.base}/${url}`, { method, headers, body: body ? JSON.stringify(body) : undefined })
    const j: any = await r.json().catch(() => ({}))
    if (!r.ok) {
      const e = Array.isArray(j) ? j[0]?.error : j.error
      throw new FirebaseError(r.status, e?.status || 'UNKNOWN', e?.message)
    }
    return j
  }

  private toDoc(d: any): Doc {
    const path = d.name.slice(this.root.length + 1)
    return { id: path.split('/').pop()!, path, data: decFields(d.fields || {}) }
  }

  async get(path: string): Promise<Doc | null> {
    try { return this.toDoc(await this.call('GET', this.name(path))) }
    catch (e) { if (e instanceof FirebaseError && e.status === 404) return null; throw e }
  }

  async getAll(paths: string[]): Promise<(Doc | null)[]> {
    if (!paths.length) return []
    const res: any[] = await this.call('POST', `${this.root}:batchGet`, { documents: paths.map(p => this.name(p)) })
    const byName = new Map<string, Doc | null>()
    for (const r of res) byName.set(r.found?.name || r.missing, r.found ? this.toDoc(r.found) : null)
    return paths.map(p => byName.get(this.name(p)) ?? null)
  }

  private structured(q: Query) {
    const sq: any = { from: [{ collectionId: q.collection, ...(q.group ? { allDescendants: true } : {}) }] }
    const filters = (q.where || []).map(([f, op, v]) => ({ fieldFilter: { field: { fieldPath: fieldPath(f) }, op: OPS[op], value: enc(v) } }))
    if (filters.length === 1) sq.where = filters[0]
    else if (filters.length > 1) sq.where = { compositeFilter: { op: 'AND', filters } }
    return sq
  }

  /** Nombre de documents (agrégation côté serveur : 1 lecture facturée par tranche de 1000). */
  async count(q: Query): Promise<number> {
    const parent = q.parent ? this.name(q.parent) : this.root
    const res: any[] = await this.call('POST', `${parent}:runAggregationQuery`, {
      structuredAggregationQuery: { structuredQuery: this.structured(q), aggregations: [{ alias: 'n', count: {} }] },
    })
    const v = res.find(r => r.result)?.result?.aggregateFields?.n
    return Number(v?.integerValue || 0)
  }

  async query(q: Query): Promise<Doc[]> {
    const sq: any = { from: [{ collectionId: q.collection, ...(q.group ? { allDescendants: true } : {}) }] }
    const filters = (q.where || []).map(([f, op, v]) => ({ fieldFilter: { field: { fieldPath: fieldPath(f) }, op: OPS[op], value: enc(v) } }))
    if (filters.length === 1) sq.where = filters[0]
    else if (filters.length > 1) sq.where = { compositeFilter: { op: 'AND', filters } }
    if (q.orderBy) sq.orderBy = q.orderBy.map(([f, d]) => ({ field: { fieldPath: fieldPath(f) }, direction: d === 'desc' ? 'DESCENDING' : 'ASCENDING' }))
    if (q.limit) sq.limit = q.limit
    const parent = q.parent ? this.name(q.parent) : this.root
    const res: any[] = await this.call('POST', `${parent}:runQuery`, { structuredQuery: sq })
    return res.filter(r => r.document).map(r => this.toDoc(r.document))
  }

  // ── Écritures (appliquées ensemble, de façon atomique, par commit) ───────
  /** Crée ou remplace entièrement le document. */
  set(path: string, data: Record<string, any>): Write {
    return { update: { name: this.name(path), fields: encFields(data) }, ...this.transforms(data) }
  }
  /** Crée le document (échoue s'il existe déjà). */
  create(path: string, data: Record<string, any>): Write {
    return { ...this.set(path, data), currentDocument: { exists: false } }
  }
  /** Met à jour des champs ; les clés pointées ("unread.uid") visent un champ de map. */
  update(path: string, data: Record<string, any>): Write {
    const fields: Record<string, any> = {}
    const mask: string[] = []
    const plain: Record<string, any> = {}
    for (const [k, v] of Object.entries(data)) {
      if (v instanceof Sentinel && v.kind !== 'delete') { plain[k] = v; continue }
      mask.push(fieldPath(k))
      if (v instanceof Sentinel) continue // suppression du champ : dans le masque, absent des valeurs
      // Reconstruit l'arborescence pour les clés pointées
      const parts = k.split('.')
      let node = fields
      parts.slice(0, -1).forEach(p => {
        node[p] = node[p] || { mapValue: { fields: {} } }
        node = node[p].mapValue.fields
      })
      node[parts[parts.length - 1]] = enc(v)
    }
    const w: Write = { update: { name: this.name(path), fields }, currentDocument: { exists: true }, ...this.transforms(plain) }
    w.updateMask = { fieldPaths: mask }
    return w
  }
  /** Crée ou complète le document (sans condition d'existence). */
  upsert(path: string, data: Record<string, any>): Write {
    const w = this.update(path, data)
    delete (w as any).currentDocument
    return w
  }
  delete(path: string): Write { return { delete: this.name(path) } }

  private transforms(data: Record<string, any>) {
    const t: any[] = []
    for (const [k, v] of Object.entries(data)) {
      if (!(v instanceof Sentinel) || v.kind === 'delete') continue
      const f = fieldPath(k)
      if (v.kind === 'serverTime') t.push({ fieldPath: f, setToServerValue: 'REQUEST_TIME' })
      if (v.kind === 'increment') t.push({ fieldPath: f, increment: enc(v.value) })
      if (v.kind === 'union') t.push({ fieldPath: f, appendMissingElements: { values: v.value.map(enc) } })
      if (v.kind === 'remove') t.push({ fieldPath: f, removeAllFromArray: { values: v.value.map(enc) } })
    }
    return t.length ? { updateTransforms: t } : {}
  }

  async commit(writes: Write[]) {
    if (!writes.length) return
    await this.call('POST', `${this.root}:commit`, { writes })
  }
}

// ── Authentification ───────────────────────────────────────────────────────
export type AuthTokens = { idToken: string; refreshToken: string; uid: string; expiresIn: number }

const AUTH_MESSAGES: Record<string, string> = {
  EMAIL_EXISTS: 'Cette adresse e-mail est déjà utilisée',
  EMAIL_NOT_FOUND: 'Email ou mot de passe incorrect',
  INVALID_PASSWORD: 'Email ou mot de passe incorrect',
  INVALID_LOGIN_CREDENTIALS: 'Email ou mot de passe incorrect',
  INVALID_EMAIL: 'Adresse e-mail invalide',
  USER_DISABLED: 'Ce compte a été désactivé',
  TOO_MANY_ATTEMPTS_TRY_LATER: 'Trop de tentatives. Réessayez dans quelques minutes.',
  WEAK_PASSWORD: 'Mot de passe trop faible (8 caractères minimum)',
}
export function authMessage(e: unknown) {
  if (e instanceof FirebaseError) {
    const key = Object.keys(AUTH_MESSAGES).find(k => e.code.startsWith(k) || e.message.startsWith(k))
    if (key) return AUTH_MESSAGES[key]
  }
  return 'Service momentanément indisponible, réessayez'
}

// ── Firebase Storage (photos, messages vocaux) ──────────────────────────────
// Envoi avec le jeton de l'utilisateur : ce sont les règles android-app/storage.rules qui décident.
export const MEDIA_TYPES: Record<string, string> = {
  'image/jpeg': 'jpg', 'image/png': 'png', 'image/webp': 'webp',
  'audio/mp4': 'm4a', 'audio/m4a': 'm4a', 'audio/x-m4a': 'm4a', 'audio/aac': 'aac',
  'audio/mpeg': 'mp3', 'audio/ogg': 'ogg', 'audio/webm': 'webm',
}
export const MAX_IMAGE_BYTES = 10 * 1024 * 1024
export const MAX_AUDIO_BYTES = 15 * 1024 * 1024

export class Storage {
  private base: string
  private bucket: string
  constructor(env: FirebaseEnv, private token: string) {
    this.base = env.FIREBASE_STORAGE_EMULATOR_HOST ? `http://${env.FIREBASE_STORAGE_EMULATOR_HOST}` : 'https://firebasestorage.googleapis.com'
    this.bucket = env.FIREBASE_STORAGE_BUCKET || `${env.FIREBASE_PROJECT_ID}.appspot.com`
  }
  private obj(path: string) { return `${this.base}/v0/b/${encodeURIComponent(this.bucket)}/o/${encodeURIComponent(path)}` }

  /** Envoie un fichier et renvoie son adresse de téléchargement (même format que l'appli Android). */
  async upload(path: string, body: ArrayBuffer, contentType: string): Promise<string> {
    // Envoi « multipart » comme le SDK officiel : les métadonnées (type du fichier) accompagnent
    // les données, et les règles peuvent vérifier request.resource.contentType.
    const boundary = 'sf' + crypto.randomUUID().replace(/-/g, '')
    const multipart = new Blob([
      `--${boundary}\r\nContent-Type: application/json; charset=utf-8\r\n\r\n`,
      JSON.stringify({ name: path, contentType }),
      `\r\n--${boundary}\r\nContent-Type: ${contentType}\r\n\r\n`,
      body,
      `\r\n--${boundary}--\r\n`,
    ])
    const res = await fetch(`${this.base}/v0/b/${encodeURIComponent(this.bucket)}/o?name=${encodeURIComponent(path)}`, {
      method: 'POST',
      headers: {
        Authorization: `Firebase ${this.token}`,
        'Content-Type': `multipart/related; boundary=${boundary}`,
        'X-Goog-Upload-Protocol': 'multipart',
      },
      body: multipart,
    })
    const j: any = await res.json().catch(() => ({}))
    if (!res.ok) throw new FirebaseError(res.status, String(j?.error?.message || 'STORAGE_ERROR'))
    const token = String(j.downloadTokens || '').split(',')[0]
    return `${this.obj(path)}?alt=media${token ? '&token=' + encodeURIComponent(token) : ''}`
  }

  async remove(path: string) {
    await fetch(this.obj(path), { method: 'DELETE', headers: { Authorization: `Firebase ${this.token}` } }).catch(() => {})
  }
}

/** Type MIME sans paramètres ("audio/webm;codecs=opus" → "audio/webm"). */
export function baseType(t: string) { return String(t || '').split(';')[0].trim().toLowerCase() }

export class Auth {
  constructor(private env: FirebaseEnv) {}
  private url(service: 'identitytoolkit' | 'securetoken', path: string) {
    const host = this.env.FIREBASE_AUTH_EMULATOR_HOST
    const base = host ? `http://${host}/${service}.googleapis.com/v1` : `https://${service}.googleapis.com/v1`
    return `${base}/${path}?key=${encodeURIComponent(this.env.FIREBASE_API_KEY)}`
  }
  private async post(url: string, body: any, form = false) {
    const r = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': form ? 'application/x-www-form-urlencoded' : 'application/json' },
      body: form ? new URLSearchParams(body).toString() : JSON.stringify(body),
    })
    const j: any = await r.json().catch(() => ({}))
    if (!r.ok) throw new FirebaseError(r.status, j.error?.message || 'UNKNOWN', j.error?.message)
    return j
  }
  private tokens(j: any): AuthTokens {
    return { idToken: j.idToken || j.id_token, refreshToken: j.refreshToken || j.refresh_token, uid: j.localId || j.user_id, expiresIn: Number(j.expiresIn || j.expires_in || 3600) }
  }
  async signUp(email: string, password: string) {
    return this.tokens(await this.post(this.url('identitytoolkit', 'accounts:signUp'), { email, password, returnSecureToken: true }))
  }
  async signIn(email: string, password: string) {
    return this.tokens(await this.post(this.url('identitytoolkit', 'accounts:signInWithPassword'), { email, password, returnSecureToken: true }))
  }
  async refresh(refreshToken: string) {
    return this.tokens(await this.post(this.url('securetoken', 'token'), { grant_type: 'refresh_token', refresh_token: refreshToken }, true))
  }
  async setDisplayName(idToken: string, displayName: string) {
    await this.post(this.url('identitytoolkit', 'accounts:update'), { idToken, displayName, returnSecureToken: false })
  }
  async deleteAccount(idToken: string) {
    await this.post(this.url('identitytoolkit', 'accounts:delete'), { idToken })
  }
  async lookupEmail(idToken: string): Promise<string> {
    const j = await this.post(this.url('identitytoolkit', 'accounts:lookup'), { idToken })
    return j.users?.[0]?.email || ''
  }
}

// ── Vérification des jetons d'identité (JWT RS256 signés par Google) ───────
let jwks: { keys: Record<string, CryptoKey>; exp: number } | null = null
const JWKS_URL = 'https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com'

async function googleKey(kid: string): Promise<CryptoKey | null> {
  if (!jwks || jwks.exp < Date.now() || !jwks.keys[kid]) {
    const r = await fetch(JWKS_URL)
    const maxAge = Number(/max-age=(\d+)/.exec(r.headers.get('cache-control') || '')?.[1] || 3600)
    const j: any = await r.json()
    const keys: Record<string, CryptoKey> = {}
    for (const k of j.keys || []) {
      keys[k.kid] = await crypto.subtle.importKey('jwk', k, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify'])
    }
    jwks = { keys, exp: Date.now() + maxAge * 1000 }
  }
  return jwks.keys[kid] || null
}

function b64urlBytes(s: string) {
  const b = atob(s.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - s.length % 4) % 4))
  return Uint8Array.from(b, c => c.charCodeAt(0))
}

/** Renvoie l'uid si le jeton est valide et non expiré, sinon null. */
export async function verifyIdToken(env: FirebaseEnv, token: string): Promise<{ uid: string; exp: number } | null> {
  try {
    const [h, p, s] = token.split('.')
    const header = JSON.parse(new TextDecoder().decode(b64urlBytes(h)))
    const claims = JSON.parse(new TextDecoder().decode(b64urlBytes(p)))
    const now = Date.now() / 1000
    if (!claims.sub || claims.exp < now || claims.aud !== env.FIREBASE_PROJECT_ID
        || claims.iss !== `https://securetoken.google.com/${env.FIREBASE_PROJECT_ID}`) return null
    // L'émulateur Firebase émet des jetons non signés : vérification de signature uniquement en production
    if (!env.FIREBASE_AUTH_EMULATOR_HOST) {
      if (header.alg !== 'RS256' || claims.iat > now + 60) return null
      const key = await googleKey(header.kid)
      if (!key) return null
      const ok = await crypto.subtle.verify('RSASSA-PKCS1-v1_5', key, b64urlBytes(s), new TextEncoder().encode(`${h}.${p}`))
      if (!ok) return null
    }
    return { uid: claims.sub, exp: claims.exp }
  } catch { return null }
}
