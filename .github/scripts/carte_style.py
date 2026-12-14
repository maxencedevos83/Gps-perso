"""Prépare les styles OpenFreeMap pour la carte complète hors ligne.

Pour chaque style (liberty, dark) : la source vectorielle pointe vers le fichier PMTiles local,
les sources raster (relief Natural Earth) sont retirées, et les polices et icônes sont téléchargées
dans le dossier extras/. Les chemins contiennent {DIR}, remplacé par l'appli au chargement.
"""
import json, os, re, sys, urllib.request, urllib.parse

OUT = sys.argv[1]  # dossier extras
UA = {"User-Agent": "GPSPerso/0.1 (preparation carte hors ligne)"}


def get(url):
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=120) as r:
        return r.read()


fonts = {}  # nom de police -> identifiant sans espace


def font_id(name):
    if name not in fonts:
        fonts[name] = "f%d" % len(fonts)
    return fonts[name]


def fix_fonts(v):
    """Remplace les noms de polices par des identifiants courts (une seule police par pile)."""
    if isinstance(v, list):
        if v and all(isinstance(x, str) for x in v) and v[0] not in ("literal", "get", "case", "match", "step", "coalesce"):
            return [font_id(v[0])]
        if len(v) == 2 and v[0] == "literal" and isinstance(v[1], list):
            return ["literal", [font_id(v[1][0])]]
        return [fix_fonts(x) for x in v]
    return v


os.makedirs(OUT + "/styles", exist_ok=True)
glyphs_url = None
sprites = {}
for name in ("liberty", "dark"):
    style = json.loads(get("https://tiles.openfreemap.org/styles/" + name))
    glyphs_url = style.get("glyphs", glyphs_url)
    drop = set()
    for sid, src in list(style["sources"].items()):
        if src.get("type") == "vector":
            style["sources"][sid] = {
                "type": "vector",
                "url": "pmtiles://file://{DIR}/fr-es.pmtiles",
                "attribution": src.get("attribution", "© OpenStreetMap"),
            }
        else:
            drop.add(sid)
            del style["sources"][sid]
    style["layers"] = [l for l in style["layers"] if l.get("source") not in drop]
    for l in style["layers"]:
        lay = l.get("layout", {})
        if "text-font" in lay:
            lay["text-font"] = fix_fonts(lay["text-font"])
    sp = style.get("sprite")
    if isinstance(sp, str):
        key = "s%d" % len(sprites)
        sprites.setdefault(sp, key)
        style["sprite"] = "file://{DIR}/sprites/" + sprites[sp]
    elif isinstance(sp, list):
        for item in sp:
            sprites.setdefault(item["url"], "s%d" % len(sprites))
            item["url"] = "file://{DIR}/sprites/" + sprites[item["url"]]
    style["glyphs"] = "file://{DIR}/fonts/{fontstack}/{range}.pbf"
    with open(OUT + "/styles/%s.json" % name, "w") as f:
        json.dump(style, f, separators=(",", ":"))
    print(name, ":", len(style["layers"]), "couches, sources retirées :", sorted(drop))

os.makedirs(OUT + "/sprites", exist_ok=True)
for url, key in sprites.items():
    for suffix in (".json", ".png", "@2x.json", "@2x.png"):
        try:
            data = get(url + suffix)
            open(OUT + "/sprites/" + key + suffix, "wb").write(data)
        except Exception as e:
            print("icônes", url + suffix, ":", e)

for fname, fid in fonts.items():
    d = OUT + "/fonts/" + fid
    os.makedirs(d, exist_ok=True)
    for start in range(0, 65536, 256):
        rng = "%d-%d" % (start, start + 255)
        url = glyphs_url.replace("{fontstack}", urllib.parse.quote(fname)).replace("{range}", rng)
        try:
            open(d + "/" + rng + ".pbf", "wb").write(get(url))
        except Exception as e:
            open(d + "/" + rng + ".pbf", "wb").write(b"")
    print("police", fname, "->", fid)
