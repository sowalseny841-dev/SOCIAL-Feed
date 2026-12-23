// Photos et messages vocaux côté navigateur : réduction des photos avant envoi,
// enregistrement de la voix. Partagé par le fil (publications) et les groupes.
(function () {
  'use strict'

  /** Réduit une photo (côté le plus long ≤ 1600 px, JPEG) : envoi plus rapide, moins de données. */
  async function resizeImage(file, max = 1600, quality = 0.82) {
    if (!file || !/^image\//.test(file.type)) return file
    let bmp
    try { bmp = await createImageBitmap(file, { imageOrientation: 'from-image' }) } catch (e) { return file }
    const scale = Math.min(1, max / Math.max(bmp.width, bmp.height))
    const w = Math.round(bmp.width * scale), h = Math.round(bmp.height * scale)
    const canvas = document.createElement('canvas')
    canvas.width = w; canvas.height = h
    canvas.getContext('2d').drawImage(bmp, 0, 0, w, h)
    bmp.close && bmp.close()
    const blob = await new Promise((r) => canvas.toBlob(r, 'image/jpeg', quality))
    if (!blob || (blob.size > file.size && file.type === 'image/jpeg')) return file
    return new File([blob], 'photo.jpg', { type: 'image/jpeg' })
  }

  /** Enregistreur vocal : formats lisibles par l'appli Android et les navigateurs. */
  function pickAudioType() {
    if (typeof MediaRecorder === 'undefined') return null
    const types = ['audio/mp4;codecs=mp4a.40.2', 'audio/webm;codecs=opus', 'audio/mp4', 'audio/webm', 'audio/ogg;codecs=opus']
    for (const t of types) if (MediaRecorder.isTypeSupported(t)) return t
    return ''
  }

  async function startRecording() {
    const type = pickAudioType()
    if (type === null || !navigator.mediaDevices) throw new Error('Votre navigateur ne permet pas d\'enregistrer la voix')
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true })
    const rec = new MediaRecorder(stream, type ? { mimeType: type, audioBitsPerSecond: 64000 } : undefined)
    const chunks = []
    const started = Date.now()
    rec.ondataavailable = (e) => { if (e.data && e.data.size) chunks.push(e.data) }
    rec.start(250)
    const stopTracks = () => stream.getTracks().forEach((t) => t.stop())
    return {
      elapsed: () => Date.now() - started,
      stop: () => new Promise((resolve) => {
        rec.onstop = () => {
          stopTracks()
          const mime = (rec.mimeType || type || 'audio/webm').split(';')[0]
          const ext = mime === 'audio/mp4' ? 'm4a' : mime === 'audio/ogg' ? 'ogg' : 'webm'
          resolve({ file: new File(chunks, 'vocal.' + ext, { type: mime }), durationMs: Date.now() - started })
        }
        rec.stop()
      }),
      cancel: () => { rec.onstop = stopTracks; try { rec.stop() } catch (e) { stopTracks() } },
    }
  }

  function fmtDuration(ms) {
    const s = Math.max(0, Math.round(ms / 1000))
    return Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0')
  }

  /** Formulaire de publication : aperçu de la photo, réduction, envoi sans rechargement brutal. */
  function postForm(form) {
    if (!form) return
    const input = form.querySelector('#post-photo'), preview = form.querySelector('#post-preview')
    const img = preview.querySelector('img'), btn = form.querySelector('#post-submit')
    const text = form.querySelector('textarea')
    let photo = null
    input.addEventListener('change', async () => {
      const f = input.files && input.files[0]
      if (!f) return
      btn.disabled = true
      photo = await resizeImage(f)
      img.src = URL.createObjectURL(photo)
      preview.hidden = false
      btn.disabled = false
    })
    form.querySelector('#post-photo-remove').addEventListener('click', () => {
      photo = null; input.value = ''; preview.hidden = true
    })
    form.addEventListener('submit', async (e) => {
      e.preventDefault()
      if (!text.value.trim() && !photo) { text.focus(); return }
      btn.disabled = true; btn.textContent = photo ? 'Envoi de la photo…' : 'Publication…'
      const fd = new FormData()
      fd.append('content', text.value)
      if (photo) fd.append('image', photo, photo.name || 'photo.jpg')
      try {
        const r = await fetch(form.action, { method: 'POST', body: fd })
        location.href = r.url && new URL(r.url).pathname === '/' ? r.url : '/'
      } catch (err) {
        btn.disabled = false; btn.textContent = 'Publier'
        alert('Connexion impossible, réessayez.')
      }
    })
  }

  window.SFMedia = { resizeImage, startRecording, fmtDuration, postForm }
})()
