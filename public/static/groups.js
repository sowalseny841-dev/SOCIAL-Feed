/* SocialFeed — Groupes : discussion en direct + sélecteur de membres.
   Tout le contenu utilisateur est inséré avec textContent (jamais innerHTML). */
(function () {
  'use strict';

  var COLORS = ['#1877F2', '#E91E63', '#9C27B0', '#FF5722', '#2E7D32', '#00838F', '#EF6C00', '#3F51B5'];
  function colorFor(s) { var h = 0; for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; return COLORS[Math.abs(h) % COLORS.length]; }
  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }
  function toDate(s) { return new Date(String(s).replace(' ', 'T') + 'Z'); }
  function fmtTime(s) { return toDate(s).toLocaleTimeString('fr-FR', { hour: '2-digit', minute: '2-digit' }); }
  function dayKey(s) { var d = toDate(s); return d.getFullYear() + '-' + d.getMonth() + '-' + d.getDate(); }
  function dayLabel(s) {
    var d = toDate(s), now = new Date(), y = new Date(now.getTime() - 86400000);
    var k = dayKey(s);
    if (k === dayKey(now.toISOString().slice(0, 19).replace('T', ' '))) return "Aujourd'hui";
    if (k === dayKey(y.toISOString().slice(0, 19).replace('T', ' '))) return 'Hier';
    return d.toLocaleDateString('fr-FR', { weekday: 'long', day: 'numeric', month: 'long' });
  }
  function api(url, body) {
    return fetch(url, {
      method: body === undefined ? 'GET' : 'POST',
      headers: body === undefined ? { Accept: 'application/json' } : { Accept: 'application/json', 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      credentials: 'same-origin'
    }).then(function (r) { if (!r.ok) throw r; return r.json(); });
  }
  // Texte avec liens cliquables, sans HTML
  function fillText(node, text) {
    var re = /(https?:\/\/[^\s<]+)/g, last = 0, m;
    while ((m = re.exec(text))) {
      if (m.index > last) node.appendChild(document.createTextNode(text.slice(last, m.index)));
      var a = el('a', null, m[1]); a.href = m[1]; a.target = '_blank'; a.rel = 'noopener noreferrer';
      node.appendChild(a); last = m.index + m[1].length;
    }
    if (last < text.length) node.appendChild(document.createTextNode(text.slice(last)));
  }

  function copy(text, btn) {
    var done = function () { if (btn) { var t = btn.textContent; btn.textContent = '✅ Copié !'; setTimeout(function () { btn.textContent = t; }, 1500); } };
    if (navigator.clipboard) navigator.clipboard.writeText(text).then(done, function () { prompt('Copiez ce lien :', text); });
    else prompt('Copiez ce lien :', text);
  }
  function share(link, name) {
    var url = new URL(link, location.href).toString();
    if (navigator.share) navigator.share({ title: name, text: 'Rejoins le groupe « ' + name + ' » sur SocialFeed', url: url }).catch(function () {});
    else copy(url);
  }

  // ── Sélecteur de membres (création / ajout) ──────────────────────────────
  function memberPicker() {
    var q = document.getElementById('member-q'), res = document.getElementById('member-results'), chips = document.getElementById('chips');
    if (!q) return;
    var picked = {}, timer = null;
    function addChip(u) {
      if (picked[u.id]) return;
      picked[u.id] = true;
      var c = el('span', 'chip', u.display_name);
      var inp = el('input'); inp.type = 'hidden'; inp.name = 'members'; inp.value = u.id;
      var x = el('button', null, '✕'); x.type = 'button'; x.setAttribute('aria-label', 'Retirer ' + u.display_name);
      x.onclick = function () { delete picked[u.id]; c.remove(); };
      c.appendChild(inp); c.appendChild(x); chips.appendChild(c);
    }
    q.addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); var b = res.querySelector('button'); if (b) b.click(); } });
    q.addEventListener('input', function () {
      clearTimeout(timer);
      var v = q.value.trim();
      if (!v) { res.textContent = ''; return; }
      timer = setTimeout(function () {
        api('/api/groups/user-search?q=' + encodeURIComponent(v)).then(function (d) {
          res.textContent = '';
          if (!d.users.length) { res.appendChild(el('div', null, 'Aucun résultat')).style.cssText = 'padding:10px;color:#65676B;font-size:14px'; return; }
          d.users.forEach(function (u) {
            var b = el('button'); b.type = 'button';
            b.appendChild(el('b', null, u.display_name)); b.appendChild(el('span', null, '  @' + u.username)).style.color = '#65676B';
            b.onclick = function () { addChip(u); q.value = ''; res.textContent = ''; q.focus(); };
            res.appendChild(b);
          });
        }).catch(function () {});
      }, 200);
    });
  }

  // ── Discussion ───────────────────────────────────────────────────────────
  function chat() {
    var root = document.getElementById('chat');
    var G = +root.dataset.group, ME = +root.dataset.me, ADMIN = root.dataset.admin === '1';
    var box = document.getElementById('msgs'), older = document.getElementById('load-older');
    var toBottom = document.getElementById('to-bottom');
    var input = document.getElementById('msg-input'), form = document.getElementById('composer');
    var replyBar = document.getElementById('reply-bar');
    var all = [], seen = {}, lastId = 0, replyTo = null, readTimer = null, polling = false;

    function nearBottom() { return box.scrollHeight - box.scrollTop - box.clientHeight < 120; }
    function scrollDown() { box.scrollTop = box.scrollHeight; toBottom.hidden = true; }

    function bubble(m, prev) {
      var frag = document.createDocumentFragment();
      if (!prev || dayKey(prev.created_at) !== dayKey(m.created_at)) frag.appendChild(el('div', 'day-sep', dayLabel(m.created_at)));
      if (m.system) { var s = el('div', 'sys', m.content); s.dataset.id = m.id; frag.appendChild(s); return frag; }
      var mine = m.user_id === ME;
      var first = !prev || prev.system || prev.user_id !== m.user_id || dayKey(prev.created_at) !== dayKey(m.created_at);
      var b = el('div', 'msg' + (mine ? ' mine' : '') + (first ? ' first' : ''));
      b.dataset.id = m.id; b.tabIndex = 0;
      if (first && !mine) { var w = el('div', 'who', m.name); w.style.color = colorFor(m.username || m.name); b.appendChild(w); }
      if (m.reply && !m.deleted) {
        var q = el('div', 'quote'); q.appendChild(el('b', null, m.reply.name || '')); q.appendChild(document.createTextNode(m.reply.content));
        q.onclick = function () { jumpTo(m.reply.id); };
        b.appendChild(q);
      }
      var t = el('div', 'txt' + (m.deleted ? ' del' : ''));
      if (m.deleted) t.textContent = '🚫 Message supprimé'; else fillText(t, m.content);
      b.appendChild(t);
      var meta = el('div', 'meta');
      if (!m.deleted) {
        var acts = el('span', 'acts');
        acts.appendChild(action('↩', 'Répondre', function () { startReply(m); }));
        if (ADMIN) acts.appendChild(action('📌', 'Épingler', function () { api('/api/groups/' + G + '/pin', { message_id: m.id }).then(poll); }));
        if (mine || ADMIN) acts.appendChild(action('🗑', 'Supprimer', function () { if (confirm('Supprimer ce message pour tout le monde ?')) del(m); }));
        meta.appendChild(acts);
      }
      meta.appendChild(el('span', null, fmtTime(m.created_at)));
      b.appendChild(meta);
      // Mobile : un appui affiche les actions
      b.addEventListener('click', function (e) { if (e.target.closest('button,a,.quote')) return; var on = b.classList.contains('show-acts'); box.querySelectorAll('.show-acts').forEach(function (x) { x.classList.remove('show-acts'); }); if (!on) b.classList.add('show-acts'); });
      frag.appendChild(b);
      return frag;
    }
    function action(label, title, fn) { var x = el('button', null, label); x.type = 'button'; x.title = title; x.setAttribute('aria-label', title); x.onclick = function (e) { e.stopPropagation(); fn(); }; return x; }

    function renderAll() {
      Array.prototype.slice.call(box.children).forEach(function (n) { if (n !== older) n.remove(); });
      all.forEach(function (m, i) { box.appendChild(bubble(m, all[i - 1])); });
    }
    function append(list) {
      var stick = nearBottom(), added = 0;
      list.forEach(function (m) {
        if (seen[m.id]) return;
        seen[m.id] = true; box.appendChild(bubble(m, all[all.length - 1])); all.push(m); added++;
        if (m.id > lastId) lastId = m.id;
      });
      if (!added) return;
      if (stick || list[list.length - 1].user_id === ME) scrollDown(); else toBottom.hidden = false;
      markRead();
    }
    function markRead() {
      clearTimeout(readTimer);
      readTimer = setTimeout(function () { if (!document.hidden) api('/api/groups/' + G + '/read', { last_id: lastId }).catch(function () {}); }, 400);
    }
    function jumpTo(id) {
      var n = box.querySelector('[data-id="' + id + '"]');
      if (!n) return;
      n.scrollIntoView({ block: 'center', behavior: 'smooth' });
      n.classList.remove('flash'); void n.offsetWidth; n.classList.add('flash');
    }
    function del(m) {
      api('/api/groups/' + G + '/messages/' + m.id + '/delete', {}).then(function (r) {
        if (!r.ok) return;
        m.deleted = true; m.content = ''; renderAll();
      });
    }
    function startReply(m) {
      if (!form) return;
      replyTo = m;
      document.getElementById('reply-name').textContent = m.user_id === ME ? 'Vous' : m.name;
      document.getElementById('reply-text').textContent = m.content;
      replyBar.hidden = false; input.focus();
    }
    function cancelReply() { replyTo = null; if (replyBar) replyBar.hidden = true; }

    function showPinned(p) {
      var bar = document.getElementById('pinned');
      if (!p) { bar.hidden = true; return; }
      bar.hidden = false;
      var t = document.getElementById('pinned-text');
      t.textContent = (p.name ? p.name + ' : ' : '') + p.content;
      t.onclick = function () { jumpTo(p.id); };
    }
    var unpin = document.getElementById('unpin');
    if (unpin) unpin.onclick = function () { api('/api/groups/' + G + '/pin', { message_id: null }).then(function () { showPinned(null); }); };

    function poll() {
      if (polling) return;
      polling = true;
      return api('/api/groups/' + G + '/messages?after=' + lastId)
        .then(function (d) { append(d.messages); showPinned(d.pinned); })
        .catch(function () {})
        .then(function () { polling = false; });
    }

    // Chargement initial
    api('/api/groups/' + G + '/messages').then(function (d) {
      d.messages.forEach(function (m) { seen[m.id] = true; if (m.id > lastId) lastId = m.id; });
      all = d.messages; renderAll(); scrollDown(); markRead();
      older.hidden = !d.has_more; showPinned(d.pinned);
    });
    older.onclick = function () {
      if (!all.length) return;
      var h = box.scrollHeight;
      api('/api/groups/' + G + '/messages?before=' + all[0].id).then(function (d) {
        d.messages.forEach(function (m) { seen[m.id] = true; });
        all = d.messages.concat(all); renderAll();
        box.scrollTop = box.scrollHeight - h; older.hidden = !d.has_more;
      });
    };
    toBottom.onclick = scrollDown;
    box.addEventListener('scroll', function () { if (nearBottom()) toBottom.hidden = true; });

    // Nouveaux messages : interrogation toutes les 3 s (pause si l'onglet est caché)
    setInterval(function () { if (!document.hidden) poll(); }, 3000);
    document.addEventListener('visibilitychange', function () { if (!document.hidden) { poll(); markRead(); } });

    var inviteBtn = document.getElementById('invite-btn');
    if (inviteBtn) inviteBtn.onclick = function () { share(inviteBtn.dataset.link, document.title.replace(/ - SocialFeed$/, '')); };

    if (!form) return;
    document.getElementById('reply-cancel').onclick = cancelReply;
    function grow() { input.style.height = 'auto'; input.style.height = Math.min(input.scrollHeight, 140) + 'px'; }
    input.addEventListener('input', grow);
    // Entrée = envoyer (sur ordinateur) ; Maj+Entrée = nouvelle ligne
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey && !('ontouchstart' in window)) { e.preventDefault(); form.requestSubmit(); }
      if (e.key === 'Escape') cancelReply();
    });
    form.addEventListener('submit', function (e) {
      e.preventDefault();
      var text = input.value.trim();
      if (!text) return;
      var btn = document.getElementById('send-btn'); btn.disabled = true;
      api('/api/groups/' + G + '/messages', { content: text, reply_to_id: replyTo ? replyTo.id : null })
        .then(function (d) { input.value = ''; grow(); cancelReply(); append([d.message]); })
        .catch(function (r) { (r && r.json ? r.json() : Promise.resolve({})).then(function (j) { alert(j.error || "Échec de l'envoi, réessayez."); }); })
        .then(function () { btn.disabled = false; input.focus(); });
    });
  }

  // Badge « non-lus » de la barre de navigation
  function navBadge() {
    var b = document.getElementById('nav-groups-badge');
    if (!b) return;
    function refresh() {
      if (document.hidden) return;
      api('/api/groups/unread').then(function (d) { b.textContent = d.unread > 99 ? '99+' : d.unread; b.hidden = !d.unread; }).catch(function () {});
    }
    refresh(); setInterval(refresh, 20000);
  }

  window.SFGroups = { chat: chat, memberPicker: memberPicker, copy: copy, share: share, navBadge: navBadge };
  if (document.readyState !== 'loading') navBadge(); else document.addEventListener('DOMContentLoaded', navBadge);
})();
