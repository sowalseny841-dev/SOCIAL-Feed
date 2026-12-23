// Identité visuelle du site : icônes au trait (SVG) et feuille de style commune.
// Les emojis restent réservés à ce que les membres écrivent (et aux icônes de groupe qu'ils choisissent).

/** Tracés au trait, grille 24 × 24 (inspirés de Lucide, licence ISC). */
const PATHS: Record<string, string> = {
  home: '<path d="M3 10.5 12 3l9 7.5"/><path d="M5 9v12h5v-6h4v6h5V9"/>',
  chat: '<path d="M21 11.5a8.4 8.4 0 0 1-12.3 7.5L3 21l1.9-5.3A8.4 8.4 0 1 1 21 11.5z"/>',
  bell: '<path d="M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9"/><path d="M10.3 21a1.94 1.94 0 0 0 3.4 0"/>',
  'bell-off': '<path d="M8.7 3A6 6 0 0 1 18 8c0 2.7.4 4.6 1 6"/><path d="M17 17H3s3-2 3-9c0-.7.1-1.3.3-1.9"/><path d="M10.3 21a1.94 1.94 0 0 0 3.4 0"/><path d="m2 2 20 20"/>',
  chart: '<path d="M3 3v18h18"/><path d="M8 17v-4"/><path d="M13 17V8"/><path d="M18 17v-7"/>',
  user: '<circle cx="12" cy="8" r="4"/><path d="M4 21a8 8 0 0 1 16 0"/>',
  users: '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.9"/><path d="M16 3.1a4 4 0 0 1 0 7.8"/>',
  'user-plus': '<circle cx="9" cy="8" r="4"/><path d="M2 21a7 7 0 0 1 14 0"/><path d="M19 8v6"/><path d="M16 11h6"/>',
  logout: '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="m16 17 5-5-5-5"/><path d="M21 12H9"/>',
  plus: '<path d="M12 5v14"/><path d="M5 12h14"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/>',
  heart: '<path d="M19 14c1.5-1.5 3-3.2 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.8 0-3 .5-4.5 2-1.5-1.5-2.7-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4 3 5.5l7 7z"/>',
  comment: '<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/>',
  phone: '<path d="M22 16.9v3a2 2 0 0 1-2.2 2 19.8 19.8 0 0 1-8.6-3.1 19.5 19.5 0 0 1-6-6A19.8 19.8 0 0 1 2.1 4.2 2 2 0 0 1 4.1 2h3a2 2 0 0 1 2 1.7c.1.9.4 1.8.7 2.7a2 2 0 0 1-.5 2.1L8 9.8a16 16 0 0 0 6 6l1.3-1.3a2 2 0 0 1 2.1-.4c.9.3 1.8.6 2.7.7a2 2 0 0 1 1.7 2z"/>',
  video: '<path d="m22 8-6 4 6 4z"/><rect x="2" y="6" width="14" height="12" rx="2"/>',
  'video-off': '<path d="M10.7 6H14a2 2 0 0 1 2 2v3.3l1 1L22 8v8"/><path d="M16 16a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h2"/><path d="m2 2 20 20"/>',
  image: '<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="9" cy="9" r="2"/><path d="m21 15-3.1-3.1a2 2 0 0 0-2.8 0L6 21"/>',
  camera: '<path d="M14.5 4h-5L7.5 7H4a2 2 0 0 0-2 2v9a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2V9a2 2 0 0 0-2-2h-3.5z"/><circle cx="12" cy="13" r="3"/>',
  mic: '<rect x="9" y="2" width="6" height="12" rx="3"/><path d="M19 10v1a7 7 0 0 1-14 0v-1"/><path d="M12 18v4"/>',
  'mic-off': '<path d="M15 9.3V5a3 3 0 0 0-5.7-1.3"/><path d="M9 9v2a3 3 0 0 0 5.1 2.1"/><path d="M19 10v1a7 7 0 0 1-1.1 3.8"/><path d="M5 10v1a7 7 0 0 0 11.2 5.6"/><path d="M12 18v4"/><path d="m2 2 20 20"/>',
  send: '<path d="m22 2-7 20-4-9-9-4z"/><path d="M22 2 11 13"/>',
  key: '<circle cx="7.5" cy="15.5" r="5.5"/><path d="m21 2-9.6 9.6"/><path d="m15.5 7.5 3 3L22 7l-3-3"/>',
  settings: '<path d="M4 21v-7"/><path d="M4 10V3"/><path d="M12 21v-9"/><path d="M12 8V3"/><path d="M20 21v-5"/><path d="M20 12V3"/><path d="M1 14h6"/><path d="M9 8h6"/><path d="M17 16h6"/>',
  back: '<path d="m15 18-6-6 6-6"/>',
  x: '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  trash: '<path d="M3 6h18"/><path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6"/><path d="M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2"/>',
  pin: '<path d="M12 17v5"/><path d="M9 10.8V4h6v6.8l3 3.2H6z"/>',
  copy: '<rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/>',
  share: '<path d="M4 12v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8"/><path d="m16 6-4-4-4 4"/><path d="M12 2v13"/>',
  shield: '<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>',
  flag: '<path d="M4 22V4"/><path d="M4 15s1-1 4-1 5 2 8 2 4-1 4-1V3s-1 1-4 1-5-2-8-2-4 1-4 1"/>',
  lock: '<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>',
  check: '<path d="M20 6 9 17l-5-5"/>',
  link: '<path d="M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7"/><path d="M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7"/>',
  edit: '<path d="M12 20h9"/><path d="M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z"/>',
  compose: '<path d="M12 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"/><path d="M18.4 2.6a2.1 2.1 0 0 1 3 3L12 15l-4 1 1-4z"/>',
  volume: '<path d="M11 5 6 9H2v6h4l5 4z"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/><path d="M19 5a10 10 0 0 1 0 14"/>',
  switch: '<path d="M21 12a9 9 0 0 1-15 6.7L3 16"/><path d="M3 12a9 9 0 0 1 15-6.7L21 8"/><path d="M21 3v5h-5"/><path d="M3 21v-5h5"/>',
  more: '<circle cx="12" cy="5" r="1"/><circle cx="12" cy="12" r="1"/><circle cx="12" cy="19" r="1"/>',
  reply: '<path d="m9 14-5-5 5-5"/><path d="M4 9h10.5a5.5 5.5 0 0 1 0 11H11"/>',
  alert: '<circle cx="12" cy="12" r="10"/><path d="M12 8v4"/><path d="M12 16h.01"/>',
}

/** Icône au trait ; `label` la rend lisible par les lecteurs d'écran, sinon elle est décorative. */
export function icon(name: string, size = 20, label = ''): string {
  const p = PATHS[name] || PATHS.alert
  const a11y = label ? `role="img" aria-label="${label.replace(/"/g, '&quot;')}"` : 'aria-hidden="true"'
  return `<svg class="ico" width="${size}" height="${size}" viewBox="0 0 24 24" ${a11y}>${p}</svg>`
}

/** Les mêmes icônes pour les scripts du navigateur (public/static/*.js) : window.SF_ICON('send'). */
export const ICONS_SCRIPT = `<script>window.SF_ICONS=${JSON.stringify(PATHS)};window.SF_ICON=function(n,s){return '<svg class="ico" width="'+(s||20)+'" height="'+(s||20)+'" viewBox="0 0 24 24" aria-hidden="true">'+(SF_ICONS[n]||'')+'</svg>'}</script>`

export const BASE_CSS = `<style>
:root{
  --bg:#f6f5f1;--surface:#fff;--bg-soft:#efede7;--line:#e5e2da;
  --ink:#1c1c1a;--muted:#6a6963;--faint:#97958e;
  --accent:#0b6e55;--accent-strong:#085a45;--accent-soft:#e3f0ea;
  --danger:#b42318;--danger-soft:#fdeceb;--badge:#d92d20;--warn-soft:#fdf6e3;
  --radius:14px;--shadow:0 1px 2px rgba(28,28,26,.05),0 1px 0 rgba(28,28,26,.03)
}
*{box-sizing:border-box;margin:0;padding:0}
[hidden]{display:none!important}
html{-webkit-text-size-adjust:100%}
body{font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif;color:var(--ink);background:var(--bg);min-height:100vh;-webkit-font-smoothing:antialiased}
h1,h2,h3{line-height:1.25;letter-spacing:-.01em;font-weight:650}
h1{font-size:24px}h2{font-size:20px}h3{font-size:16px}
a{color:var(--accent);text-decoration:none}
a:hover{text-decoration:underline}
.ico{flex:none;fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round;vertical-align:-.2em}
:focus-visible{outline:2px solid var(--accent);outline-offset:2px}

/* Barre du haut ; sur téléphone, les onglets passent en bas de l'écran */
.topbar{position:sticky;top:0;z-index:100;background:rgba(255,255,255,.94);-webkit-backdrop-filter:saturate(1.5) blur(10px);backdrop-filter:saturate(1.5) blur(10px);border-bottom:1px solid var(--line)}
.topbar-in{max-width:1040px;margin:0 auto;height:56px;padding:0 16px;display:flex;align-items:center;gap:12px}
.brand{font-weight:750;font-size:19px;letter-spacing:-.03em;color:var(--ink)}
.brand:hover{text-decoration:none}
.brand span{color:var(--accent)}
.nav-links{display:flex;align-items:center;gap:2px;margin-left:auto}
.nav-links a{position:relative;display:flex;align-items:center;gap:8px;padding:8px 12px;border-radius:10px;color:var(--muted);font-size:14px;font-weight:550}
.nav-links a:hover{background:var(--bg-soft);color:var(--ink);text-decoration:none}
.nav-links a[aria-current="page"]{color:var(--ink)}
.nav-links a[aria-current="page"] .ico{color:var(--accent);stroke-width:2.1}
.nav-badge{position:absolute;top:1px;left:23px;min-width:18px;height:18px;padding:0 5px;border-radius:9px;background:var(--badge);color:#fff;font-size:11px;font-weight:700;line-height:1;display:flex;align-items:center;justify-content:center;border:2px solid #fff}
.nav-me{display:flex;align-items:center;gap:8px;margin-left:6px;padding:4px;border-radius:999px}
.nav-me:hover{background:var(--bg-soft);text-decoration:none}
.nav-out{color:var(--muted);padding:8px;border-radius:10px;display:flex}
.nav-out:hover{background:var(--bg-soft);color:var(--ink)}
.nav-login{margin-left:auto;font-weight:600}
@media(max-width:760px){
  /* backdrop-filter ferait de la barre du haut le repère des onglets « fixed » : on le retire ici */
  .topbar{-webkit-backdrop-filter:none;backdrop-filter:none;background:#fff}
  .nav-links{position:fixed;left:0;right:0;bottom:0;margin:0;z-index:100;justify-content:space-around;gap:0;background:rgba(255,255,255,.97);border-top:1px solid var(--line);padding:4px 2px calc(4px + env(safe-area-inset-bottom))}
  .nav-links a{flex:1;flex-direction:column;gap:2px;padding:6px 2px;font-size:11px;font-weight:600;border-radius:8px}
  .nav-links a .ico{width:23px;height:23px}
  .nav-badge{left:50%;top:0;margin-left:3px}
  .nav-me{display:none}
  .nav-out{margin-left:auto}
  body.tabs-bottom{padding-bottom:calc(64px + env(safe-area-inset-bottom))}
  body.no-tabs .nav-links{display:none}
}
@media(min-width:761px){.nav-links .nav-profile{display:none}}

/* Mise en page */
.container{max-width:640px;margin:0 auto;padding:20px 16px}
@media(max-width:640px){.container{padding:12px 10px}}
.page-head{display:flex;align-items:center;justify-content:space-between;gap:12px;margin:4px 2px 16px}
.page-head h1,.page-head h2{font-size:22px}
.muted{color:var(--muted)}
.card{background:var(--surface);border:1px solid var(--line);border-radius:var(--radius);padding:16px;margin-bottom:12px;box-shadow:var(--shadow)}
.empty{text-align:center;padding:40px 24px;color:var(--muted)}
.empty .ico{color:var(--faint);margin-bottom:10px}
.empty p{max-width:340px;margin:0 auto}
.divider{border:none;border-top:1px solid var(--line);margin:8px 0}

/* Formulaires et boutons */
input,textarea,select{width:100%;padding:11px 13px;border:1px solid var(--line);border-radius:10px;font:inherit;font-size:15px;color:var(--ink);background:#fff;outline:none;transition:border-color .15s,box-shadow .15s}
input:focus,textarea:focus,select:focus{border-color:var(--accent);box-shadow:0 0 0 3px var(--accent-soft)}
input::placeholder,textarea::placeholder{color:var(--faint)}
button{cursor:pointer;border:none;border-radius:10px;padding:10px 18px;font:inherit;font-size:15px;font-weight:600;transition:background .15s,color .15s}
button:disabled{opacity:.6;cursor:default}
.btn-primary{background:var(--accent);color:#fff;width:100%;padding:13px}
.btn-primary:hover{background:var(--accent-strong)}
.btn-secondary{background:var(--bg-soft);color:var(--ink)}
.btn-secondary:hover{background:var(--line)}
.btn-outline{display:block;text-align:center;border:1px solid var(--line);background:#fff;color:var(--ink);padding:12px;border-radius:10px;font-weight:600}
.btn-outline:hover{background:var(--bg-soft);text-decoration:none}
.btn-ghost{display:inline-flex;align-items:center;gap:6px;background:none;color:var(--muted);padding:8px 10px;border-radius:8px;font-weight:550;font-size:14px}
.btn-ghost:hover{background:var(--bg-soft);color:var(--ink)}
.btn-delete{background:none;color:var(--faint);padding:6px;border-radius:8px;display:inline-flex}
.btn-delete:hover{background:var(--danger-soft);color:var(--danger)}
.error{background:var(--danger-soft);border:1px solid #f5c2be;color:var(--danger);padding:11px 13px;border-radius:10px;margin-bottom:12px;font-size:14px}
.success{background:var(--accent-soft);border:1px solid #bfdccf;color:var(--accent-strong);padding:11px 13px;border-radius:10px;margin-bottom:12px;font-size:14px}
.spinner{display:inline-block;width:18px;height:18px;border:2.5px solid rgba(255,255,255,.4);border-top-color:currentColor;border-radius:50%;animation:spin .8s linear infinite;vertical-align:middle}
@keyframes spin{to{transform:rotate(360deg)}}

/* Publications */
.post-header{display:flex;align-items:center;gap:10px;margin-bottom:10px}
.post-author{font-weight:650;color:var(--ink)}
.post-sub{font-size:13px;color:var(--muted)}
.post-text{font-size:15px;line-height:1.55;white-space:pre-wrap;overflow-wrap:anywhere}
.post-img{display:block;width:100%;max-height:480px;object-fit:cover;border-radius:10px;margin-top:10px;background:var(--bg-soft)}
.post-actions{display:flex;gap:4px;margin:10px -6px -6px}
.post-actions form{display:flex}
.btn-like,.btn-comment{display:inline-flex;align-items:center;gap:6px;background:none;color:var(--muted);padding:7px 10px;border-radius:8px;font-size:14px;font-weight:550}
.btn-like:hover,.btn-comment:hover{background:var(--bg-soft);color:var(--ink)}
.btn-like.liked{color:#c4342d}
.btn-like.liked .ico{fill:currentColor}
.field{display:block;margin-bottom:14px}
.field>span{display:block;font-size:14px;font-weight:600;margin-bottom:6px}
.notif-kind{width:34px;height:34px;border-radius:50%;display:flex;align-items:center;justify-content:center;flex:none;background:var(--bg-soft);color:var(--muted)}
.notif-like{color:#c4342d;background:#fbeceb}.notif-like .ico{fill:currentColor}
.notif-follow{color:var(--accent);background:var(--accent-soft)}
.comment-item{display:flex;gap:8px;margin-bottom:10px;align-items:flex-start}
.comment-bubble{background:var(--bg-soft);border-radius:12px;padding:8px 12px;flex:1}
</style>`
