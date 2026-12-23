/* SocialFeed — Groupes : discussion en direct + sélecteur de membres.
   Tout le contenu utilisateur est inséré avec textContent (jamais innerHTML). */
(function () {
  'use strict';

  var COLORS = ['var(--accent)', '#E91E63', '#9C27B0', '#FF5722', '#2E7D32', '#00838F', '#EF6C00', '#3F51B5'];
  function colorFor(s) { var h = 0; for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0; return COLORS[Math.abs(h) % COLORS.length]; }
  function ico(n, s) { return window.SF_ICON ? SF_ICON(n, s) : ''; }
  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }
  function toDate(s) { return new Date(s); }
  function fmtTime(s) { return toDate(s).toLocaleTimeString('fr-FR', { hour: '2-digit', minute: '2-digit' }); }
  function dayKey(s) { var d = toDate(s); return d.getFullYear() + '-' + d.getMonth() + '-' + d.getDate(); }
  function dayLabel(s) {
    var d = toDate(s), now = new Date(), y = new Date(now.getTime() - 86400000);
    var k = dayKey(s);
    if (k === dayKey(now)) return "Aujourd'hui";
    if (k === dayKey(y)) return 'Hier';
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
    var done = function () { if (btn) { var t = btn.innerHTML; btn.textContent = 'Copié'; setTimeout(function () { btn.innerHTML = t; }, 1500); } };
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
      var x = el('button'); x.innerHTML = ico('x', 14); x.type = 'button'; x.setAttribute('aria-label', 'Retirer ' + u.display_name);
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
          if (!d.users.length) { res.appendChild(el('div', null, 'Aucun résultat')).style.cssText = 'padding:10px;color:var(--muted);font-size:14px'; return; }
          d.users.forEach(function (u) {
            var b = el('button'); b.type = 'button';
            b.appendChild(el('b', null, u.display_name)); b.appendChild(el('span', null, '  @' + u.username)).style.color = 'var(--muted)';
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
    var G = root.dataset.group, ME = root.dataset.me, ADMIN = root.dataset.admin === '1';
    var box = document.getElementById('msgs'), older = document.getElementById('load-older');
    var toBottom = document.getElementById('to-bottom');
    var input = document.getElementById('msg-input'), form = document.getElementById('composer');
    var replyBar = document.getElementById('reply-bar');
    var all = [], seen = {}, lastAt = '', replyTo = null, polling = false;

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
      if (!m.deleted && m.type === 'image' && m.media_url) {
        var img = el('img', 'm-img'); img.src = m.media_url; img.loading = 'lazy'; img.alt = m.content || 'Photo';
        img.onclick = function (e) { e.stopPropagation(); lightbox(m.media_url); };
        img.onload = function () { if (nearBottom()) scrollDown(); };
        b.appendChild(img);
      }
      if (!m.deleted && m.type === 'audio' && m.media_url) {
        var a = el('div', 'm-audio');
        var au = el('audio'); au.controls = true; au.preload = 'metadata'; au.src = m.media_url;
        var mi = el('span'); mi.innerHTML = ico('mic', 18); a.appendChild(mi); a.appendChild(au);
        if (m.duration_ms) a.appendChild(el('small', null, window.SFMedia ? SFMedia.fmtDuration(m.duration_ms) : ''));
        b.appendChild(a);
      }
      if (m.deleted || m.content || m.type === 'text' || !m.media_url) {
        var t = el('div', 'txt' + (m.deleted ? ' del' : ''));
        if (m.deleted) t.textContent = 'Message supprimé'; else fillText(t, m.content);
        b.appendChild(t);
      }
      var meta = el('div', 'meta');
      if (!m.deleted) {
        var acts = el('span', 'acts');
        acts.appendChild(action('reply', 'Répondre', function () { startReply(m); }));
        if (ADMIN) acts.appendChild(action('pin', 'Épingler', function () { api('/api/groups/' + G + '/pin', { message_id: m.id }).then(poll); }));
        if (mine || ADMIN) acts.appendChild(action('trash', 'Supprimer', function () { if (confirm('Supprimer ce message pour tout le monde ?')) del(m); }));
        meta.appendChild(acts);
      }
      meta.appendChild(el('span', null, fmtTime(m.created_at)));
      b.appendChild(meta);
      // Mobile : un appui affiche les actions
      b.addEventListener('click', function (e) { if (e.target.closest('button,a,.quote')) return; var on = b.classList.contains('show-acts'); box.querySelectorAll('.show-acts').forEach(function (x) { x.classList.remove('show-acts'); }); if (!on) b.classList.add('show-acts'); });
      frag.appendChild(b);
      return frag;
    }
    function action(name, title, fn) { var x = el('button'); x.innerHTML = ico(name, 16); x.type = 'button'; x.title = title; x.setAttribute('aria-label', title); x.onclick = function (e) { e.stopPropagation(); fn(); }; return x; }

    function renderAll() {
      Array.prototype.slice.call(box.children).forEach(function (n) { if (n !== older) n.remove(); });
      all.forEach(function (m, i) { box.appendChild(bubble(m, all[i - 1])); });
    }
    function append(list) {
      var stick = nearBottom(), added = 0;
      list.forEach(function (m) {
        if (seen[m.id]) return;
        seen[m.id] = true; box.appendChild(bubble(m, all[all.length - 1])); all.push(m); added++;
        if (m.created_at > lastAt) lastAt = m.created_at;
      });
      if (!added) return;
      if (stick || list[list.length - 1].user_id === ME) scrollDown(); else toBottom.hidden = false;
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
        m.deleted = true; m.content = ''; m.type = 'text'; m.media_url = ''; renderAll();
      });
    }
    function startReply(m) {
      if (!form) return;
      replyTo = m;
      document.getElementById('reply-name').textContent = m.user_id === ME ? 'Vous' : m.name;
      document.getElementById('reply-text').textContent = preview(m);
      replyBar.hidden = false; input.focus();
    }
    function cancelReply() { replyTo = null; if (replyBar) replyBar.hidden = true; }
    function preview(m) {
      if (m.type === 'image') return m.content ? '📷 ' + m.content : '📷 Photo';
      if (m.type === 'audio') return '🎤 Message vocal';
      return m.content;
    }
    function lightbox(url) {
      var lb = el('div', 'lightbox'); lb.setAttribute('role', 'dialog'); lb.setAttribute('aria-label', 'Photo');
      var im = el('img'); im.src = url; im.alt = 'Photo'; lb.appendChild(im);
      lb.onclick = function () { lb.remove(); };
      document.addEventListener('keydown', function esc(e) { if (e.key === 'Escape') { lb.remove(); document.removeEventListener('keydown', esc); } });
      document.body.appendChild(lb);
    }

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
      return api('/api/groups/' + G + '/messages' + (lastAt ? '?after=' + encodeURIComponent(lastAt) : ''))
        .then(function (d) { append(d.messages); showPinned(d.pinned); })
        .catch(function () {})
        .then(function () { polling = false; });
    }

    // Chargement initial
    api('/api/groups/' + G + '/messages').then(function (d) {
      d.messages.forEach(function (m) { seen[m.id] = true; if (m.created_at > lastAt) lastAt = m.created_at; });
      all = d.messages; renderAll(); scrollDown();
      older.hidden = !d.has_more; showPinned(d.pinned);
    });
    older.onclick = function () {
      if (!all.length) return;
      var h = box.scrollHeight;
      api('/api/groups/' + G + '/messages?before=' + encodeURIComponent(all[0].created_at)).then(function (d) {
        d.messages.forEach(function (m) { seen[m.id] = true; });
        all = d.messages.concat(all); renderAll();
        box.scrollTop = box.scrollHeight - h; older.hidden = !d.has_more;
      });
    };
    toBottom.onclick = scrollDown;
    box.addEventListener('scroll', function () { if (nearBottom()) toBottom.hidden = true; });

    // Nouveaux messages : interrogation toutes les 3 s (pause si l'onglet est caché)
    setInterval(function () { if (!document.hidden) poll(); }, 3000);
    document.addEventListener('visibilitychange', function () { if (!document.hidden) poll(); });

    var inviteBtn = document.getElementById('invite-btn');
    if (inviteBtn) inviteBtn.onclick = function () { share(inviteBtn.dataset.link, document.title.replace(/ - SocialFeed$/, '')); };

    if (!form) return;
    document.getElementById('reply-cancel').onclick = cancelReply;
    function grow() { input.style.height = 'auto'; input.style.height = Math.min(input.scrollHeight, 140) + 'px'; }
    var sendBtn = document.getElementById('send-btn'), micBtn = document.getElementById('mic-btn');
    // Comme sur l'appli : 🎤 quand le champ est vide, ➤ dès qu'on écrit
    function toggleSend() { var has = input.value.trim().length > 0; sendBtn.hidden = !has; micBtn.hidden = has; }
    input.addEventListener('input', function () { grow(); toggleSend(); });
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
        .then(function (d) { input.value = ''; grow(); toggleSend(); cancelReply(); append([d.message]); })
        .catch(function (r) { (r && r.json ? r.json() : Promise.resolve({})).then(function (j) { alert(j.error || "Échec de l'envoi, réessayez."); }); })
        .then(function () { btn.disabled = false; input.focus(); });
    });

    // ── Photos et messages vocaux ──
    var status = document.getElementById('upload-status');
    function uploadMedia(fd, label) {
      if (replyTo) fd.append('reply_to_id', replyTo.id);
      status.textContent = '⏫ ' + label + '…'; status.hidden = false;
      return fetch('/api/groups/' + G + '/media', { method: 'POST', body: fd, credentials: 'same-origin' })
        .then(function (r) { return r.json().then(function (j) { if (!r.ok) throw j; return j; }); })
        .then(function (d) { cancelReply(); append([d.message]); })
        .catch(function (j) { alert((j && j.error) || "Échec de l'envoi, vérifiez votre connexion."); })
        .then(function () { status.hidden = true; });
    }

    var photoInput = document.getElementById('photo-input'), modal = document.getElementById('photo-modal');
    var photoPrev = document.getElementById('photo-preview'), caption = document.getElementById('photo-caption');
    var photo = null;
    photoInput.addEventListener('change', function () {
      var f = photoInput.files && photoInput.files[0];
      photoInput.value = '';
      if (!f) return;
      SFMedia.resizeImage(f).then(function (small) {
        photo = small; photoPrev.src = URL.createObjectURL(small);
        caption.value = input.value.trim(); modal.hidden = false; caption.focus();
      });
    });
    function closePhoto() { modal.hidden = true; photo = null; }
    document.getElementById('photo-cancel').onclick = closePhoto;
    function sendPhoto() {
      if (!photo) return;
      var fd = new FormData();
      fd.append('kind', 'image'); fd.append('file', photo, photo.name || 'photo.jpg'); fd.append('caption', caption.value.trim());
      if (caption.value.trim() && caption.value.trim() === input.value.trim()) { input.value = ''; grow(); toggleSend(); }
      closePhoto();
      uploadMedia(fd, 'Envoi de la photo');
    }
    document.getElementById('photo-send').onclick = sendPhoto;
    caption.addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); sendPhoto(); } if (e.key === 'Escape') closePhoto(); });

    var recBar = document.getElementById('rec-bar'), recTime = document.getElementById('rec-time');
    var rec = null, recTimer = null;
    var MAX_REC = 5 * 60 * 1000;
    function stopUi() { clearInterval(recTimer); recBar.hidden = true; form.hidden = false; rec = null; }
    micBtn.onclick = function () {
      SFMedia.startRecording().then(function (r) {
        rec = r; form.hidden = true; recBar.hidden = false; recTime.textContent = '0:00';
        recTimer = setInterval(function () {
          recTime.textContent = SFMedia.fmtDuration(r.elapsed());
          if (r.elapsed() >= MAX_REC) document.getElementById('rec-send').click();
        }, 250);
      }).catch(function (e) {
        alert(e && e.name === 'NotAllowedError' ? 'Autorisez le micro dans votre navigateur pour envoyer un message vocal.' : ((e && e.message) || 'Micro indisponible'));
      });
    };
    document.getElementById('rec-cancel').onclick = function () { if (rec) rec.cancel(); stopUi(); };
    document.getElementById('rec-send').onclick = function () {
      if (!rec) return;
      var r = rec; stopUi();
      r.stop().then(function (res) {
        if (res.durationMs < 800 || !res.file.size) { alert('Message trop court : touchez le micro, parlez, puis touchez Envoyer.'); return; }
        var fd = new FormData();
        fd.append('kind', 'audio'); fd.append('file', res.file, res.file.name); fd.append('duration_ms', String(res.durationMs));
        uploadMedia(fd, 'Envoi du message vocal');
      });
    };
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
    incomingCalls();
    // 🔔 : nouveautés (J'aime, commentaires, abonnés) depuis la dernière visite — une fois par page
    var n = document.getElementById('nav-notif-badge');
    if (n && location.pathname !== '/notifications') {
      api('/api/notifications/count').then(function (d) { n.textContent = d.count > 99 ? '99+' : d.count; n.hidden = !d.count; }).catch(function () {});
    }
  }

  // Appel entrant : bandeau « Bob vous appelle » avec Décrocher / Refuser (vérifié toutes les 5 s)
  function incomingCalls() {
    if (!document.getElementById('nav-groups-badge') || /^\/call\//.test(location.pathname)) return;
    var shown = null, dismissed = {}, ring = null;
    function stopRing() { if (ring) { ring(); ring = null; } }
    function ringtone() {
      try {
        var ctx = new (window.AudioContext || window.webkitAudioContext)();
        var beep = function () {
          [0, 0.35].forEach(function (d) {
            var o = ctx.createOscillator(), g = ctx.createGain();
            o.frequency.value = 880; g.gain.value = 0.12; o.connect(g); g.connect(ctx.destination);
            o.start(ctx.currentTime + d); o.stop(ctx.currentTime + d + 0.25);
          });
        };
        beep(); var t = setInterval(beep, 2000);
        return function () { clearInterval(t); ctx.close(); };
      } catch (e) { return null; }
    }
    function hide() { stopRing(); if (shown) { shown.el.remove(); shown = null; } }
    function show(c) {
      hide();
      var el = document.createElement('div');
      el.className = 'incoming'; el.setAttribute('role', 'alertdialog'); el.setAttribute('aria-label', 'Appel entrant');
      el.style.cssText = 'position:fixed;left:50%;top:16px;transform:translateX(-50%);z-index:1100;width:min(94vw,420px);background:#1c1c1a;color:#fff;border-radius:16px;padding:14px 16px;box-shadow:0 10px 30px rgba(0,0,0,.3);display:flex;align-items:center;gap:12px';
      var txt = document.createElement('div'); txt.style.cssText = 'flex:1;min-width:0';
      var b = document.createElement('b'); b.textContent = c.name || 'Quelqu\'un';
      b.style.cssText = 'display:block;font-size:17px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap';
      var sm = document.createElement('small'); sm.textContent = c.video ? 'Appel vidéo entrant' : 'Appel vocal entrant'; sm.style.color = '#c9ccc5';
      txt.appendChild(b); txt.appendChild(sm);
      function btn(label, bg, aria) { var x = document.createElement('button'); x.type = 'button'; x.innerHTML = label; x.setAttribute('aria-label', aria); x.style.cssText = 'width:52px;height:52px;border-radius:50%;border:none;cursor:pointer;color:#fff;display:flex;align-items:center;justify-content:center;flex:none;background:' + bg; return x; }
      var no = btn('<span style="display:flex;transform:rotate(135deg)">' + ico('phone', 24) + '</span>', '#c4342d', 'Refuser'), yes = btn(ico(c.video ? 'video' : 'phone', 24), '#1f8a5b', 'Décrocher');
      no.className = 'in-decline'; yes.className = 'in-accept';
      no.onclick = function () { dismissed[c.id] = 1; hide(); fetch('/api/calls/' + c.id + '/hangup', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' }); };
      yes.onclick = function () { stopRing(); location.href = '/call/' + c.id; };
      el.appendChild(txt); el.appendChild(no); el.appendChild(yes);
      document.body.appendChild(el);
      shown = { id: c.id, el: el };
      ring = ringtone();
    }
    function check() {
      if (document.hidden) return;
      api('/api/calls/incoming').then(function (d) {
        var c = d.call;
        if (!c || dismissed[c.id]) { if (shown && (!c || c.id !== shown.id)) hide(); return; }
        if (!shown || shown.id !== c.id) show(c);
      }).catch(function () {});
    }
    check(); setInterval(check, 5000);
  }

  window.SFGroups = { chat: chat, memberPicker: memberPicker, copy: copy, share: share, navBadge: navBadge };
  if (document.readyState !== 'loading') navBadge(); else document.addEventListener('DOMContentLoaded', navBadge);
})();
