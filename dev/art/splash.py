# Draws docs/img/splash.png inside GIMP 3 (Python-Fu).
#
# Run it through anything that executes Python inside GIMP, with OUT set:
#   exec(open("dev/art/splash.py").read(), {"OUT": "/abs/path/splash.png"})
#
# One cell of the comb changed. Only the cells it reaches are lit; the swarm
# leaves from it as a murmuration. Seeded, so the same picture comes out.

import math
import random

import gi

gi.require_version("Gimp", "3.0")
gi.require_version("Gegl", "0.4")
from gi.repository import Gegl, Gimp, Gio

W, H = 2400, 960
R = 64.0                       # comb cell radius
RNG = random.Random(1618)
FONT = globals().get("FONT", "Lato Heavy")
FONT_SMALL = globals().get("FONT_SMALL", "Lato Medium")

image = Gimp.Image.new(W, H, Gimp.ImageBaseType.RGB)
image.undo_disable()
Gimp.context_push()
Gimp.context_set_antialias(True)
Gimp.context_set_feather(False)
Gimp.context_set_opacity(100)
Gimp.context_set_paint_mode(Gimp.LayerMode.NORMAL)


# ---- drawing ---------------------------------------------------------------

def layer(name, opacity=100, mode=Gimp.LayerMode.NORMAL):
    made = Gimp.Layer.new(image, name, W, H, Gimp.ImageType.RGBA_IMAGE, opacity, mode)
    image.insert_layer(made, None, 0)
    made.fill(Gimp.FillType.TRANSPARENT)
    return made


def select(polygons, op=Gimp.ChannelOps.REPLACE):
    path = Gimp.Path.new(image, "shapes")
    image.insert_path(path, None, 0)
    for points in polygons:
        flat = []
        for x, y in points:
            flat += [x, y] * 3
        path.stroke_new_from_points(Gimp.PathStrokeType.BEZIER, flat, True)
    image.select_item(op, path)
    image.remove_path(path)


def paint(target, colour, opacity=100):
    if Gimp.Selection.is_empty(image):
        return
    Gimp.context_set_foreground(Gegl.Color.new(colour))
    Gimp.context_set_opacity(opacity)
    target.edit_fill(Gimp.FillType.FOREGROUND)
    Gimp.context_set_opacity(100)


def fill(target, polygons, colour, opacity=100):
    if polygons:
        select(polygons)
        paint(target, colour, opacity)


def outline(target, centres, radius, width, colour, opacity=100):
    select([hexagon(c, radius) for c in centres])
    select([hexagon(c, radius - width) for c in centres], Gimp.ChannelOps.SUBTRACT)
    paint(target, colour, opacity)


def blur(target, amount):
    Gimp.Selection.none(image)
    effect = Gimp.DrawableFilter.new(target, "gegl:gaussian-blur", "blur")
    config = effect.get_config()
    config.set_property("std-dev-x", amount)
    config.set_property("std-dev-y", amount)
    effect.update()
    target.merge_filter(effect)


# ---- comb ------------------------------------------------------------------

def hexagon(centre, radius):
    return [(centre[0] + radius * math.cos(math.pi / 3 * k),
             centre[1] + radius * math.sin(math.pi / 3 * k)) for k in range(6)]


def at(q, r):
    return (R * 1.5 * q, R * math.sqrt(3) * (r + 0.5 * (q & 1)))


def around(cell):
    q, r = cell
    odd = q & 1
    return [(q, r - 1), (q, r + 1), (q - 1, r - 1 + odd), (q - 1, r + odd),
            (q + 1, r - 1 + odd), (q + 1, r + odd)]


cells = [(q, r) for q in range(-1, 27) for r in range(-1, 10)]
changed = (20, 6)
# What the change reaches, by distance from it.
reached = {(19, 6): 1, (21, 5): 1, (18, 7): 2, (22, 5): 2, (17, 7): 3, (23, 4): 3, (18, 8): 3}

background = Gimp.Layer.new(image, "background", W, H, Gimp.ImageType.RGBA_IMAGE, 100,
                            Gimp.LayerMode.NORMAL)
image.insert_layer(background, None, 0)
Gimp.context_set_foreground(Gegl.Color.new("#0f0903"))
background.edit_fill(Gimp.FillType.FOREGROUND)

warm = layer("warm")
cx, cy = at(*changed)
fill(warm, [[(cx + 760 * math.cos(a / 20 * math.pi), cy + 430 * math.sin(a / 20 * math.pi))
             for a in range(40)]], "#5a2f06", 75)
fill(warm, [[(1250 + 900 * math.cos(a / 20 * math.pi), 250 + 170 * math.sin(a / 20 * math.pi))
             for a in range(40)]], "#4a2705", 60)
blur(warm, 170)

comb = layer("comb")
for step in range(6):
    fill(comb, [hexagon(at(*c), R - 4) for c in cells if RNG.randrange(6) == step],
         "#1b1005", 25 + 9 * step)
outline(comb, [at(*c) for c in cells], R - 3, 2.5, "#4a2e0c", 70)

halo = layer("halo")
fill(halo, [hexagon(at(*c), R + 8) for c in reached], "#e08a12", 60)
fill(halo, [hexagon(at(*changed), R + 30)], "#ffcf5a", 100)
blur(halo, 42)

lit = layer("lit")
for distance, colour in ((1, "#f0a324"), (2, "#cf7d12"), (3, "#9a560b")):
    here = [at(*c) for c, d in reached.items() if d == distance]
    fill(lit, [hexagon(c, R - 5) for c in here], colour)
    outline(lit, here, R - 5, 5, "#ffd27a", 45)
fill(lit, [hexagon(at(*changed), R - 3)], "#fff0c2")
outline(lit, [at(*changed)], R - 3, 7, "#ffc23d")


# ---- the swarm -------------------------------------------------------------

SPINE = [(cx - 60, cy + 30), (cx + 40, cy - 40), (2215, 400), (2060, 165), (1700, 150),
         (1400, 330), (1060, 330), (740, 165), (380, 175), (-40, 330), (-300, 380)]


def spine(t):
    """Catmull-Rom through SPINE; t runs from 0 to 1."""
    n = len(SPINE) - 3
    s = min(max(t, 0.0), 0.99999) * n
    i = int(s)
    f = s - i
    a, b, c, d = SPINE[i:i + 4]
    return tuple(0.5 * (2 * b[k] + (c[k] - a[k]) * f
                        + (2 * a[k] - 5 * b[k] + 4 * c[k] - d[k]) * f * f
                        + (3 * b[k] - a[k] - 3 * c[k] + d[k]) * f ** 3) for k in (0, 1))


def bee_at(t, v, noise=1.0):
    """A place on a twisting ribbon seen from the side: x, y, heading, depth."""
    x, y = spine(t)
    nx, ny = spine(t + 0.004)
    heading = math.atan2(ny - y, nx - x)
    width = 12 + 165 * math.sin(math.pi * min(1, t * 1.02)) ** 0.8 * (0.72 + 0.28 * math.sin(9 * t))
    twist = 1.1 + 7.5 * t
    across = v * width * math.cos(twist) + RNG.gauss(0, 9 + 0.10 * width) * noise
    depth = v * math.sin(twist)
    along = RNG.gauss(0, 14) * noise
    return (x - math.sin(heading) * across + math.cos(heading) * along,
            y + math.cos(heading) * across + math.sin(heading) * along,
            heading + RNG.gauss(0, 0.28), depth)


def placed(points, x, y, heading, size):
    c, s = math.cos(heading) * size, math.sin(heading) * size
    return [(x + px * c - py * s, y + px * s + py * c) for px, py in points]


def oval(ox, oy, a, b, tilt=0.0, steps=10):
    c, s = math.cos(tilt), math.sin(tilt)
    made = []
    for k in range(steps):
        px, py = a * math.cos(2 * math.pi * k / steps), b * math.sin(2 * math.pi * k / steps)
        made.append((ox + px * c - py * s, oy + px * s + py * c))
    return made


def band(x0, x1, a=1.0, b=0.5):
    def half(x):
        return b * math.sqrt(max(0.0, 1 - (x / a) ** 2))
    xs = [x0 + (x1 - x0) * k / 4 for k in range(5)]
    return [(x, half(x)) for x in xs] + [(x, -half(x)) for x in reversed(xs)]


BODY = oval(0, 0, 1.0, 0.44)
WINGS = [oval(-0.15, 0.72, 0.62, 0.26, 2.2), oval(-0.15, -0.72, 0.62, 0.26, -2.2)]

SHADES = ["#8a4d0a", "#b56c10", "#dd8f1b", "#f4ae35", "#ffcb62", "#ffe3a0"]
flock = [[] for _ in range(18)]
for _ in range(3000):
    t = RNG.random() ** 0.92
    x, y, heading, depth = bee_at(t, RNG.uniform(-1, 1))
    near = (depth + 1) / 2
    size = 3.4 + 5.6 * near + RNG.random() * 1.8
    shade = min(5, max(0, int(near * 5 + RNG.random() * 1.4)))
    flock[shade * 3 + RNG.randrange(3)].append((x, y, heading, size))

glow = layer("swarm glow")
fill(glow, [placed(BODY, x, y, h, s * 2.2) for x, y, h, s in sum(flock[6:], [])], "#e08a12", 60)
blur(glow, 22)

swarm = layer("swarm")
for i, bees in enumerate(flock):
    fill(swarm, [placed(w, *bee) for bee in bees for w in WINGS], "#ffe9bd", 16 + i)
    fill(swarm, [placed(BODY, *bee) for bee in bees], SHADES[i // 3])

front = layer("front")
ROUND = oval(0, 0, 1.0, 0.5, steps=28)
FRONT_WINGS = [oval(-0.18, s * 0.78, 0.72, 0.29, s * 2.15, 20) for s in (1, -1)]
for t, v, size in ((0.035, 0.9, 22), (0.075, -1.0, 27), (0.125, 0.9, 24), (0.175, -0.9, 32),
                   (0.235, 0.5, 28), (0.30, 1.0, 25), (0.385, -0.9, 30), (0.48, 0.8, 23),
                   (0.585, -0.8, 27), (0.70, 0.9, 22), (0.81, -0.6, 20)):
    x, y, heading, _ = bee_at(t, v, 0.4)
    bee = (x, y, heading, size)
    fill(front, [placed(w, *bee) for w in FRONT_WINGS], "#fff4d8", 58)
    fill(front, [placed(oval(0.98, 0, 0.30, 0.30, steps=18), *bee)], "#3a2005")
    fill(front, [placed(ROUND, *bee)], "#ffbe3d")
    for stripe in ((-0.78, -0.52), (-0.28, -0.02), (0.22, 0.46)):
        fill(front, [placed(band(*stripe, b=0.5), *bee)], "#2a1604")


# ---- words -----------------------------------------------------------------

def words(text, font, size, x, y, colour):
    face = Gimp.Font.get_by_name(font)
    if face is None:
        raise ValueError("GIMP has no font named " + font)
    made = Gimp.TextLayer.new(image, text, face, size, Gimp.Unit.pixel())
    image.insert_layer(made, None, 0)
    made.set_color(Gegl.Color.new(colour))
    made.set_offsets(x, y)
    return made


Gimp.Selection.none(image)
shade = layer("shade")
fill(shade, [[(40, 560), (1240, 560), (1240, 860), (40, 860)]], "#0f0903", 88)
blur(shade, 60)
words("murmurat\u200cion", FONT, 190, 110, 560, "#ffe3a0")
words("Incremental testing. Test only what changes.", FONT_SMALL, 54, 120, 788, "#e0a040")

Gimp.Selection.none(image)
Gimp.context_pop()
image.flatten()
Gimp.file_save(Gimp.RunMode.NONINTERACTIVE, image, Gio.File.new_for_path(OUT), None)
image.delete()
print("saved", OUT)
