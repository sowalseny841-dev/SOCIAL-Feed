// Analyse de la page publique du tournoi.
//   node audit.mjs [--url http://…] [--out dossier]
// Sans --url : sert web-public/ en local et lit l'émulateur Firestore (FIRESTORE_EMULATOR_HOST),
// avec le tournoi de seed-live.mjs. Produit : captures (clair, sombre), inventaire des polices,
// tailles de texte et icônes, cibles tactiles trop petites, contrôle axe-core, notes Lighthouse.
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';

const here = path.dirname(fileURLToPath(import.meta.url));
const arg = (k, d) => { const i = process.argv.indexOf(k); return i > 0 ? process.argv[i + 1] : d; };
const out = path.resolve(arg('--out', path.join(here, '../../docs/audit-web')));
fs.mkdirSync(out, { recursive: true });
const chromePath = process.env.CHROME_PATH || (fs.existsSync('/opt/pw-browsers/chromium') ? '/opt/pw-browsers/chromium' : undefined);

// Petit serveur statique (avec la réécriture /t/* → index.html de Firebase Hosting)
let server, url = arg('--url');
if (!url) {
  const root = path.join(here, '../../web-public');
  const types = { '.html': 'text/html; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png' };
  server = http.createServer((req, res) => {
    let p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
    if (p.startsWith('/t/') || p === '/') p = '/index.html';
    const f = path.join(root, path.normalize(p));
    if (!f.startsWith(root) || !fs.existsSync(f)) { res.writeHead(404); return res.end('404'); }
    res.writeHead(200, { 'Content-Type': types[path.extname(f)] || 'application/octet-stream' });
    fs.createReadStream(f).pipe(res);
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const emu = process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8080';
  url = `http://127.0.0.1:${server.address().port}/t/demo5x5?emu=${emu}&project=${arg('--project', 'demo-web')}`;
}

const report = { url, date: new Date().toISOString() };
const browser = await chromium.launch({ executablePath: chromePath, args: ['--remote-debugging-port=9333'] });

for (const scheme of ['light', 'dark']) {
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, colorScheme: scheme, locale: 'fr-FR' });
  const page = await ctx.newPage();
  const errors = [];
  page.on('console', (m) => m.type() === 'error' && errors.push(m.text()));
  page.on('pageerror', (e) => errors.push(String(e)));
  await page.goto(url, { waitUntil: 'networkidle' });
  await page.waitForSelector('.card', { timeout: 10000 });
  await page.screenshot({ path: path.join(out, `page-${scheme}.png`), fullPage: true });
  report[scheme] = { consoleErrors: errors };
  if (scheme === 'dark') { await ctx.close(); continue; }

  // Polices, tailles, icônes et cibles tactiles réellement affichées
  Object.assign(report, await page.evaluate(() => {
    const fonts = {}, sizes = {}, small = [], emoji = {}, targets = [];
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, { acceptNode: (n) => /^(SCRIPT|STYLE)$/.test(n.parentElement.tagName) ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT });
    while (walker.nextNode()) {
      const n = walker.currentNode, t = n.textContent.trim(); if (!t) continue;
      const cs = getComputedStyle(n.parentElement);
      fonts[cs.fontFamily] = (fonts[cs.fontFamily] || 0) + 1;
      const px = parseFloat(cs.fontSize); sizes[px] = (sizes[px] || 0) + 1;
      if (px < 12) small.push(`${px}px : ${t.slice(0, 40)}`);
      for (const e of t.match(/\p{Extended_Pictographic}/gu) || []) emoji[e] = (emoji[e] || 0) + 1;
    }
    document.querySelectorAll('a, button, [role=button], input, select').forEach((el) => {
      const r = el.getBoundingClientRect();
      if (r.width && (r.width < 48 || r.height < 48)) targets.push(`${Math.round(r.width)}×${Math.round(r.height)} : ${el.textContent.trim().slice(0, 40)}`);
    });
    const loaded = performance.getEntriesByType('resource').map((r) => ({ name: r.name.split('?')[0], kb: Math.round(r.transferSize / 102.4) / 10 }));
    return {
      fonts, sizes, textUnder12px: small, emoji, smallTargets: targets,
      images: document.images.length, svg: document.querySelectorAll('svg').length,
      webFonts: [...document.fonts].map((f) => f.family), resources: loaded,
    };
  }));

  // Accessibilité : axe-core (règles WCAG A/AA)
  await page.addScriptTag({ path: path.join(here, 'node_modules/axe-core/axe.min.js') });
  const axe = await page.evaluate(() => window.axe.run(document, { runOnly: ['wcag2a', 'wcag2aa', 'wcag21aa', 'best-practice'] }));
  report.axe = { violations: axe.violations.map((v) => ({ id: v.id, impact: v.impact, help: v.help, nodes: v.nodes.length })), passes: axe.passes.length };
  await ctx.close();
}

// Performance, accessibilité et bonnes pratiques : Lighthouse, mobile en 3G lente (réglage par défaut)
try {
  const { default: lighthouse } = await import('lighthouse');
  const r = await lighthouse(url, { port: 9333, output: 'json', logLevel: 'error', onlyCategories: ['performance', 'accessibility', 'best-practices', 'seo'] });
  const a = r.lhr.audits;
  report.lighthouse = Object.fromEntries(Object.entries(r.lhr.categories).map(([k, c]) => [k, Math.round(c.score * 100)]));
  report.lighthouse.metrics = {
    'Premier affichage (s)': +(a['first-contentful-paint'].numericValue / 1000).toFixed(2),
    'Plus grand affichage (s)': +(a['largest-contentful-paint'].numericValue / 1000).toFixed(2),
    'Poids total (Ko)': Math.round(a['total-byte-weight'].numericValue / 1024),
  };
  report.lighthouse.failed = Object.values(a).filter((x) => x.score !== null && x.score < 0.9 && x.scoreDisplayMode === 'binary').map((x) => x.title);
} catch (e) { report.lighthouse = { error: String(e.message || e) }; }

await browser.close();
server?.close();

// Impeccable : détecteur de motifs de design (polices, couleurs, icônes, tics « générés »)
{
  const { spawnSync } = await import('node:child_process');
  const bin = path.join(here, '../../../.claude/skills/impeccable/scripts/impeccable');
  const r = fs.existsSync(bin) ? spawnSync(bin, ['detect', '--json', path.join(here, '../../web-public')], { encoding: 'utf8', timeout: 180000 }) : null;
  try { report.impeccable = r ? JSON.parse(r.stdout || '[]').map((f) => ({ name: f.name, severity: f.severity, snippet: f.snippet })) : { error: 'skill absente' }; }
  catch { report.impeccable = { error: (r.stderr || r.stdout || '').slice(0, 300) }; }
}
fs.writeFileSync(path.join(out, 'rapport.json'), JSON.stringify(report, null, 2));

// Résumé lisible
const L = report.lighthouse || {};
const lines = [
  '# Analyse de la page publique', '', `Page : ${report.url}`, `Date : ${report.date}`, '',
  '## Lighthouse (mobile, 3G lente)', L.error ? `Non exécuté : ${L.error}` :
    `Performance ${L.performance} · Accessibilité ${L.accessibility} · Bonnes pratiques ${L['best-practices']} · Référencement ${L.seo}`,
  ...(L.metrics ? Object.entries(L.metrics).map(([k, v]) => `- ${k} : ${v}`) : []),
  ...(L.failed?.length ? ['', 'Points Lighthouse à revoir :', ...L.failed.map((x) => `- ${x}`)] : []),
  '', '## Impeccable (détecteur de design)', Array.isArray(report.impeccable) ? (report.impeccable.length ? report.impeccable.map((f) => `- [${f.severity}] ${f.name} : ${f.snippet}`).join('\n') : 'Aucun motif signalé') : `Non exécuté : ${report.impeccable.error}`,
  '', '## Accessibilité (axe-core)', report.axe.violations.length ? report.axe.violations.map((v) => `- [${v.impact}] ${v.help} (${v.nodes} élément(s))`).join('\n') : `Aucune violation (${report.axe.passes} règles respectées)`,
  '', '## Polices affichées', ...Object.entries(report.fonts).map(([f, n]) => `- ${f} : ${n} textes`),
  `Polices web téléchargées : ${report.webFonts.length ? report.webFonts.join(', ') : 'aucune'}`,
  '', '## Tailles de texte (px : nombre)', Object.entries(report.sizes).sort((a, b) => a[0] - b[0]).map(([s, n]) => `${s} : ${n}`).join(' · '),
  report.textUnder12px.length ? `Texte sous 12 px : ${report.textUnder12px.length}` : 'Aucun texte sous 12 px',
  '', '## Icônes', `Émojis : ${Object.entries(report.emoji).map(([e, n]) => `${e}×${n}`).join(' ') || 'aucun'} · images : ${report.images} · SVG : ${report.svg}`,
  '', '## Cibles tactiles sous 48 px', report.smallTargets.length ? report.smallTargets.map((x) => `- ${x}`).join('\n') : 'Aucune',
  '', '## Erreurs dans la console', [...report.light.consoleErrors, ...report.dark.consoleErrors].join('\n') || 'Aucune',
  '', '## Fichiers chargés', ...report.resources.map((r) => `- ${r.name} (${r.kb} Ko)`),
];
fs.writeFileSync(path.join(out, 'rapport.md'), lines.join('\n') + '\n');
console.log(lines.join('\n'));
