#!/usr/bin/env python3
"""Pilote l'appli sur l'émulateur : ui.py tap <id|texte> | type <texte> | wait <id|texte> [s] | back."""
import re, subprocess, sys, time

def dump():
    subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True)
    return subprocess.run(["adb", "shell", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout

def find(key):
    # Correspondance exacte d'abord (identifiant, texte, description), puis texte contenant la clé
    nodes = re.findall(r"<node [^>]*>", dump())
    k = key.casefold()  # boutons de dialogue en MAJUSCULES
    def center(node):
        b = list(map(int, re.findall(r"\d+", re.search(r'bounds="([^"]*)"', node).group(1))))
        return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
    def attrs(node):
        rid = re.search(r'resource-id="([^"]*)"', node).group(1)
        txt = re.search(r' text="([^"]*)"', node).group(1).casefold()
        desc = re.search(r'content-desc="([^"]*)"', node).group(1).casefold()
        return rid, txt, desc
    for node in nodes:
        rid, t, d = attrs(node)
        if rid.endswith(":id/" + key) or t == k or d == k: return center(node)
    if len(key) > 3:
        for node in nodes:
            rid, t, d = attrs(node)
            if k in (t + " " + d): return center(node)
    return None

cmd, arg = sys.argv[1], (sys.argv[2] if len(sys.argv) > 2 else "")
if cmd in ("tap", "wait"):
    limit = float(sys.argv[3]) if len(sys.argv) > 3 else 12
    end = time.time() + limit
    while True:
        p = find(arg)
        if p or time.time() > end: break
        time.sleep(1)
    if not p: print("introuvable :", arg); sys.exit(0)
    if cmd == "tap": subprocess.run(["adb", "shell", "input", "tap", str(p[0]), str(p[1])])
elif cmd == "field":
    # Touche le n-ième champ de saisie visible (0 = le premier)
    nodes = [n for n in re.findall(r"<node [^>]*>", dump()) if 'class="android.widget.EditText"' in n]
    i = int(arg or 0)
    if i < len(nodes):
        b = list(map(int, re.findall(r"\d+", re.search(r'bounds="([^"]*)"', nodes[i]).group(1))))
        subprocess.run(["adb", "shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)])
    else: print("champ introuvable :", i)
elif cmd == "pick":
    # Touche le n-ième choix d'une liste de dialogue (android:id/text1)
    nodes = [n for n in re.findall(r"<node [^>]*>", dump()) if 'resource-id="android:id/text1"' in n]
    i = int(arg or 0)
    if i < len(nodes):
        b = list(map(int, re.findall(r"\d+", re.search(r'bounds="([^"]*)"', nodes[i]).group(1))))
        subprocess.run(["adb", "shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)])
    else: print("choix introuvable :", i)
elif cmd == "has":
    # Code de sortie 0 si l'élément est à l'écran (pour les vérifications)
    sys.exit(0 if find(arg) else 1)
elif cmd == "type":
    subprocess.run(["adb", "shell", "input", "text", arg.replace(" ", "%s")])
elif cmd == "back":
    subprocess.run(["adb", "shell", "input", "keyevent", "4"])
time.sleep(1.5)
