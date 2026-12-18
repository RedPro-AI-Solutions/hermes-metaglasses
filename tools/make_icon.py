"""Gera o icone adaptativo do app no estilo Obsidian neumorfico escuro."""
import pathlib, sys
from PIL import Image, ImageDraw, ImageFilter, ImageChops

res = pathlib.Path(sys.argv[1])          # .../src/main/res
out_prev = pathlib.Path(sys.argv[2])     # pasta para previews
S = 1024                                 # trabalho em alta, depois reduz (108dp)
k = S / 108.0

def hexc(h, a=255):
    h = h.lstrip("#"); return (int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16), a)

def lin_grad(size, c1, c2):
    w, h = size
    g = Image.new("RGBA", size)
    px = g.load()
    for y in range(h):
        for x in range(w):
            t = (x + y) / (w + h - 2)
            px[x, y] = tuple(int(c1[i] + (c2[i] - c1[i]) * t) for i in range(4))
    return g

def circle_mask(size, box):
    m = Image.new("L", size, 0); ImageDraw.Draw(m).ellipse(box, fill=255); return m

# ---- fundo: superficie da tela do app
small = lin_grad((64, 64), hexc("#232736"), hexc("#171A24"))
bg = small.resize((S, S), Image.BICUBIC)

# ---- frente: disco em relevo + anel violeta + logo
fg = Image.new("RGBA", (S, S), (0, 0, 0, 0))
c = S / 2
R = 30 * k                                   # raio do disco (dentro da area segura de 33dp)
box = (c - R, c - R, c + R, c + R)

def shadow(offset, color, blur):
    lay = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(lay).ellipse((box[0] + offset, box[1] + offset, box[2] + offset, box[3] + offset), fill=color)
    return lay.filter(ImageFilter.GaussianBlur(blur))

fg = Image.alpha_composite(fg, shadow(3.2 * k, hexc("#05060A", 230), 4.2 * k))   # sombra escura embaixo/direita
fg = Image.alpha_composite(fg, shadow(-2.6 * k, hexc("#3A3F55", 150), 3.6 * k))  # luz em cima/esquerda
face = lin_grad((64, 64), hexc("#2A2E3E"), hexc("#191C27")).resize((S, S), Image.BICUBIC)
fg.paste(face, (0, 0), circle_mask((S, S), box))
# brilho de abaulado
dome = Image.new("RGBA", (S, S), (0, 0, 0, 0))
ImageDraw.Draw(dome).ellipse((c - R * 0.92, c - R * 0.98, c + R * 0.7, c + R * 0.35), fill=(255, 255, 255, 22))
dome = dome.filter(ImageFilter.GaussianBlur(5 * k))
dome.putalpha(ImageChops.multiply(dome.getchannel("A"), circle_mask((S, S), box)))
fg = Image.alpha_composite(fg, dome)

# poco (anel rebaixado) + anel violeta com brilho
Rw = 22.5 * k
well = Image.new("RGBA", (S, S), (0, 0, 0, 0))
ImageDraw.Draw(well).ellipse((c - Rw, c - Rw, c + Rw, c + Rw), fill=hexc("#121524"))
fg = Image.alpha_composite(fg, well)
glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
ImageDraw.Draw(glow).ellipse((c - Rw, c - Rw, c + Rw, c + Rw), outline=hexc("#9673F1", 200), width=int(2.2 * k))
fg = Image.alpha_composite(fg, glow.filter(ImageFilter.GaussianBlur(2.2 * k)))
ring = Image.new("RGBA", (S, S), (0, 0, 0, 0))
d = ImageDraw.Draw(ring)
d.arc((c - Rw, c - Rw, c + Rw, c + Rw), 0, 360, fill=hexc("#7458DC"), width=int(1.6 * k))
d.arc((c - Rw, c - Rw, c + Rw, c + Rw), 200, 340, fill=hexc("#C4AFFE"), width=int(1.6 * k))
fg = Image.alpha_composite(fg, ring)

# logo padrao (menininha), em circulo, sem recolorir
Rl = 19.4 * k
girl = Image.open(res / "drawable/hermes_girl.png").convert("RGBA").resize((int(2 * Rl), int(2 * Rl)), Image.LANCZOS)
gm = circle_mask(girl.size, (0, 0, girl.size[0] - 1, girl.size[1] - 1))
fg.paste(girl, (int(c - Rl), int(c - Rl)), ImageChops.multiply(gm, girl.getchannel("A")))

# ---- grava nas densidades (108dp)
dens = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
legacy = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
def masked(shape):
    full = Image.alpha_composite(bg, fg)
    m = Image.new("L", (S, S), 0); dr = ImageDraw.Draw(m)
    if shape == "circle": dr.ellipse((9 * k, 9 * k, 99 * k, 99 * k), fill=255)
    else: dr.rounded_rectangle((9 * k, 9 * k, 99 * k, 99 * k), radius=26 * k, fill=255)
    o = Image.new("RGBA", (S, S), (0, 0, 0, 0)); o.paste(full, (0, 0), m)
    return o.crop((int(9 * k), int(9 * k), int(99 * k), int(99 * k)))
for name, px in dens.items():
    dd = res / f"mipmap-{name}"; dd.mkdir(exist_ok=True)
    fg.resize((px, px), Image.LANCZOS).save(dd / "ic_launcher_foreground.png")
    bg.resize((px, px), Image.LANCZOS).save(dd / "ic_launcher_background.png")
    masked("square").resize((legacy[name],) * 2, Image.LANCZOS).save(dd / "ic_launcher.png")
    masked("circle").resize((legacy[name],) * 2, Image.LANCZOS).save(dd / "ic_launcher_round.png")
ad = res / "mipmap-anydpi-v26"; ad.mkdir(exist_ok=True)
xml = ('<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
       '    <background android:drawable="@mipmap/ic_launcher_background" />\n'
       '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
       '</adaptive-icon>\n')
(ad / "ic_launcher.xml").write_text(xml); (ad / "ic_launcher_round.xml").write_text(xml)

# preview: icone em fundo de tela inicial claro e escuro
out_prev.mkdir(exist_ok=True)
ic = masked("square").resize((300, 300), Image.LANCZOS)
icc = masked("circle").resize((300, 300), Image.LANCZOS)
pv = Image.new("RGBA", (760, 380), hexc("#0E1016"))
pv.paste(ic, (40, 40), ic); pv.paste(icc, (420, 40), icc)
pv.convert("RGB").save(out_prev / "icon_preview.png")
print("ok")
