"""Icone adaptativo a partir da arte escolhida (opcao 3, roxa)."""
import pathlib, sys
from PIL import Image, ImageDraw, ImageFilter

src = Image.open(sys.argv[1]).convert("RGBA")
res = pathlib.Path(sys.argv[2])
prev = pathlib.Path(sys.argv[3])
S = 1080; k = S / 108.0

# arte em 88dp no centro; o Android mostra so os 72dp do meio, entao a borda da arte fica escondida
A = int(88 * k)
full = src.resize((S, S), Image.LANCZOS)
off = (S - A) // 2
full.paste(src.resize((A, A), Image.LANCZOS), (off, off))

def masked(shape, px):
    o = Image.new("RGBA", (S, S), (0, 0, 0, 0)); mm = Image.new("L", (S, S), 0); d = ImageDraw.Draw(mm)
    box = (18 * k, 18 * k, 90 * k, 90 * k)
    if shape == "circle": d.ellipse(box, fill=255)
    else: d.rounded_rectangle(box, radius=17 * k, fill=255)
    o.paste(full, (0, 0), mm)
    return o.crop(tuple(int(v) for v in box)).resize((px, px), Image.LANCZOS)

dens = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
legacy = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
transp = Image.new("RGBA", (S, S), (0, 0, 0, 0))
for n, px in dens.items():
    dd = res / f"mipmap-{n}"; dd.mkdir(exist_ok=True)
    full.resize((px, px), Image.LANCZOS).save(dd / "ic_launcher_background.png")
    transp.resize((px, px)).save(dd / "ic_launcher_foreground.png")
    lm = Image.new("L", (1024, 1024), 0); ImageDraw.Draw(lm).rounded_rectangle((0, 0, 1023, 1023), radius=230, fill=255)
    sq = Image.new("RGBA", (1024, 1024), (0, 0, 0, 0)); sq.paste(src.resize((1024, 1024)), (0, 0), lm)
    sq.resize((legacy[n],) * 2, Image.LANCZOS).save(dd / "ic_launcher.png")
    cm = Image.new("L", (1024, 1024), 0); ImageDraw.Draw(cm).ellipse((0, 0, 1023, 1023), fill=255)
    ci = Image.new("RGBA", (1024, 1024), (0, 0, 0, 0)); ci.paste(src.resize((1024, 1024)), (0, 0), cm)
    ci.resize((legacy[n],) * 2, Image.LANCZOS).save(dd / "ic_launcher_round.png")

prev.mkdir(exist_ok=True)
sheet = Image.new("RGB", (760, 380), (14, 16, 22))
a = masked("square", 300); b = masked("circle", 300)
sheet.paste(a, (40, 40), a); sheet.paste(b, (420, 40), b)
sheet.save(prev / "icon3_preview.png")
print("ok")
