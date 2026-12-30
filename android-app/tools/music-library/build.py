#!/usr/bin/env python3
"""
Prépare la bibliothèque musicale des stories à partir de selection.json :
 1. télécharge chaque original depuis Wikimedia Commons (mis en cache) ;
 2. choisit le passage de 30 s le plus vivant (énergie sonore maximale) ;
 3. l'encode léger (AAC mono 56 kb/s, ≈ 210 Ko), avec fondus d'entrée et de sortie ;
 4. calcule 60 barres d'onde (affichage de la bande sonore dans l'éditeur) ;
 5. écrit web-public/musique/<id>.m4a et le catalogue de l'appli (assets/musique/catalogue.json).
Usage : python3 build.py [dossier-cache]
Les licences ont été vérifiées à la main sur la page de chaque fichier (voir docs/musique/selection-40.md).
"""
import json, os, subprocess, sys, time, urllib.request, array

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
OUT = os.path.join(ROOT, 'web-public', 'musique')
ASSET = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'musique', 'catalogue.json')
CACHE = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, '.cache')
CLIP = 30.0
UA = 'SocialFeedMusicCurator/1.0 (https://github.com/sowalseny841-dev/SOCIAL-Feed)'

def download(url, path):
    if os.path.exists(path) and os.path.getsize(path) > 0: return
    for t in range(5):
        try:
            req = urllib.request.Request(url, headers={'User-Agent': UA})
            with urllib.request.urlopen(req, timeout=120) as r, open(path + '.part', 'wb') as f:
                f.write(r.read())
            os.replace(path + '.part', path); time.sleep(int(os.environ.get("PAUSE", "2"))); return
        except Exception as e:
            print('  nouvel essai', t + 1, e); time.sleep(int(os.environ.get("PAUSE", "2")) * 3 * (t + 1))
    raise SystemExit('Téléchargement impossible : ' + url)

def pcm(path, rate=2000):
    """Son mono 2 kHz en entiers 16 bits : assez pour mesurer l'énergie."""
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-vn', '-map', '0:a:0', '-ac', '1', '-ar', str(rate), '-f', 's16le', '-'],
                         capture_output=True, check=True).stdout
    return array.array('h', raw), rate

def best_start(samples, rate, total):
    if total <= CLIP + 1: return 0.0
    sec = [sum(abs(x) for x in samples[i*rate:(i+1)*rate]) for i in range(int(total))]
    w = int(CLIP); best, start = -1, 0
    lo = min(int(total * 0.1), int(total) - w)          # on évite l'intro silencieuse
    for s in range(max(0, lo), int(total) - w + 1):
        e = sum(sec[s:s+w])
        if e > best: best, start = e, s
    return float(start)

def main():
    os.makedirs(OUT, exist_ok=True); os.makedirs(CACHE, exist_ok=True); os.makedirs(os.path.dirname(ASSET), exist_ok=True)
    sel = json.load(open(os.path.join(HERE, 'selection.json'), encoding='utf-8'))
    catalogue = []
    for i, t in enumerate(sel, 1):
        ext = t['source'].rsplit('.', 1)[-1]
        orig = os.path.join(CACHE, t['id'] + '.' + ext)
        print(f'[{i}/{len(sel)}] {t["title"]}')
        download(t['source'], orig)
        total = float(subprocess.run(['ffprobe', '-v', 'error', '-show_entries', 'format=duration', '-of', 'csv=p=0', orig],
                                     capture_output=True, text=True, check=True).stdout.strip())
        samples, rate = pcm(orig)
        start = best_start(samples, rate, total)
        dur = min(CLIP, total - start)
        out = os.path.join(OUT, t['id'] + '.m4a')
        fade = min(0.6, dur / 4)
        subprocess.run(['ffmpeg', '-v', 'error', '-y', '-ss', f'{start:.2f}', '-t', f'{dur:.2f}', '-i', orig,
                        '-af', f'loudnorm=I=-16:TP=-1.5:LRA=11,afade=t=in:d={fade:.2f},afade=t=out:st={dur-fade:.2f}:d={fade:.2f}',
                        '-vn', '-map', '0:a:0', '-ac', '1', '-ar', '44100', '-c:a', 'aac', '-b:a', '56k', '-movflags', '+faststart', out], check=True)
        clip, r2 = pcm(out)
        n = 60; step = max(1, len(clip) // n)
        peaks = [max((abs(x) for x in clip[k*step:(k+1)*step]), default=0) for k in range(n)]
        top = max(peaks) or 1
        catalogue.append({**{k: t[k] for k in ('id', 'category', 'title', 'artist', 'license', 'page')},
                          'file': t['id'] + '.m4a', 'durationMs': int(dur * 1000), 'from': round(start, 1),
                          'bytes': os.path.getsize(out), 'peaks': [round(p * 100 / top) for p in peaks]})
    json.dump({'version': 1, 'base': ['https://social-feed-60bab.web.app/musique/',
               'https://raw.githubusercontent.com/sowalseny841-dev/SOCIAL-Feed/main/android-app/web-public/musique/'],
               'tracks': catalogue}, open(ASSET, 'w', encoding='utf-8'), ensure_ascii=False, separators=(',', ':'))
    print('Catalogue :', ASSET, '·', sum(c['bytes'] for c in catalogue) // 1024, 'Ko au total')

main()
