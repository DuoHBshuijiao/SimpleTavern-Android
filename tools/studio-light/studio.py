"""Paints the studio's reflections and prefilters them offline into the image-based light the stage loads.

The studio is a dark room with a large softbox overhead, a softer one behind the camera (so foil facing the
lens catches light), a thin strip just off-axis behind the camera, and two rim strips behind the subject.
Prefiltering it on the phone took ~1.8 s on the main thread at startup, so it is done here with Filament's cmgen
(same version as the runtime) and the result is committed as app/src/main/assets/ibl/studio_ibl.ktx.

Usage (from the repository root):
    python tools/studio-light/studio.py [path to cmgen]
Needs numpy. Writes build/studio-light/studio.hdr, then runs cmgen into the assets.
"""
import os
import shutil
import subprocess
import sys
from pathlib import Path

import numpy as np

W, H = 1024, 512
ROOT = Path(__file__).resolve().parents[2]
CMGEN = sys.argv[1] if len(sys.argv) > 1 else ROOT.parent / ".tools/filament-1.75.1/bin/cmgen.exe"


def norm(v):
    v = np.asarray(v, dtype=np.float64)
    return v / np.linalg.norm(v)


# Direction (world: +Y up, +Z towards the camera), up hint, angular half width and height (radians), colour.
SOFTBOXES = [
    # The key: a large softbox overhead.
    ((0, 1, 0.05), (0, 0, -1), 0.62, 0.38, (1.0, 0.95, 0.88), 5.0),
    # Broad, dim fill behind the camera: a faint sheen on anything facing the lens.
    ((0, 0.06, 1), (0, 1, 0), 0.55, 0.32, (1.0, 0.93, 0.84), 0.7),
    # A tall strip just off-axis behind the camera: as a card sways, its glint sweeps across the foil.
    ((0.36, 0.08, 1), (0, 1, 0), 0.06, 0.55, (1.0, 0.92, 0.80), 7.0),
    # Rim strips behind the subject.
    ((-1, 0.25, -0.55), (0, 1, 0), 0.05, 0.55, (0.82, 0.88, 1.0), 2.4),
    ((1, 0.12, -0.45), (0, 1, 0), 0.05, 0.5, (1.0, 0.84, 0.68), 1.6),
]


def soft(x, e):
    t = np.clip(x / e, 0, 1)
    return t * t * (3 - 2 * t)


def paint():
    # cmgen's equirect: column 0 is the -X direction... see the orientation check in the dev-plan notes; this
    # matches Filament's runtime convention: phi = 0 looks down +Z, increasing towards -X.
    y, x = np.mgrid[0:H, 0:W]
    theta = (y + 0.5) / H * np.pi
    phi = ((x + 0.5) / W - 0.5) * 2 * np.pi
    d = np.stack([-np.sin(theta) * np.sin(phi), np.cos(theta), np.sin(theta) * np.cos(phi)], axis=-1)

    # Near-black room: a touch of warm bounce from the floor, cooler towards the ceiling.
    up = d[..., 1]
    out = np.where(
        (up < 0)[..., None],
        np.array([0.018, 0.015, 0.012]),
        np.stack([0.010 + 0.006 * up, 0.010 + 0.007 * up, 0.013 + 0.010 * up], axis=-1),
    )
    for direction, up_hint, half_w, half_h, rgb, k in SOFTBOXES:
        c = norm(direction)
        r = norm(np.cross(c, up_hint))
        u = np.cross(r, c)
        z = d @ c
        with np.errstate(divide="ignore", invalid="ignore"):
            ax = np.arctan((d @ r) / z)
            ay = np.arctan((d @ u) / z)
        m = soft(half_w - np.abs(ax), 0.04) * soft(half_h - np.abs(ay), 0.04)
        m = np.where(z > 0, np.nan_to_num(m), 0)
        # Diffusion fabric: brightest in the middle, a little darker towards the frame.
        falloff = np.maximum(0.5, 1 - 0.25 * ((ax / half_w) ** 2 + (ay / half_h) ** 2))
        out = out + (np.array(rgb) * k)[None, None, :] * (m * np.nan_to_num(falloff))[..., None]
    return out.astype(np.float32)


def write_hdr(path, img):
    """Radiance RGBE, uncompressed scanlines."""
    h, w, _ = img.shape
    m = img.max(axis=-1)
    e = np.zeros_like(m, dtype=np.int32)
    mant, e = np.frexp(m)
    scale = np.where(m > 1e-32, mant * 256.0 / np.maximum(m, 1e-32), 0)
    rgbe = np.zeros((h, w, 4), dtype=np.uint8)
    rgbe[..., :3] = np.clip(img * scale[..., None], 0, 255).astype(np.uint8)
    rgbe[..., 3] = np.where(m > 1e-32, e + 128, 0).astype(np.uint8)
    with open(path, "wb") as f:
        f.write(b"#?RADIANCE\nFORMAT=32-bit_rle_rgbe\n\n")
        f.write(f"-Y {h} +X {w}\n".encode())
        f.write(rgbe.tobytes())


def main():
    work = os.path.join(ROOT, "build", "studio-light")
    os.makedirs(work, exist_ok=True)
    hdr = os.path.join(work, "studio.hdr")
    write_hdr(hdr, paint())
    subprocess.run([CMGEN, "-q", "--format=ktx", "--size=256", f"--deploy={work}", hdr], check=True)
    assets = os.path.join(ROOT, "app", "src", "main", "assets", "ibl")
    os.makedirs(assets, exist_ok=True)
    # cmgen names its output after the deploy directory.
    shutil.copy(os.path.join(work, "studio-light_ibl.ktx"), os.path.join(assets, "studio_ibl.ktx"))
    print("wrote", os.path.join(assets, "studio_ibl.ktx"))


if __name__ == "__main__":
    main()
