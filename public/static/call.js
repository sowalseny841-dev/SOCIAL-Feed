// Appel audio / vidéo (WebRTC). Signalisation par l'API du site (/api/calls), qui écrit dans
// Firestore : l'appli Android lit et écrit les mêmes documents, les appels marchent entre les deux.
// Offre et réponse sont envoyées une fois tous les chemins réseau trouvés (sans échange au fil de l'eau).
(function () {
  var root = document.getElementById('call');
  if (!root) return;
  var MODE = root.dataset.mode, VIDEO = root.dataset.video === '1', G = root.dataset.group;
  var callId = root.dataset.call || '';
  var statusEl = document.getElementById('status');
  var remoteEl = document.getElementById('remote'), localEl = document.getElementById('local');
  var pc = null, local = null, done = false, remoteSet = false, connected = false;
  var pollT = null, timeoutT = null, clockT = null, dropT = null, tone = null, startedAt = 0;
  var RING_MS = 45000;

  function setStatus(t) { statusEl.textContent = t; }
  function json(url, opts) {
    opts = opts || {};
    if (opts.body && typeof opts.body !== 'string') { opts.body = JSON.stringify(opts.body); opts.headers = { 'Content-Type': 'application/json' }; }
    return fetch(url, opts).then(function (r) { return r.json().then(function (d) { if (!r.ok) { var e = new Error(d.error || 'Erreur'); e.data = d; throw e; } return d; }); });
  }

  // Tonalité d'attente (425 Hz, 1 s toutes les 4 s) pendant que ça sonne chez l'autre
  function ringback() {
    try {
      var ctx = new (window.AudioContext || window.webkitAudioContext)();
      var beep = function () {
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.frequency.value = 425; g.gain.value = 0.08; o.connect(g); g.connect(ctx.destination);
        o.start(); o.stop(ctx.currentTime + 1);
      };
      beep(); var t = setInterval(beep, 4000);
      return function () { clearInterval(t); ctx.close(); };
    } catch (e) { return function () {}; }
  }
  function stopTone() { if (tone) { tone(); tone = null; } }

  function gathered(ms) {
    return new Promise(function (res) {
      if (pc.iceGatheringState === 'complete') return res();
      var t = setTimeout(res, ms);
      pc.addEventListener('icegatheringstatechange', function () {
        if (pc.iceGatheringState === 'complete') { clearTimeout(t); res(); }
      });
    });
  }

  function clock() {
    var s = Math.floor((Date.now() - startedAt) / 1000);
    setStatus(Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0'));
  }

  function onConnected() {
    if (connected) return;
    connected = true; stopTone();
    root.classList.add('connected'); if (VIDEO) root.classList.add('video');
    startedAt = Date.now(); clock(); clockT = setInterval(clock, 1000);
  }

  async function setup() {
    local = await navigator.mediaDevices.getUserMedia({
      audio: { echoCancellation: true, noiseSuppression: true },
      video: VIDEO ? { facingMode: 'user', width: { ideal: 640 }, height: { ideal: 480 } } : false,
    });
    if (VIDEO) localEl.srcObject = local;
    var ice = await json('/api/calls/ice');
    pc = new RTCPeerConnection({ iceServers: ice.iceServers || [] });
    local.getTracks().forEach(function (t) { pc.addTrack(t, local); });
    pc.ontrack = function (e) { if (remoteEl.srcObject !== e.streams[0]) { remoteEl.srcObject = e.streams[0]; remoteEl.play().catch(function () {}); } };
    pc.onconnectionstatechange = function () {
      var s = pc.connectionState;
      if (s === 'connected') { clearTimeout(dropT); dropT = null; onConnected(); }
      else if (s === 'disconnected') {
        setStatus('Reconnexion…');
        if (!dropT) dropT = setTimeout(function () { hangup('Appel interrompu'); }, 10000);
      } else if (s === 'failed') hangup(connected ? 'Appel interrompu' : 'Connexion impossible avec ce réseau');
    };
  }

  function finish(msg) {
    if (done) return;
    done = true;
    stopTone(); clearInterval(pollT); clearTimeout(timeoutT); clearInterval(clockT); clearTimeout(dropT);
    if (local) local.getTracks().forEach(function (t) { t.stop(); });
    if (pc) pc.close();
    root.classList.remove('connected', 'video');
    remoteEl.hidden = true; localEl.hidden = true;
    setStatus(msg);
    setTimeout(function () { location.href = G ? '/groups/' + G : '/groups'; }, 1800);
  }

  function hangup(msg, reason) {
    if (done) return;
    if (callId) json('/api/calls/' + callId + '/hangup', { method: 'POST', body: { reason: reason || '' } }).catch(function () {});
    finish(msg || 'Appel terminé');
  }

  function watch() {
    pollT = setInterval(function () {
      if (done) return;
      json('/api/calls/' + callId).then(function (d) {
        if (d.status === 'accepted' && d.answer && !remoteSet && MODE === 'call') {
          remoteSet = true; clearTimeout(timeoutT); stopTone(); setStatus('Connexion…');
          pc.setRemoteDescription(d.answer).catch(function () { hangup('Connexion impossible'); });
        } else if (d.status === 'declined') finish('Appel refusé');
        else if (d.status === 'busy') finish('Votre correspondant est déjà en ligne');
        else if (d.status === 'missed') finish('Pas de réponse');
        else if (d.status === 'ended') finish(connected || remoteSet ? 'Appel terminé' : 'Appel annulé');
      }).catch(function () {});
    }, 1000);
  }

  async function call() {
    setStatus('Préparation…');
    await setup();
    var offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    await gathered(3000);
    var res = await json('/api/calls', { method: 'POST', body: { group_id: G, video: VIDEO, offer: { type: 'offer', sdp: pc.localDescription.sdp } } });
    callId = res.id;
    setStatus('Ça sonne…');
    tone = ringback();
    timeoutT = setTimeout(function () { hangup('Pas de réponse', 'timeout'); }, RING_MS);
    watch();
  }

  async function answer() {
    var d = await json('/api/calls/' + callId);
    if (d.status !== 'ringing') return finish('Appel terminé');
    await setup();
    await pc.setRemoteDescription(d.offer);
    var ans = await pc.createAnswer();
    await pc.setLocalDescription(ans);
    await gathered(3000);
    await json('/api/calls/' + callId + '/answer', { method: 'POST', body: { type: 'answer', sdp: pc.localDescription.sdp } });
    remoteSet = true;
    setStatus('Connexion…');
    watch();
  }

  document.getElementById('hangup').onclick = function () { hangup(connected ? 'Appel terminé' : (MODE === 'call' ? 'Appel annulé' : 'Appel refusé')); };
  var muteBtn = document.getElementById('mute');
  muteBtn.onclick = function () {
    if (!local) return;
    var t = local.getAudioTracks()[0]; if (!t) return;
    t.enabled = !t.enabled;
    muteBtn.setAttribute('aria-pressed', String(!t.enabled));
    if (window.SF_ICON) muteBtn.firstChild.innerHTML = SF_ICON(t.enabled ? 'mic' : 'mic-off', 26);
  };
  var camBtn = document.getElementById('cam');
  if (camBtn) camBtn.onclick = function () {
    if (!local) return;
    var t = local.getVideoTracks()[0]; if (!t) return;
    t.enabled = !t.enabled;
    camBtn.setAttribute('aria-pressed', String(!t.enabled));
    localEl.style.visibility = t.enabled ? 'visible' : 'hidden';
    if (window.SF_ICON) camBtn.firstChild.innerHTML = SF_ICON(t.enabled ? 'video' : 'video-off', 26);
  };
  // Fermeture de l'onglet : l'autre personne est prévenue
  window.addEventListener('pagehide', function () {
    if (!done && callId) navigator.sendBeacon('/api/calls/' + callId + '/hangup', new Blob(['{}'], { type: 'application/json' }));
  });

  (MODE === 'answer' ? answer() : call()).catch(function (e) {
    var denied = e && (e.name === 'NotAllowedError' || e.name === 'NotFoundError');
    hangup(denied ? (VIDEO ? 'Autorisez le micro et la caméra pour appeler' : 'Autorisez le micro pour appeler') : (e && e.message) || 'Appel impossible');
  });
})();
