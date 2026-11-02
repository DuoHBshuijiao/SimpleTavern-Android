"""Re-measures CardPrint.FULL_LIGHT: how the scene lights the card in full-screen reading.

Capture full-screen reading with the text still on the card (frozen just before the screen takes over), e.g.
  sh tools/stage-shots/shot.sh fullA --ei chat <n> --ef pos <card> --ef fullAt 1
then: python -I tools/stage-shots/lit-ink.py build/stage-shots/fullA.png [x0 y0 x1 y1]
The box (screen pixels) must be plain paper inside the full-screen window; the default suits the 1179x2619
emulator. Prints the per-channel light to paste into FULL_LIGHT, and the inks it predicts, to compare with the
text on the capture.
"""
import sys
import numpy as np
from PIL import Image
from scipy.optimize import least_squares


def dec(c):
    c = np.asarray(c, float) / 255.0
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def enc(l):
    l = np.clip(l, 0, 1)
    return 255 * np.where(l <= 0.0031308, l * 12.92, 1.055 * l ** (1 / 2.4) - 0.055)


def pbr_neutral(c):
    c = np.array(c, float)
    x = c.min()
    c = c - (x - 6.25 * x * x if x < 0.08 else 0.04)
    peak, start = c.max(), 0.8 - 0.04
    if peak < start:
        return c
    d = 1 - start
    new = 1 - d * d / (peak + d - start)
    g = 1 - 1 / (0.15 * (peak - new) + 1)
    return c * new / peak * (1 - g) + new * g


PAPER = dec([0xEC, 0xE4, 0xD2])
INKS = {'body': [0x2A, 0x24, 0x1D], 'muted (italic)': [0x6E, 0x5B, 0x47], 'code': [0x4A, 0x3B, 0x2A], 'foil': [0xC9, 0xA3, 0x54]}

img = np.asarray(Image.open(sys.argv[1]).convert('RGB')).astype(float)
x0, y0, x1, y1 = map(int, sys.argv[2:6]) if len(sys.argv) >= 6 else (300, 1400, 900, 1700)
paper = img[y0:y1, x0:x1].reshape(-1, 3).mean(0)
light = least_squares(lambda D: enc(pbr_neutral(PAPER * D)) - paper, [0.3, 0.3, 0.3], bounds=(0, 5)).x
print('paper on screen', paper.round(1))
print('FULL_LIGHT = floatArrayOf(%.3ff, %.3ff, %.3ff)' % tuple(light))
for name, ink in INKS.items():
    print('  %-15s %s -> %s' % (name, ink, enc(pbr_neutral(dec(ink) * light)).round(0)))
