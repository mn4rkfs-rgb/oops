# -*- coding: utf-8 -*-
"""
Manhwa Cleaner Pro  -  bot_fixed.py   (v4)
==========================================
Target: Windows 10, Python 3.11, CPU only
  discord.py 2.7.1 | paddleocr 2.7.3 | paddlepaddle 2.6.2 | simple-lama-inpainting 0.1.0
  numpy 1.26.4 | opencv-python 4.6.0.66 | gdown 6.5.2 | python-dotenv

v4 changes
  * Image size is checked BEFORE the pixels are decoded; default limit in low-memory
    mode is 32 MP (MAX_PIXELS_M in .env).
  * Google Drive folders: files are listed first, only images are downloaded one by one and
    the download stops as soon as MAX_DRIVE_MB is exceeded.
  * Final / error messages always try: status edit -> channel -> DM, and the save location
    of the results is always logged and shown.
  * LaMa crops have a HARD area cap (LAMA_HARD_AREA); larger ones are tightened to the
    masked components or fall back to OpenCV inpainting, so one huge crop cannot exhaust RAM.

Per page (heavy work runs in worker processes, Discord never freezes):
  1. OCR detection only (sliced + overlap for long pages, duplicates removed).
  2. Boxes are merged into text blocks (same bubble only: aligned + close).
  3. Each block is classified by REAL bubble evidence: a closed region around the
     text (flood fill of the local colour), bounded in size, compact, with a clear
     border. Calm background alone is NOT enough.
  4. Text-pixel mask: Lab distance from a local background estimate + hysteresis
     + adaptive-threshold retry. Limited to the bubble interior so the outline is
     never erased. If separation is not trustworthy the box is skipped and logged
     (or erased only when the surrounding is flat, where that is harmless).
  5. Inpainting: flat / gradient areas are filled analytically (polynomial surface),
     the rest by LaMa in grouped crops. A LaMa failure falls back to OpenCV.
  6. Lossless PNG, same size, alpha + ICC kept.

Run:        python bot_fixed.py
Test local: python bot_fixed.py test page.jpg [--sfx]   (also writes a debug overlay)
"""

import asyncio
import gc
import inspect
import ipaddress
import json
import logging
import mimetypes
import multiprocessing
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile
from concurrent.futures import ProcessPoolExecutor
from concurrent.futures.process import BrokenProcessPool
from pathlib import Path
from typing import Optional
from urllib.parse import urljoin, urlparse

import aiohttp
import cv2
import discord
import numpy as np
from discord import app_commands
from dotenv import load_dotenv
from PIL import Image, UnidentifiedImageError

BASE_DIR = Path(__file__).resolve().parent
load_dotenv(BASE_DIR / ".env")

# ----------------------------------------------------------------------------
# Settings (all can be overridden from .env)
# ----------------------------------------------------------------------------


def _env_int(name, default):
    try:
        return int(os.getenv(name, "").strip() or default)
    except ValueError:
        return default


def _env_float(name, default):
    try:
        return float(os.getenv(name, "").strip() or default)
    except ValueError:
        return default


def _ram_gb():
    """(total, available) RAM in GB."""
    try:
        if os.name == "nt":
            import ctypes

            class MemStatus(ctypes.Structure):
                _fields_ = [("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                            ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                            ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                            ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                            ("sullAvailExtendedVirtual", ctypes.c_ulonglong)]

            st = MemStatus()
            st.dwLength = ctypes.sizeof(MemStatus)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st))
            return st.ullTotalPhys / 1024 ** 3, st.ullAvailPhys / 1024 ** 3
        page = os.sysconf("SC_PAGE_SIZE")
        return (page * os.sysconf("SC_PHYS_PAGES") / 1024 ** 3,
                page * os.sysconf("SC_AVPHYS_PAGES") / 1024 ** 3)
    except Exception:
        return 8.0, 4.0


CPU_COUNT = os.cpu_count() or 2
RAM_GB, RAM_FREE_GB = _ram_gb()
# Low-memory profile (automatic below 6 GB RAM, or force with LOW_MEMORY=1/0 in .env):
# ONE worker only. A second worker would load a second copy of OCR + LaMa and Windows
# would start using the (very slow) virtual memory.
LOW_MEM = _env_int("LOW_MEMORY", 1 if RAM_GB < 6 else 0) == 1
if LOW_MEM:
    WORKERS = 1
    THREADS = max(1, min(CPU_COUNT, _env_int("THREADS_PER_WORKER", 2)))
else:
    # one worker per 4 cores and per ~3.5 GB of FREE RAM, at most 2 by default
    _AUTO_WORKERS = max(1, min(2, CPU_COUNT // 4, int((RAM_FREE_GB - 2.0) // 3.5)))
    WORKERS = max(1, min(4, _env_int("WORKERS", _AUTO_WORKERS)))
    THREADS = max(1, _env_int("THREADS_PER_WORKER", CPU_COUNT // WORKERS))
USE_LAMA = _env_int("USE_LAMA", 1) == 1   # USE_LAMA=0: OpenCV inpainting only (saves ~1 GB RAM, lower quality)

# OCR
OCR_LANG = os.getenv("OCR_LANG", "en").strip() or "en"         # en / korean / japan / ch / ar
OCR_DET_THRESH = _env_float("OCR_DET_THRESH", 0.25)             # lower = finds fainter text
OCR_BOX_THRESH = _env_float("OCR_BOX_THRESH", 0.5)
OCR_UNCLIP = _env_float("OCR_UNCLIP", 1.8)                      # box growth around glyphs
OCR_ENHANCE = _env_int("OCR_ENHANCE", 0) == 1                   # CLAHE before OCR
SLICE_H = max(600, _env_int("OCR_SLICE_H", 1200 if LOW_MEM else 1600))               # long page slice height
SLICE_OVERLAP = max(64, _env_int("OCR_SLICE_OVERLAP", 120 if LOW_MEM else 200))

# mask / inpainting
TEXT_DE_MIN = _env_float("TEXT_DE_MIN", 14.0)    # minimum colour distance of text from background
LAMA_CONTEXT = _env_int("LAMA_CONTEXT", 40 if LOW_MEM else 56)      # context pixels around text for LaMa
LAMA_MAX_AREA = _env_int("LAMA_MAX_AREA", 400_000 if LOW_MEM else 900_000)   # grouping limit (pixels)
# absolute cap for ONE LaMa call (pixels). Bigger crops are tightened, then fall back to OpenCV.
LAMA_HARD_AREA = max(LAMA_MAX_AREA, _env_int("LAMA_HARD_AREA", 800_000 if LOW_MEM else 2_000_000))
MERGE_GAP = 15 if LOW_MEM else 21
FLAT_STD = _env_float("FLAT_STD", 5.0)           # std below which an area is a flat colour
GRAD_RMS = _env_float("GRAD_RMS", 4.0)           # max residual of the gradient surface fit
DEBUG_MASKS = _env_int("DEBUG_MASKS", 0) == 1    # save overlays into ./debug
BUBBLE_MODE = os.getenv("BUBBLE_MODE", "balanced").strip().lower()   # strict | balanced | lenient
SFX_FALLBACK = os.getenv("SFX_FALLBACK", "polygon").strip().lower()  # polygon | skip (sfx=True only)
_MODES = {
    "strict":   {"cov": 0.85, "solid": 0.70, "edge_frac": 0.70, "sides_grad": 3.0},
    "balanced": {"cov": 0.80, "solid": 0.60, "edge_frac": 0.50, "sides_grad": 4.0},
    "lenient":  {"cov": 0.70, "solid": 0.50, "edge_frac": 0.35, "sides_grad": 7.0},
}
CFG = _MODES.get(BUBBLE_MODE, _MODES["balanced"])

# bot
MAX_IMAGES = max(1, _env_int("MAX_IMAGES", 150))
PAGE_TIMEOUT = max(60, _env_int("PAGE_TIMEOUT", 900))   # seconds per page
MAX_DOWNLOAD_MB = _env_int("MAX_DOWNLOAD_MB", 30 if LOW_MEM else 100)     # one direct-link image
MAX_DRIVE_MB = max(10, _env_int("MAX_DRIVE_MB", 500 if LOW_MEM else 1500))  # whole Drive file/folder
# working arrays need ~6 bytes/pixel (RGB + gray + edges + mask) plus a transient copy while
# decoding, so 32 MP ~ 200 MB steady / ~300 MB peak. Checked BEFORE decoding.
MAX_PIXELS = _env_int("MAX_PIXELS_M", 32 if LOW_MEM else 60) * 1_000_000
SEND_RETRIES = 3
MAX_QUEUE = max(1, _env_int("MAX_QUEUE", 5))   # jobs waiting + running; more are refused
RAM_GUARD = _env_int("RAM_GUARD", 1) == 1   # refuse a page when free RAM is too low (instead of crashing)

IMG_EXT = {".png", ".jpg", ".jpeg", ".webp", ".bmp", ".tif", ".tiff"}
DRIVE_HOSTS = {"drive.google.com", "docs.google.com", "drive.usercontent.google.com"}

log = logging.getLogger("manhwa-bot")

# ============================================================================
#  PART 1 - worker process (no Discord code here)
# ============================================================================

_OCR = None
_LAMA = None


def init_worker(threads, lang):
    """Runs ONCE per worker process: loads the models."""
    global _OCR, _LAMA
    os.environ["KMP_DUPLICATE_LIB_OK"] = "TRUE"   # torch + paddle both ship OpenMP
    os.environ["OMP_NUM_THREADS"] = str(threads)
    os.environ["MKL_NUM_THREADS"] = str(threads)
    os.environ["OPENBLAS_NUM_THREADS"] = str(threads)
    Image.MAX_IMAGE_PIXELS = None
    cv2.setNumThreads(threads)

    if USE_LAMA:
        import torch  # imported before paddle on purpose (DLL load order on Windows)
        torch.set_num_threads(threads)
        try:
            torch.set_num_interop_threads(1)
        except RuntimeError:
            pass
        from simple_lama_inpainting import SimpleLama
        _LAMA = SimpleLama()

    import paddleocr
    from paddleocr import PaddleOCR
    if str(getattr(paddleocr, "__version__", "2")).split(".")[0] != "2":
        raise RuntimeError("PaddleOCR 2.x required: pip install paddleocr==2.7.3")
    _OCR = PaddleOCR(
        use_angle_cls=False, lang=lang, show_log=False, use_gpu=False, cpu_threads=threads,
        det_limit_side_len=SLICE_H, det_limit_type="max",
        det_db_thresh=OCR_DET_THRESH, det_db_box_thresh=OCR_BOX_THRESH,
        det_db_unclip_ratio=OCR_UNCLIP,
    )
    return True


def ping():
    return _OCR is not None and (_LAMA is not None or not USE_LAMA)


def _odd(n):
    n = int(round(float(n)))
    return n if n % 2 == 1 else n + 1


def _ellipse(k):
    k = _odd(k)
    return cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k))


# ---------------------------------------------------------------- detection


def _extract_points(item):
    """Accepts [[x,y]x4] (det only) or [[[x,y]x4], (text, conf)] (det+rec)."""
    try:
        if (len(item) == 2 and isinstance(item[1], (list, tuple))
                and len(item[1]) == 2 and isinstance(item[1][0], str)):
            item = item[0]
        pts = np.asarray(item, dtype=np.float32).reshape(-1, 2)
        return pts if len(pts) >= 4 else None
    except Exception:
        return None


def _poly_rect(poly, W, H):
    return (max(0, int(np.floor(poly[:, 0].min()))), max(0, int(np.floor(poly[:, 1].min()))),
            min(W, int(np.ceil(poly[:, 0].max()))), min(H, int(np.ceil(poly[:, 1].max()))))


def _slice_starts(h):
    if h <= SLICE_H:
        return [0]
    step = SLICE_H - SLICE_OVERLAP
    starts, y = [], 0
    while True:
        starts.append(y)
        if y + SLICE_H >= h:
            break
        y += step
    starts[-1] = max(0, h - SLICE_H)
    return list(dict.fromkeys(starts))



def detect_text(rgb):
    """Text polygons for the whole page. Use PaddleOCR's detector directly.

    Calling PaddleOCR.ocr(..., rec=False) in some PaddleOCR 2.7 builds can
    trigger NumPy's ambiguous-array truth-value check inside the wrapper.
    text_detector returns the detection boxes without that wrapper.
    """
    H, W = rgb.shape[:2]
    polys = []
    detector = getattr(_OCR, "text_detector", None)
    if not callable(detector):
        raise RuntimeError(
            "PaddleOCR text_detector is unavailable; expected PaddleOCR 2.x"
        )

    for y in _slice_starts(H):
        part = rgb[y:y + SLICE_H]

        if OCR_ENHANCE:
            lab = cv2.cvtColor(part, cv2.COLOR_RGB2LAB)
            lab[:, :, 0] = cv2.createCLAHE(
                clipLimit=2.0,
                tileGridSize=(8, 8)
            ).apply(lab[:, :, 0])
            part = cv2.cvtColor(lab, cv2.COLOR_LAB2RGB)

        image_bgr = np.ascontiguousarray(part[:, :, ::-1])
        detected = detector(image_bgr)

        # PaddleOCR 2.x normally returns (boxes, elapsed_seconds).
        # Accept either that tuple or boxes alone.
        boxes = detected[0] if isinstance(detected, tuple) else detected
        if boxes is None:
            continue

        if isinstance(boxes, np.ndarray):
            if boxes.size == 0:
                continue
            page_result = list(boxes)
        else:
            page_result = boxes

        if page_result is None:
            continue

        for item in page_result:
            pts = _extract_points(item)
            if pts is not None:
                pts[:, 1] += y
                polys.append(pts)

    return _dedupe(polys, W, H)

def _dedupe(polys, W, H):
    """Remove duplicates caused by the overlap between slices (keeps the larger box)."""
    rects = [_poly_rect(p, W, H) for p in polys]
    order = sorted(range(len(polys)),
                   key=lambda i: -((rects[i][2] - rects[i][0]) * (rects[i][3] - rects[i][1])))
    kept = []
    for i in order:
        x0, y0, x1, y1 = rects[i]
        area = max(1, (x1 - x0) * (y1 - y0))
        dup = False
        for j in kept:
            kx0, ky0, kx1, ky1 = rects[j]
            iw, ih = min(x1, kx1) - max(x0, kx0), min(y1, ky1) - max(y0, ky0)
            if iw > 0 and ih > 0 and iw * ih / area > 0.7:
                dup = True
                break
        if not dup:
            kept.append(i)
    return [polys[i] for i in sorted(kept)]


def _separated(edges, a, b):
    """True if a continuous border line runs between two boxes (= different bubbles)."""
    if edges is None:
        return False
    gap_x = max(0, max(a[0], b[0]) - min(a[2], b[2]))
    gap_y = max(0, max(a[1], b[1]) - min(a[3], b[3]))
    if gap_y > 2 and gap_x == 0:                       # stacked
        ya, yb = (a[3], b[1]) if a[3] <= b[1] else (b[3], a[1])
        strip = edges[ya:yb, max(a[0], b[0]):min(a[2], b[2])]
        axis = 0
    elif gap_x > 2 and gap_y == 0:                     # side by side
        xa, xb = (a[2], b[0]) if a[2] <= b[0] else (b[2], a[0])
        strip = edges[max(a[1], b[1]):min(a[3], b[3]), xa:xb]
        axis = 1
    else:
        return False
    if strip.ndim != 2 or min(strip.shape) < 2:
        return False
    return float(strip.any(axis=axis).mean()) >= 0.8


def group_boxes(rects, edges=None):
    """Merge lines of the SAME bubble: boxes must be close, aligned (overlap along the
    other axis) and NOT separated by a border line, so neighbouring bubbles stay apart."""
    n = len(rects)
    parent = list(range(n))

    def find(a):
        while parent[a] != a:
            parent[a] = parent[parent[a]]
            a = parent[a]
        return a

    for i in range(n):
        a = rects[i]
        aw, ah = a[2] - a[0], a[3] - a[1]
        for j in range(i + 1, n):
            b = rects[j]
            bw, bh = b[2] - b[0], b[3] - b[1]
            g = min(aw, ah, bw, bh)
            gap_x = max(0, max(a[0], b[0]) - min(a[2], b[2]))
            gap_y = max(0, max(a[1], b[1]) - min(a[3], b[3]))
            ov_x = max(0, min(a[2], b[2]) - max(a[0], b[0])) / max(1, min(aw, bw))
            ov_y = max(0, min(a[3], b[3]) - max(a[1], b[1])) / max(1, min(ah, bh))
            if ((gap_x == 0 and gap_y == 0)
                    or (ov_x >= 0.3 and gap_y <= g)
                    or (ov_y >= 0.3 and gap_x <= g)):
                if not _separated(edges, a, b):
                    parent[find(i)] = find(j)
    groups = {}
    for i in range(n):
        groups.setdefault(find(i), []).append(i)
    return list(groups.values())


# ------------------------------------------------------ bubble classification


def _lab_dist(a, b):
    """Colour distance in Lab (uint8 OpenCV Lab, L rescaled to 0..100)."""
    d = np.asarray(a, np.float32) - np.asarray(b, np.float32)
    d[..., 0] = d[..., 0] / 2.55
    return np.sqrt((d * d).sum(axis=-1))


def _outline_sides(gray, rect):
    """Number of sides of the block that have a THIN outline line nearby."""
    x0, y0, x1, y1 = rect
    H, W = gray.shape
    E = int(np.clip(1.2 * min(x1 - x0, y1 - y0), 16, 90))
    X0, Y0, X1, Y1 = max(0, x0 - E), max(0, y0 - E), min(W, x1 + E), min(H, y1 + E)
    win = cv2.GaussianBlur(gray[Y0:Y1, X0:X1], (3, 3), 0)
    edges = cv2.Canny(win, 40, 110) > 0
    ix0, iy0, ix1, iy1 = x0 - X0, y0 - Y0, x1 - X0, y1 - Y0
    strips = [edges[iy0:iy1, :ix0], edges[iy0:iy1, ix1:], edges[:iy0, ix0:ix1], edges[iy1:, ix0:ix1]]
    sides = 0
    for k, s in enumerate(strips):
        if s.size == 0 or (s.shape[1] if k < 2 else s.shape[0]) < 3:
            continue
        # a real outline = high coverage but LOW density (busy art has edges everywhere)
        if s.any(axis=1 if k < 2 else 0).mean() >= 0.6 and s.mean() <= 0.3:
            sides += 1
    return sides


def _ring_gradient(gray, rect):
    x0, y0, x1, y1 = rect
    H, W = gray.shape
    p = int(np.clip(0.3 * min(x1 - x0, y1 - y0) + 4, 8, 30))
    X0, Y0, X1, Y1 = max(0, x0 - p), max(0, y0 - p), min(W, x1 + p), min(H, y1 + p)
    region = cv2.GaussianBlur(gray[Y0:Y1, X0:X1], (3, 3), 0)
    ring = np.ones(region.shape, dtype=bool)
    ring[y0 - Y0:y1 - Y0, x0 - X0:x1 - X0] = False
    if ring.sum() < 40:
        return 99.0
    gx = cv2.Sobel(region, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(region, cv2.CV_32F, 0, 1, ksize=3)
    return float(np.median((np.sqrt(gx * gx + gy * gy) / 8.0)[ring]))


def _window(shape, rect):
    H, W = shape[:2]
    x0, y0, x1, y1 = rect
    E = int(np.clip(1.2 * max(x1 - x0, y1 - y0) + 40, 80, 300))
    return max(0, x0 - E), max(0, y0 - E), min(W, x1 + E), min(H, y1 + E)


def _seed_points(rect, win, w, h):
    """Points just outside the text block (window coordinates)."""
    x0, y0, x1, y1 = rect
    rx0, ry0, rx1, ry1 = x0 - win[0], y0 - win[1], x1 - win[0], y1 - win[1]
    d = max(3, int(0.12 * min(x1 - x0, y1 - y0)))
    xs = [rx0 - d, rx0 + (rx1 - rx0) // 4, (rx0 + rx1) // 2, rx0 + 3 * (rx1 - rx0) // 4, rx1 + d]
    ys = [ry0 - d, (ry0 + ry1) // 2, ry1 + d]
    return [(x, y) for x in xs for y in ys
            if (y != ys[1] or x in (xs[0], xs[-1])) and 0 <= x < w and 0 <= y < h]


def _accept_region(R, rect, win, shape, lab, edge_mode):
    """Validate a candidate bubble interior R (window coords). Returns the filled
    boolean mask, or None. Colour regions must have a visibly different border;
    edge-based regions must have a bubble-like shape (ellipse or rectangle)."""
    H, W = shape[:2]
    wx0, wy0, wx1, wy1 = win
    x0, y0, x1, y1 = rect
    bw, bh = x1 - x0, y1 - y0
    rx0, ry0, rx1, ry1 = x0 - wx0, y0 - wy0, x1 - wx0, y1 - wy0
    h, w = R.shape
    if R.sum() == 0:
        return None

    # open background leaks to the window border (only borders that are not image edges)
    sides = []
    if wy0 > 0:
        sides.append(R[0, :])
    if wy1 < H:
        sides.append(R[-1, :])
    if wx0 > 0:
        sides.append(R[:, 0])
    if wx1 < W:
        sides.append(R[:, -1])
    if sides and sum(int(s_.sum()) for s_ in sides) / sum(len(s_) for s_ in sides) > 0.08:
        return None

    cnts, _ = cv2.findContours(R, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not cnts:
        return None
    filled = np.zeros_like(R)
    cv2.drawContours(filled, cnts, -1, 1, thickness=-1)
    _, comps = cv2.connectedComponents(filled, connectivity=4)
    lbl = comps[min(h - 1, (ry0 + ry1) // 2), min(w - 1, (rx0 + rx1) // 2)]
    if lbl == 0:
        return None
    comp = comps == lbl
    # strokes touching the border leave small notches: close them so the text stays inside
    comp = cv2.morphologyEx(comp.astype(np.uint8), cv2.MORPH_CLOSE, _ellipse(9)) > 0

    if comp[ry0:ry1, rx0:rx1].mean() < CFG["cov"]:      # block must lie (almost) inside
        return None
    area = int(comp.sum())
    if area < 1.1 * bw * bh:                            # bigger than the text itself
        return None
    cnt = max(cv2.findContours(comp.astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)[0],
              key=cv2.contourArea)
    carea = cv2.contourArea(cnt)
    hull = cv2.contourArea(cv2.convexHull(cnt))
    if hull <= 0 or carea / hull < CFG["solid"]:        # compact shape
        return None

    if edge_mode:
        # edges alone can enclose any art cell, so demand a bubble-like shape and size
        if area > 40 * bw * bh:
            return None
        ok_shape = False
        if len(cnt) >= 5:
            (_, _), (ma, mi), _ = cv2.fitEllipse(cnt)
            ell = np.pi * ma * mi / 4.0
            ok_shape = ell > 0 and 0.85 <= carea / ell <= 1.2
        if not ok_shape:
            (_, _), (rw, rh), _ = cv2.minAreaRect(cnt)
            ok_shape = rw * rh > 0 and carea / (rw * rh) >= 0.9
        return comp if ok_shape else None

    # colour mode: the other side of the border must look different from the interior
    inside_px = lab[comp & (R > 0)]
    if len(inside_px) > 6000:
        inside_px = inside_px[:: len(inside_px) // 6000 + 1]
    inner = np.median(inside_px, axis=0)
    ring = (cv2.dilate(comp.astype(np.uint8), _ellipse(7)) > 0) & (~comp)
    if ring.sum() >= 30 and float((_lab_dist(lab[ring], inner) > 12).mean()) < CFG["edge_frac"]:
        return None
    return comp


def _closed_region(rgb, rect):
    """Colour path: flood the local colour (floating range, follows gradients) from just
    outside the text block. Works for white / dark / coloured / gradient bubbles."""
    win = _window(rgb.shape, rect)
    wx0, wy0, wx1, wy1 = win
    lab = cv2.GaussianBlur(cv2.cvtColor(rgb[wy0:wy1, wx0:wx1], cv2.COLOR_RGB2LAB), (3, 3), 0)
    h, w = lab.shape[:2]
    seeds = _seed_points(rect, win, w, h)
    if not seeds:
        return None
    cols = np.array([lab[y, x] for x, y in seeds], np.float32)
    ref = np.median(cols, axis=0)
    seeds = [sd for sd, c in zip(seeds, cols) if _lab_dist(c, ref) <= 22]
    if not seeds:
        return None
    fm = np.zeros((h + 2, w + 2), np.uint8)
    flags = 4 | cv2.FLOODFILL_MASK_ONLY | (255 << 8)
    for sx, sy in seeds:
        if not fm[sy + 1, sx + 1]:
            cv2.floodFill(lab, fm, (sx, sy), 0, (7, 6, 6, 0), (7, 6, 6, 0), flags)
    comp = _accept_region((fm[1:-1, 1:-1] > 0).astype(np.uint8), rect, win, rgb.shape, lab, False)
    return None if comp is None else (wx0, wy0, comp)


def _outline_region(gray, rect, shape):
    """Edge path: find the closed outline drawn around the text. The interior colour is
    ignored, so semi-transparent bubbles (art visible through them) still work."""
    win = _window(shape, rect)
    wx0, wy0, wx1, wy1 = win
    g = cv2.GaussianBlur(gray[wy0:wy1, wx0:wx1], (3, 3), 0)
    edges = cv2.Canny(g, 60, 150)
    h, w = edges.shape
    x0, y0, x1, y1 = rect
    rx0, ry0, rx1, ry1 = x0 - wx0, y0 - wy0, x1 - wx0, y1 - wy0
    edges[max(0, ry0 - 3):ry1 + 3, max(0, rx0 - 3):rx1 + 3] = 0     # ignore the text itself
    edges = cv2.morphologyEx(edges, cv2.MORPH_CLOSE, _ellipse(5))    # close small outline gaps
    edges = cv2.dilate(edges, np.ones((3, 3), np.uint8))
    seeds = _seed_points(rect, win, w, h) + [(min(w - 1, (rx0 + rx1) // 2), min(h - 1, (ry0 + ry1) // 2))]
    fm = np.zeros((h + 2, w + 2), np.uint8)
    flags = 4 | cv2.FLOODFILL_MASK_ONLY | (255 << 8)
    for sx, sy in seeds:
        if edges[sy, sx] == 0 and not fm[sy + 1, sx + 1]:
            cv2.floodFill(edges, fm, (sx, sy), 0, 0, 0, flags)
    comp = _accept_region((fm[1:-1, 1:-1] > 0).astype(np.uint8), rect, win, shape, None, True)
    return None if comp is None else (wx0, wy0, comp)


def classify_block(rgb, gray, rect):
    """Returns (kind, region). kind: 'flood' | 'outline' | 'sides' | None (not a bubble).
    Calm background alone is never enough: a closed bubble shape is required."""
    region = _closed_region(rgb, rect)
    if region is not None:
        return "flood", region
    region = _outline_region(gray, rect, rgb.shape)
    if region is not None:
        return "outline", region
    # ornamented bubbles: thin outline on >=3 sides and a quiet surrounding
    if _outline_sides(gray, rect) >= 3 and _ring_gradient(gray, rect) <= CFG["sides_grad"]:
        return "sides", None
    return None, None


# ------------------------------------------------------------------- masks


def _poly_roi(poly, ex0, ey0, ex1, ey1):
    roi = np.zeros((ey1 - ey0, ex1 - ex0), np.uint8)
    local = np.round(poly - np.array([ex0, ey0], dtype=np.float32)).astype(np.int32)
    cv2.fillPoly(roi, [local], 255)
    return roi


def _region_roi(region, ex0, ey0, ex1, ey1):
    """Bubble interior (+1px for anti-aliasing) cropped to the ROI, or None."""
    if region is None:
        return None
    wx0, wy0, m = region
    out = np.zeros((ey1 - ey0, ex1 - ex0), np.uint8)
    ix0, iy0 = max(ex0, wx0), max(ey0, wy0)
    ix1, iy1 = min(ex1, wx0 + m.shape[1]), min(ey1, wy0 + m.shape[0])
    if ix1 > ix0 and iy1 > iy0:
        out[iy0 - ey0:iy1 - ey0, ix0 - ex0:ix1 - ex0] = m[iy0 - wy0:iy1 - wy0, ix0 - wx0:ix1 - wx0]
    return cv2.dilate(out, np.ones((3, 3), np.uint8)) > 0


def _clean_specks(cand):
    n, lbl, st, _ = cv2.connectedComponentsWithStats(cand, connectivity=8)
    if n > 1:
        tiny = st[:, cv2.CC_STAT_AREA] < 3
        tiny[0] = False
        cand[tiny[lbl]] = 0
    return cand


def _hysteresis(strong, weak):
    """Weak pixels (anti-aliased edges) are kept only when connected to strong ones."""
    n, lbl = cv2.connectedComponents(weak.astype(np.uint8), connectivity=8)
    keep = np.zeros(n, bool)
    keep[np.unique(lbl[strong])] = True
    keep[0] = False
    return (keep[lbl].astype(np.uint8)) * 255


def _stroke_width(cand):
    dist = cv2.distanceTransform(cand, cv2.DIST_L2, 3)
    vals = dist[cand > 0]
    return 2.0 * float(np.percentile(vals, 90)) if vals.size else 0.0


def _mask_ok(cand, poly_area, short):
    """Is this really a set of thin glyph strokes? (coverage + stroke width)"""
    if not cand.any():
        return False
    cov = np.count_nonzero(cand) / max(1, poly_area)
    if cov < 0.03 or cov > 0.7:
        return False
    return _stroke_width(cand) <= 0.45 * short


def _adaptive_candidate(L, de, thr, allowed, short, poly_area):
    """Second attempt for low-contrast text: adaptive threshold on lightness."""
    blk = _odd(np.clip(0.9 * short + 7, 11, 51))
    best, best_cov = None, 9.0
    for dark in (True, False):
        flag = cv2.THRESH_BINARY_INV if dark else cv2.THRESH_BINARY
        b = cv2.adaptiveThreshold(L, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, flag, blk, 7 if dark else -7) > 0
        cand = _clean_specks(((b & (de > 0.4 * thr) & allowed).astype(np.uint8)) * 255)
        if _mask_ok(cand, poly_area, short):
            cov = np.count_nonzero(cand) / max(1, poly_area)
            if cov < best_cov:
                best, best_cov = cand, cov
    return best


def segment_text_box(rgb, poly, rect, region):
    """Pixel-accurate text mask for one OCR box inside a bubble.

    Returns (roi_rect, mask_or_None, status) with status in
    ok | adaptive | poly_flat | uncertain.
    """
    H, W = rgb.shape[:2]
    x0, y0, x1, y1 = rect
    short = max(1, min(x1 - x0, y1 - y0))
    kbg = _odd(np.clip(0.7 * short + 6, 9, 41))
    m = kbg // 2 + 3
    ex0, ey0, ex1, ey1 = max(0, x0 - m), max(0, y0 - m), min(W, x1 + m), min(H, y1 + m)
    roi_rect = (ex0, ey0, ex1, ey1)

    roi = np.ascontiguousarray(rgb[ey0:ey1, ex0:ex1])
    poly_mask = _poly_roi(poly, ex0, ey0, ex1, ey1)
    poly_area = max(1, int(np.count_nonzero(poly_mask)))
    poly_in = cv2.dilate(poly_mask, np.ones((3, 3), np.uint8))
    allowed = poly_in > 0
    reg = _region_roi(region, ex0, ey0, ex1, ey1)
    if reg is not None:
        allowed &= reg          # never touch the bubble outline / anything outside the interior

    lab = cv2.cvtColor(roi, cv2.COLOR_RGB2LAB)
    bg = cv2.medianBlur(lab, kbg)
    de = _lab_dist(lab, bg)
    outside = poly_in == 0
    noise = float(np.percentile(de[outside], 85)) if outside.sum() >= 30 else 3.0
    thr = float(np.clip(1.8 * noise + 6, TEXT_DE_MIN, 45))

    cand = _clean_specks(_hysteresis((de > thr) & allowed, (de > 0.5 * thr) & allowed))
    status = "ok"
    if not _mask_ok(cand, poly_area, short):
        cand = _adaptive_candidate(lab[:, :, 0], de, thr, allowed, short, poly_area)
        status = "adaptive"

    if cand is None:
        # Separation is not trustworthy. Erasing the polygon is harmless only when the
        # surrounding is a flat colour (the fill is then invisible); otherwise skip.
        if noise <= 6.0:
            final = cv2.dilate(poly_mask, _ellipse(3))
            if reg is not None:
                final = cv2.bitwise_and(final, reg.astype(np.uint8) * 255)
            return roi_rect, final, "poly_flat"
        return roi_rect, None, "uncertain"

    r = int(np.clip(round(0.35 * _stroke_width(cand)) + 1, 1, 4))
    grown = cv2.dilate(cand, _ellipse(2 * r + 1))
    final = cv2.bitwise_and(grown, cv2.dilate(poly_mask, _ellipse(2 * r + 1)))
    if reg is not None:
        final = cv2.bitwise_and(final, reg.astype(np.uint8) * 255)
    return roi_rect, final, status


def polygon_mask(poly, rect, W, H):
    """Last-resort SFX removal (sfx=True): the OCR polygon only, lightly grown."""
    x0, y0, x1, y1 = rect
    m = 4
    ex0, ey0, ex1, ey1 = max(0, x0 - m), max(0, y0 - m), min(W, x1 + m), min(H, y1 + m)
    return (ex0, ey0, ex1, ey1), cv2.dilate(_poly_roi(poly, ex0, ey0, ex1, ey1), _ellipse(3))


def _grow_sfx(part, poly, roi_rect):
    """SFX glyphs usually have an outline: grow the pixel mask a little, but never beyond
    a slightly enlarged text polygon."""
    ex0, ey0, ex1, ey1 = roi_rect
    limit = cv2.dilate(_poly_roi(poly, ex0, ey0, ex1, ey1), _ellipse(9))
    return cv2.bitwise_and(cv2.dilate(part, _ellipse(5)), limit)


def build_mask(rgb, polys, include_sfx):
    """Returns (mask, stats)."""
    H, W = rgb.shape[:2]
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    items = []
    for poly in polys:
        r = _poly_rect(poly, W, H)
        if r[2] - r[0] >= 4 and r[3] - r[1] >= 4:
            items.append((poly, r))
    mask = np.zeros((H, W), np.uint8)
    stats = {"bubbles": 0, "sfx": 0, "sfx_poly": 0, "poly_flat": 0, "uncertain": [], "blocks": []}
    if not items:
        return mask, stats

    rects = [r for _, r in items]
    edges = cv2.Canny(cv2.GaussianBlur(gray, (3, 3), 0), 60, 150)
    for group in group_boxes(rects, edges):
        union = (min(rects[i][0] for i in group), min(rects[i][1] for i in group),
                 max(rects[i][2] for i in group), max(rects[i][3] for i in group))
        kind, region = classify_block(rgb, gray, union)
        units = [(group, kind, region, union)]
        if kind is None and len(group) > 1:
            # two neighbouring bubbles may have been merged: judge every box on its own
            units = []
            for i in group:
                k, rg = classify_block(rgb, gray, rects[i])
                units.append(([i], k, rg, rects[i]))

        for ids, kind, region, urect in units:
            if kind is None and not include_sfx:
                # Conservative fallback: accept only dark OCR strokes on a
                # bright, locally uniform background. Never fill the whole OCR box.
                for i in ids:
                    poly, rect = items[i]
                    x0, y0, x1, y1 = rect
                    crop = rgb[y0:y1, x0:x1]
                    if crop.size == 0:
                        continue
                    g = gray[y0:y1, x0:x1]
                    hsv = cv2.cvtColor(crop, cv2.COLOR_RGB2HSV)
                    bright = (g >= 205) & (hsv[:, :, 1] <= 55)
                    dark = g <= 130
                    if bright.mean() < 0.45 or dark.mean() < 0.01:
                        continue
                    # Require a substantial white halo around dark pixels.
                    halo = cv2.dilate(dark.astype(np.uint8), _ellipse(9)) > 0
                    if bright[halo & ~dark].mean() < 0.40:
                        continue
                    pm = np.zeros(g.shape, np.uint8)
                    local = np.asarray(poly, dtype=np.int32) - np.array([x0,y0])
                    cv2.fillPoly(pm, [local], 1)
                    strokes = (dark & (pm > 0)).astype(np.uint8)
                    if strokes.sum() < 4:
                        continue
                    strokes = cv2.dilate(strokes, _ellipse(3))
                    mask[y0:y1, x0:x1] |= strokes
                    stats["uncertain"].append(rect)
                    stats["blocks"].append((rect, "white_text_fallback"))
                continue
            for i in ids:
                poly, rect = items[i]
                if kind is not None:
                    roi_rect, part, status = segment_text_box(rgb, poly, rect, region)
                    if part is None:
                        stats["uncertain"].append(rect)
                        stats["blocks"].append((rect, "uncertain"))
                        continue
                    if status == "poly_flat":
                        stats["poly_flat"] += 1
                else:  # SFX / text outside bubbles: letters first, polygon only as a fallback
                    roi_rect, part, status = segment_text_box(rgb, poly, rect, None)
                    if part is not None and status != "poly_flat":
                        part = _grow_sfx(part, poly, roi_rect)
                    elif part is None:
                        if SFX_FALLBACK != "polygon":
                            stats["uncertain"].append(rect)
                            stats["blocks"].append((rect, "uncertain"))
                            continue
                        roi_rect, part = polygon_mask(poly, rect, W, H)
                        stats["sfx_poly"] += 1
                ex0, ey0, ex1, ey1 = roi_rect
                mask[ey0:ey1, ex0:ex1] |= part
            stats["bubbles" if kind is not None else "sfx"] += 1
            stats["blocks"].append((urect, kind or "sfx"))
    del gray, edges
    return mask, stats


# --------------------------------------------------------------- inpainting


def _quad_terms(xs, ys):
    return np.stack([np.ones_like(xs), xs, ys, xs * xs, xs * ys, ys * ys], axis=1)


def _smooth_fill(crop, comp, any_mask):
    """Fill a region analytically when its surrounding is a flat colour or a smooth
    gradient (quadratic surface fitted to the ring around the hole).
    Returns (ys, xs, values) or None when LaMa is needed."""
    c8 = comp.astype(np.uint8)
    ring = (cv2.dilate(c8, _ellipse(11)) > 0) & (cv2.dilate(c8, _ellipse(3)) == 0) & (~any_mask)
    ys, xs = np.nonzero(ring)
    if len(xs) < 60:
        return None
    px = crop[ys, xs].astype(np.float32)
    my, mx = np.nonzero(comp)
    std = float(px.std(axis=0).max())
    if std <= FLAT_STD:
        fill = np.tile(np.median(px, axis=0), (len(mx), 1))
        noise = std
    else:
        cx, cy = float(xs.mean()), float(ys.mean())
        s = max(1.0, float(max(np.ptp(xs), np.ptp(ys))))
        A = _quad_terms((xs - cx) / s, (ys - cy) / s)
        coef = np.linalg.lstsq(A, px, rcond=None)[0]
        noise = float((px - A @ coef).std(axis=0).max())
        if noise > GRAD_RMS:
            return None
        fill = _quad_terms((mx - cx) / s, (my - cy) / s) @ coef
        if (fill < px.min(axis=0) - 10).any() or (fill > px.max(axis=0) + 10).any():
            return None
    if noise >= 1.2:  # keep the natural grain so the patch does not look flat
        fill = fill + np.random.default_rng(1234).normal(0, noise * 0.8, fill.shape)
    return my, mx, np.clip(fill, 0, 255).astype(np.uint8)


def _rects_touch(a, b):
    return a[0] < b[2] and b[0] < a[2] and a[1] < b[3] and b[1] < a[3]


def _group_rects(rects, max_area):
    """Merge overlapping crops into one LaMa call, but never far-apart sparse ones."""
    groups = [(list(r), [i]) for i, r in enumerate(rects)]
    area = lambda r: (r[2] - r[0]) * (r[3] - r[1])
    changed = True
    while changed:
        changed = False
        for a in range(len(groups)):
            for b in range(a + 1, len(groups)):
                ra, rb = groups[a][0], groups[b][0]
                if not _rects_touch(ra, rb):
                    continue
                u = [min(ra[0], rb[0]), min(ra[1], rb[1]), max(ra[2], rb[2]), max(ra[3], rb[3])]
                if area(u) <= max_area and area(u) <= 1.6 * (area(ra) + area(rb)):
                    groups[a] = (u, groups[a][1] + groups[b][1])
                    del groups[b]
                    changed = True
                    break
            if changed:
                break
    return groups


def _lama(img_rgb, mask255):
    h, w = img_rgb.shape[:2]
    res = _LAMA(Image.fromarray(img_rgb), Image.fromarray(mask255).convert("L"))
    arr = np.array(res.convert("RGB"))
    if arr.shape[0] < h or arr.shape[1] < w:
        arr = cv2.resize(arr, (w, h), interpolation=cv2.INTER_CUBIC)
    return arr[:h, :w]


def _inpaint_region(rgb, mask):
    """In place on (views of) a page band. Smooth areas are filled analytically,
    the rest by LaMa (grouped crops, hard area cap per call)."""
    H, W = mask.shape
    merged = cv2.dilate(mask, _ellipse(MERGE_GAP))
    n, labels, stats, _ = cv2.connectedComponentsWithStats(merged, connectivity=8)
    smooth_n = lama_calls = fallbacks = 0
    lama_ids, lama_rects, lama_boxes = [], [], []

    for i in sorted(range(1, n), key=lambda k: (stats[k][1], stats[k][0])):
        x, y, w, h = (int(v) for v in stats[i][:4])
        X0, Y0, X1, Y1 = max(0, x - 8), max(0, y - 8), min(W, x + w + 8), min(H, y + h + 8)
        comp = (labels[Y0:Y1, X0:X1] == i) & (mask[Y0:Y1, X0:X1] > 0)
        res = _smooth_fill(rgb[Y0:Y1, X0:X1], comp, mask[Y0:Y1, X0:X1] > 0)
        if res is not None:
            my, mx, vals = res
            rgb[Y0 + my, X0 + mx] = vals
            smooth_n += 1
        else:
            lama_ids.append(i)
            lama_boxes.append((x, y, x + w, y + h))
            lama_rects.append((max(0, x - LAMA_CONTEXT), max(0, y - LAMA_CONTEXT),
                               min(W, x + w + LAMA_CONTEXT), min(H, y + h + LAMA_CONTEXT)))

    if lama_ids:
        smooth_ids = np.array(sorted(set(range(1, n)) - set(lama_ids)), dtype=np.int32)
        for rect, idxs in _group_rects(lama_rects, LAMA_MAX_AREA):
            X0, Y0, X1, Y1 = rect
            use_lama = _LAMA is not None
            per_comp = False
            if (X1 - X0) * (Y1 - Y0) > LAMA_HARD_AREA:
                # one huge crop: keep only a small margin around the masked components
                bx = [lama_boxes[k] for k in idxs]
                mg = 16
                X0, Y0 = max(0, min(b[0] for b in bx) - mg), max(0, min(b[1] for b in bx) - mg)
                X1, Y1 = min(W, max(b[2] for b in bx) + mg), min(H, max(b[3] for b in bx) + mg)
                if (X1 - X0) * (Y1 - Y0) > LAMA_HARD_AREA:
                    use_lama = False
                    per_comp = True
                    log.warning("LaMa crop %dx%d exceeds LAMA_HARD_AREA; using OpenCV for it",
                                X1 - X0, Y1 - Y0)
            if per_comp:   # huge union: inpaint each component on its own small crop
                for k in idxs:
                    bx0, by0, bx1, by1 = lama_boxes[k]
                    cx0, cy0, cx1, cy1 = max(0, bx0 - 16), max(0, by0 - 16), min(W, bx1 + 16), min(H, by1 + 16)
                    lc = labels[cy0:cy1, cx0:cx1]
                    mc = mask[cy0:cy1, cx0:cx1] > 0
                    own_c = (lc == lama_ids[k]) & mc
                    hole = mc.copy()
                    if len(smooth_ids):
                        hole &= ~np.isin(lc, smooth_ids)
                    cr = np.ascontiguousarray(rgb[cy0:cy1, cx0:cx1])
                    rr = cv2.inpaint(cr, hole.astype(np.uint8) * 255, 5, cv2.INPAINT_TELEA)
                    rgb[cy0:cy1, cx0:cx1][own_c] = rr[own_c]
                    fallbacks += 1
                continue
            ids = np.array([lama_ids[k] for k in idxs], dtype=np.int32)
            lab_crop = labels[Y0:Y1, X0:X1]
            m_crop = mask[Y0:Y1, X0:X1] > 0
            own = np.isin(lab_crop, ids) & m_crop
            todo = m_crop.copy()
            if len(smooth_ids):
                todo &= ~np.isin(lab_crop, smooth_ids)
            crop = np.ascontiguousarray(rgb[Y0:Y1, X0:X1])
            todo255 = todo.astype(np.uint8) * 255
            if not use_lama:      # USE_LAMA=0 or oversize crop: classical inpainting only
                res = cv2.inpaint(crop, todo255, 5, cv2.INPAINT_TELEA)
                fallbacks += 1
            else:
                try:
                    res = _lama(crop, todo255)
                except Exception as e:  # never lose the page because of one crop
                    log.warning("LaMa failed (%r); using OpenCV inpaint", e)
                    res = cv2.inpaint(crop, todo255, 5, cv2.INPAINT_TELEA)
                    fallbacks += 1
            rgb[Y0:Y1, X0:X1][own] = res[own]
            lama_calls += 1
            del crop, res, own, todo, todo255, m_crop, lab_crop
    return smooth_n, lama_calls, fallbacks


def inpaint_page(rgb, mask):
    """In place. Long pages are processed in horizontal bands separated by rows without
    any text, so label/component arrays stay small (RAM) and the work stays local."""
    gap = MERGE_GAP + 2 * LAMA_CONTEXT + 24
    pad = LAMA_CONTEXT + MERGE_GAP + 8
    H = mask.shape[0]
    rows = np.flatnonzero(mask.any(axis=1))
    if rows.size == 0:
        return 0, 0, 0
    cuts = np.flatnonzero(np.diff(rows) > gap)
    starts = np.concatenate(([rows[0]], rows[cuts + 1]))
    ends = np.concatenate((rows[cuts], [rows[-1]])) + 1
    total = [0, 0, 0]
    for s0, e0 in zip(starts, ends):
        y0, y1 = max(0, int(s0) - pad), min(H, int(e0) + pad)
        part = _inpaint_region(rgb[y0:y1], mask[y0:y1])
        for k in range(3):
            total[k] += part[k]
        mask[int(s0):int(e0)] = 0     # already done: later bands must not redo these rows
        gc.collect()                  # free label arrays / torch buffers between bands
    return tuple(total)


# ------------------------------------------------------------- image in/out


def load_image(path):
    """Decode a page. The pixel limit is checked BEFORE decoding so a huge image is
    rejected without allocating its memory."""
    with Image.open(path) as im:
        size_px = im.size[0] * im.size[1]
        if size_px > MAX_PIXELS:
            raise ValueError("الصورة كبيرة جدًا (%d مليون بكسل؛ الحد %d). قسّميها أو ارفعي MAX_PIXELS_M في .env"
                             % (size_px // 1_000_000, MAX_PIXELS // 1_000_000))
        if RAM_GUARD:
            avail = _ram_gb()[1] * 1024 ** 3
            need = size_px * 10 + 300 * 1024 ** 2     # arrays + transient copy + headroom
            if avail < need:
                raise ValueError("الذاكرة المتاحة الآن (%.1f GB) لا تكفي لهذه الصورة (%d مليون بكسل). "
                                 "أغلقي البرامج الأخرى أو قسّميها." % (avail / 1024 ** 3, size_px // 1_000_000))
        im.load()
        mode, icc = im.mode, im.info.get("icc_profile")
        alpha = None
        if mode in ("I;16", "I;16L", "I;16B", "I"):
            a = np.array(im).astype(np.float32)
            if a.max() > 255:
                a = a / 257.0
            g = np.clip(a, 0, 255).astype(np.uint8)
            rgb = np.dstack([g, g, g])
            del a, g
        elif mode in ("RGBA", "LA", "PA") or (mode == "P" and "transparency" in im.info):
            rgba = im.convert("RGBA")
            alpha = np.array(rgba.getchannel("A"))
            rgb = np.array(rgba.convert("RGB"))
            del rgba
        elif mode == "RGB":
            rgb = np.array(im)
        else:
            rgb = np.array(im.convert("RGB"))
    return rgb, alpha, mode, icc


def _save_debug(rgb, mask, stats, name):
    colors = {"flood": (0, 200, 0), "outline": (0, 200, 200), "sides": (0, 120, 255),
              "sfx": (255, 160, 0), "kept": (255, 255, 0), "uncertain": (255, 0, 0)}
    dbg = rgb.copy()
    dbg[mask > 0] = (0.4 * dbg[mask > 0] + 0.6 * np.array([255, 0, 255])).astype(np.uint8)
    for (x0, y0, x1, y1), kind in stats["blocks"]:
        cv2.rectangle(dbg, (x0, y0), (x1, y1), colors.get(kind, (255, 255, 255)), 2)
    folder = BASE_DIR / "debug"
    folder.mkdir(exist_ok=True)
    Image.fromarray(dbg).save(folder / (Path(name).stem + "_debug.png"), compress_level=1)


def process_image(in_path, out_path, include_sfx, debug=False):
    """Clean one page. Output: lossless PNG, identical dimensions."""
    t0 = time.time()
    rgb, alpha, mode, icc = load_image(in_path)
    H, W = rgb.shape[:2]
    polys = detect_text(rgb)
    t_ocr = time.time() - t0
    mask, st = build_mask(rgb, polys, include_sfx)
    if debug or DEBUG_MASKS:
        _save_debug(rgb, mask, st, in_path)
    smooth_n = lama_calls = fallbacks = 0
    had_mask = bool(mask.any())
    if had_mask:
        smooth_n, lama_calls, fallbacks = inpaint_page(rgb, mask)
    assert rgb.shape[0] == H and rgb.shape[1] == W

    out = Image.fromarray(rgb)
    if alpha is not None:
        out.putalpha(Image.fromarray(alpha))
    elif mode == "L":
        out = out.convert("L")
    kwargs = {"compress_level": 3}
    if icc:
        kwargs["icc_profile"] = icc
    out.save(out_path, "PNG", **kwargs)

    info = {
        "bubbles": st["bubbles"], "sfx": st["sfx"], "sfx_poly": st["sfx_poly"], "no_text": not had_mask,
        "smooth": smooth_n, "lama": lama_calls, "fallback": fallbacks,
        "poly_flat": st["poly_flat"], "uncertain": len(st["uncertain"]),
        "uncertain_rects": st["uncertain"][:20],
        "ocr_s": round(t_ocr, 1), "total_s": round(time.time() - t0, 1),
    }
    del rgb, mask, out, polys, alpha
    gc.collect()
    return info


# ============================================================================
#  PART 2 - helpers (main process)
# ============================================================================


class UserError(Exception):
    """Error whose message is safe to show to the user."""


def natural_key(p):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", str(p))]


def short_reason(e):
    if isinstance(e, MemoryError):
        return "الذاكرة غير كافية"
    if isinstance(e, UnidentifiedImageError):
        return "الملف ليس صورة صالحة أو أنه تالف"
    if isinstance(e, ValueError):
        return str(e)[:150]
    return "%s: %s" % (type(e).__name__, str(e)[:150])


def make_bar(done, total, size=12):
    filled = int(size * done / total) if total else 0
    return "▰" * filled + "▱" * (size - filled)


def upload_limit_bytes(guild):
    env = os.getenv("UPLOAD_LIMIT_MB", "").strip()
    if env.isdigit() and int(env) > 0:
        return int(env) * 1024 * 1024
    if guild is not None:
        return int(guild.filesize_limit)
    return 10 * 1024 * 1024


def safe_archive_name(name):
    """Make a readable Windows/Discord-safe ZIP basename."""
    name = str(name or "cleaned").strip()
    name = re.sub(r'[\\/:*?"<>|]+', '_', name)
    name = re.sub(r"\s+", " ", name).strip(" ._")
    return (name or "cleaned")[:100]


def drive_folder_title(url):
    """Best-effort read of the public Google Drive folder title for the ZIP name."""
    from urllib.request import Request, urlopen
    from html import unescape

    req = Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urlopen(req, timeout=20) as response:
        page = response.read(1024 * 1024).decode("utf-8", "replace")
    match = re.search(r"<title[^>]*>(.*?)</title>", page, re.I | re.S)
    if not match:
        return ""
    title = unescape(re.sub(r"\s+", " ", match.group(1))).strip()
    title = re.sub(r"\s*-\s*Google Drive\s*$", "", title, flags=re.I).strip()
    return title


def pack_outputs(paths, dest_dir, base):
    """Put every successfully cleaned page into exactly ONE ZIP archive."""
    zp = dest_dir / (safe_archive_name(base) + ".zip")
    with zipfile.ZipFile(zp, "w", zipfile.ZIP_STORED) as z:
        for page in paths:
            z.write(page, arcname=page.name)
    return zp


def _call_with_supported_args(func, **kwargs):
    """Pass only parameters the installed gdown version really supports."""
    params = inspect.signature(func).parameters
    return func(**{k: v for k, v in kwargs.items() if k in params})


def _dir_bytes(folder):
    return sum(p.stat().st_size for p in folder.rglob("*") if p.is_file())


def _too_big_error():
    return UserError("حجم الملفات على Google Drive أكبر من الحد المسموح (%d ميغابايت). "
                     "قسّميها إلى مجلدات أصغر أو ارفعي MAX_DRIVE_MB في .env." % MAX_DRIVE_MB)


_GDOWN_SCRIPT = (
    "import sys, json, inspect, gdown\n"
    "a = json.loads(sys.argv[1])\n"
    "ok = inspect.signature(gdown.download).parameters\n"
    "r = gdown.download(**{k: v for k, v in a.items() if k in ok})\n"
    "sys.exit(0 if r else 1)\n")


def _gdown_capped(kw, in_dir, limit, timeout=900):
    """Run ONE gdown download in a child process and watch the folder size while it runs.
    The child is killed the moment the total passes `limit` (or after `timeout` seconds),
    so a single huge file can no longer overshoot MAX_DRIVE_MB. The child's stderr goes to
    a temp file (a pipe nobody reads could fill up and hang the child)."""
    with tempfile.TemporaryFile() as errf:
        proc = subprocess.Popen([sys.executable, "-c", _GDOWN_SCRIPT, json.dumps(kw)],
                                stdout=subprocess.DEVNULL, stderr=errf)
        t0 = time.monotonic()
        try:
            while proc.poll() is None:
                time.sleep(0.5)
                if _dir_bytes(in_dir) > limit:
                    proc.kill()
                    proc.wait()
                    raise _too_big_error()
                if time.monotonic() - t0 > timeout:
                    proc.kill()
                    proc.wait()
                    raise UserError("انتهت مهلة التنزيل من Google Drive.")
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
        errf.seek(0)
        err = errf.read().decode("utf-8", "replace")
    if proc.returncode != 0:
        raise RuntimeError(err[-300:] or "gdown failed")


def _drive_folder(gdown, url, in_dir, limit):
    """List the folder first, then download ONLY images one by one and stop as soon as
    the total size passes the limit. If this gdown build cannot list without downloading,
    stop with a clear message: a blind full-folder download could not be size-capped."""
    if "skip_download" not in inspect.signature(gdown.download_folder).parameters:
        raise UserError("نسخة gdown الحالية لا تدعم فحص المجلد قبل التنزيل. "
                        "شغّلي: pip install -U gdown ثم أعيدي تشغيل البوت.")
    entries = _call_with_supported_args(gdown.download_folder, url=url, output=str(in_dir),
                                        quiet=True, use_cookies=False, remaining_ok=True,
                                        skip_download=True) or []
    images = [e for e in entries if Path(str(e.path)).suffix.lower() in IMG_EXT]
    if not images:
        return
    if len(images) > MAX_IMAGES:
        raise UserError("عدد الصور في المجلد (%d) أكبر من الحد المسموح (%d)." % (len(images), MAX_IMAGES))
    total = 0
    for e in images:
        dest = Path(getattr(e, "local_path", None) or (in_dir / str(e.path)))
        dest.parent.mkdir(parents=True, exist_ok=True)
        try:
            _gdown_capped(dict(id=e.id, output=str(dest), quiet=True, use_cookies=False),
                          in_dir, limit)
        except UserError:
            raise
        except Exception as ex:
            log.warning("Drive file %s failed: %r", e.path, ex)
            continue
        if dest.is_file():
            total += dest.stat().st_size
            if total > limit:
                raise _too_big_error()


def download_drive(url, in_dir):
    """Download a PUBLIC Google Drive file or folder (blocking; runs in a thread).
    Total size is capped by MAX_DRIVE_MB."""
    import gdown
    limit = MAX_DRIVE_MB * 1024 * 1024
    try:
        if "/folders/" in url:
            _drive_folder(gdown, url, in_dir, limit)
        else:
            _gdown_capped(dict(url=url, output=str(in_dir) + os.sep, quiet=True, fuzzy=True),
                          in_dir, limit)
    except UserError:
        raise
    except Exception as e:
        log.warning("gdown failed: %r", e)
        text = str(e).lower()
        if any(s in text for s in ("permission", "denied", "public link", "cannot retrieve",
                                   "sign in", "403", "private", "access")):
            raise UserError("لا أملك صلاحية الوصول إلى الرابط. اجعليه عامًا "
                            "(Anyone with the link) ثم أعيدي المحاولة.") from e
        raise UserError("تعذّر التنزيل من Google Drive: %s" % str(e)[:120]) from e
    if _dir_bytes(in_dir) > limit:
        raise _too_big_error()
    files = sorted((p for p in in_dir.rglob("*") if p.is_file() and p.suffix.lower() in IMG_EXT),
                   key=lambda p: natural_key(p.relative_to(in_dir)))
    if not files:
        raise UserError("لم أجد أي صور مدعومة داخل الرابط (المجلد فارغ أو غير عام أو يحتوي ملفات غير مدعومة).")
    return files


async def _check_public_host(url):
    p = urlparse(url)
    if p.scheme not in ("http", "https") or not p.hostname:
        raise UserError("الرابط غير صالح.")
    try:
        infos = await asyncio.get_running_loop().getaddrinfo(p.hostname, None)
    except OSError:
        raise UserError("تعذّر الوصول إلى الرابط.")
    for info in infos:
        if not ipaddress.ip_address(info[4][0]).is_global:
            raise UserError("هذا الرابط غير مسموح به.")


async def download_direct(url, in_dir):
    timeout = aiohttp.ClientTimeout(total=300)
    limit = MAX_DOWNLOAD_MB * 1024 * 1024
    async with aiohttp.ClientSession(timeout=timeout, headers={"User-Agent": "Mozilla/5.0"}) as s:
        for _ in range(5):
            await _check_public_host(url)
            async with s.get(url, allow_redirects=False) as r:
                if r.status in (301, 302, 303, 307, 308) and r.headers.get("Location"):
                    url = urljoin(url, r.headers["Location"])
                    continue
                if r.status != 200:
                    raise UserError("فشل تنزيل الرابط (الرمز %d)." % r.status)
                ctype = r.headers.get("Content-Type", "").split(";")[0].strip().lower()
                if not ctype.startswith("image/"):
                    raise UserError("الرابط لا يشير إلى صورة مباشرة. استخدمي رابط Google Drive أو ارفعي الصورة.")
                stem = re.sub(r"[^\w\-.]", "_", Path(urlparse(url).path).stem or "image")[:60]
                dest = in_dir / (stem + (mimetypes.guess_extension(ctype) or ".png"))
                size = 0
                with open(dest, "wb") as f:
                    async for chunk in r.content.iter_chunked(1 << 16):
                        size += len(chunk)
                        if size > limit:
                            raise UserError("الملف أكبر من %d ميغابايت." % MAX_DOWNLOAD_MB)
                        f.write(chunk)
                return dest
    raise UserError("الرابط يحوّل كثيرًا (redirects).")


class Messenger:
    """Status + results are normal CHANNEL messages (bot token): they keep working after
    the 15-minute interaction webhook token expires."""

    def __init__(self, interaction):
        self.interaction = interaction
        self.channel = interaction.channel
        self.user = interaction.user
        self.status = None
        self.last_text = ""
        self.last_time = 0.0

    async def start(self, text):
        try:
            await self.interaction.edit_original_response(content="📨 استلمت طلبك، التقدم والنتائج في رسالة القناة.")
        except discord.HTTPException:
            pass
        try:
            self.status = await self.channel.send(text)
        except Exception:
            self.status = None
            await self.update(text, force=True)
        self.last_text, self.last_time = text, time.monotonic()

    async def update(self, text, force=False):
        now = time.monotonic()
        if text == self.last_text or (not force and now - self.last_time < 2.5):
            return
        self.last_text, self.last_time = text, now
        try:
            if self.status is not None:
                await self.status.edit(content=text)
            else:
                await self.interaction.edit_original_response(content=text)
        except discord.HTTPException as e:
            log.debug("status update failed: %s", e)

    async def final(self, text, new_message=False):
        """Last message of the job. Tries every route so the user always learns the outcome
        (and where results were saved): status edit -> interaction -> channel -> DM.
        new_message=True sends a fresh message first (an edit does not notify anyone)."""
        text = text if len(text) <= 1900 else text[:1890] + "…"
        self.last_text, self.last_time = text, time.monotonic()
        attempts = []
        if new_message:
            if self.channel is not None:
                attempts.append(lambda: self.channel.send(text))
            attempts.append(lambda: self.user.send(text))
        if self.status is not None:
            attempts.append(lambda: self.status.edit(content=text))
        attempts.append(lambda: self.interaction.edit_original_response(content=text))
        if not new_message:
            if self.channel is not None:
                attempts.append(lambda: self.channel.send(text))
            attempts.append(lambda: self.user.send(text))
        for fn in attempts:
            try:
                await fn()
                return True
            except Exception as e:
                log.debug("final message route failed: %r", e)
        log.error("Could not show the final message to the user: %s", text)
        return False

    async def send(self, content, paths):
        """channel -> interaction followup -> DM. A NEW discord.File per attempt."""
        mentions = discord.AllowedMentions(users=[self.user])
        targets = []
        if self.channel is not None:
            targets.append(lambda **kw: self.channel.send(allowed_mentions=mentions, **kw))
        targets.append(lambda **kw: self.interaction.followup.send(**kw))
        targets.append(lambda **kw: self.user.send(**kw))
        last_error = None
        for send_fn in targets:
            for attempt in range(SEND_RETRIES):
                files = [discord.File(p) for p in paths]
                try:
                    await send_fn(content=content, files=files)
                    return
                except discord.HTTPException as e:
                    last_error = e
                    if e.status == 413:
                        raise UserError("الملف أكبر من حد الرفع في هذا السيرفر.") from e
                    if e.status in (401, 403, 404):
                        break  # try the next target
                    await asyncio.sleep(2 * (attempt + 1))
                except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
                    last_error = e
                    await asyncio.sleep(2 * (attempt + 1))
                finally:
                    for f in files:
                        try:
                            f.close()
                        except Exception:
                            pass
        raise UserError("تعذّر إرسال النتائج: %s" % str(last_error)[:100])


# ============================================================================
#  PART 3 - the Discord bot
# ============================================================================


class CleanBot(discord.Client):
    def __init__(self):
        super().__init__(intents=discord.Intents.default())
        self.tree = app_commands.CommandTree(self)
        self.pool = None
        self.lock = asyncio.Semaphore(1)  # one job at a time (RAM safety)
        self.pending = 0                  # jobs waiting + running

    def make_pool(self):
        return ProcessPoolExecutor(max_workers=WORKERS, initializer=init_worker,
                                   initargs=(THREADS, OCR_LANG))

    def restart_pool(self, broken, kill=False):
        if self.pool is not broken:
            return
        log.warning("Restarting worker pool...")
        if kill:  # a hung worker cannot be cancelled: terminate its process
            for proc in list(getattr(broken, "_processes", {}).values()):
                try:
                    proc.terminate()
                except Exception:
                    pass
        try:
            broken.shutdown(wait=False, cancel_futures=True)
        except Exception:
            pass
        self.pool = self.make_pool()

    async def setup_hook(self):
        self.pool = self.make_pool()
        guild_id = os.getenv("GUILD_ID", "").strip()
        if guild_id.isdigit():
            guild = discord.Object(id=int(guild_id))
            self.tree.copy_global_to(guild=guild)
            await self.tree.sync(guild=guild)
        else:
            await self.tree.sync()
        asyncio.create_task(self.warmup())

    async def warmup(self):
        t0 = time.time()
        log.info("RAM %.1f GB (%.1f free) | CPU %d -> %d worker(s) x %d threads | low-memory: %s | LaMa: %s | bubble mode: %s",
                 RAM_GB, RAM_FREE_GB, CPU_COUNT, WORKERS, THREADS, LOW_MEM, USE_LAMA, BUBBLE_MODE)
        log.info("Limits: %d MP/page | %d MB Drive total | %d images | LaMa crop <= %d px",
                 MAX_PIXELS // 1_000_000, MAX_DRIVE_MB, MAX_IMAGES, LAMA_HARD_AREA)
        try:
            await asyncio.get_running_loop().run_in_executor(self.pool, ping)
            log.info("Models ready in %.1fs.", time.time() - t0)
        except Exception:
            log.exception("Model loading failed. Run:  python bot_fixed.py test image.jpg  to see the error.")

    async def on_ready(self):
        log.info("Logged in as %s", self.user)

    async def close(self):
        if self.pool:
            self.pool.shutdown(wait=False, cancel_futures=True)
        await super().close()

    # -------------------------------------------------------------- job steps
    async def acquire_inputs(self, attachment, link, in_dir):
        if attachment is not None:
            ext = Path(attachment.filename).suffix.lower()
            if ext not in IMG_EXT and not (attachment.content_type or "").startswith("image/"):
                raise UserError("المرفق ليس صورة.")
            dest = in_dir / re.sub(r"[^\w\-.]", "_", Path(attachment.filename).name)
            await attachment.save(dest)
            return [dest]
        link = link.strip()
        if (urlparse(link).hostname or "").lower() in DRIVE_HOSTS:
            return await asyncio.to_thread(download_drive, link, in_dir)
        return [await download_direct(link, in_dir)]

    async def process_all(self, files, sfx, out_dir, msg, failures, results):
        total = len(files)
        state = {"started": 0, "done": 0}
        sem = asyncio.Semaphore(WORKERS)
        loop = asyncio.get_running_loop()
        used = set()

        def out_name(src):
            name, n = src.stem + ".png", 2
            while name.lower() in used:
                name = "%s_%d.png" % (src.stem, n)
                n += 1
            used.add(name.lower())
            return out_dir / name

        async def one(idx, src):
            dst = out_name(src)
            async with sem:
                state["started"] += 1
                await msg.update("🧹 جاري تنظيف الصفحة %d من %d...\n%s" % (
                    min(state["started"], total), total, make_bar(state["done"], total)))
                for attempt in (1, 2):
                    pool = self.pool
                    try:
                        info = await asyncio.wait_for(
                            loop.run_in_executor(pool, process_image, str(src), str(dst), sfx),
                            timeout=PAGE_TIMEOUT)
                        log.info("%s: %s", src.name, {k: v for k, v in info.items() if k != "uncertain_rects"})
                        if info["uncertain"]:
                            log.warning("%s: low-confidence text left untouched at %s",
                                        src.name, info["uncertain_rects"])
                        results.append((idx, dst, info))
                        break
                    except asyncio.TimeoutError:
                        self.restart_pool(pool, kill=True)
                        failures.append((src.name, "انتهت المهلة (%d ثانية)" % PAGE_TIMEOUT))
                        break
                    except BrokenProcessPool:
                        self.restart_pool(pool)
                        if attempt == 2:
                            failures.append((src.name, "توقفت عملية المعالجة (غالبًا نفاد الذاكرة RAM)"))
                    except Exception as e:
                        # Include the remote worker traceback so the exact failing
                        # function is visible in CMD, not just the exception message.
                        log.exception("Failed processing %s", src.name)
                        failures.append((src.name, short_reason(e)))
                        break
                state["done"] += 1

        await asyncio.gather(*(one(i, f) for i, f in enumerate(files)))

    async def run_job(self, interaction, attachment, link, sfx):
        job_id = uuid.uuid4().hex[:8]
        workdir = Path(tempfile.mkdtemp(prefix="manhwa_%s_" % job_id))
        in_dir, out_dir, pack_dir = workdir / "in", workdir / "out", workdir / "pack"
        for d in (in_dir, out_dir, pack_dir):
            d.mkdir()
        msg = Messenger(interaction)
        saved_dir = None
        counted = False
        t0 = time.time()
        try:
            if self.pending >= MAX_QUEUE:
                raise UserError("الطابور ممتلئ (%d مهام). أعيدي المحاولة بعد انتهاء مهمة." % MAX_QUEUE)
            self.pending += 1
            counted = True
            await msg.start("⏳ في قائمة الانتظار..." if self.lock.locked() else "⏬ جاري تنزيل الصور...")
            async with self.lock:
                await msg.update("⏬ جاري تنزيل الصور...", force=True)
                archive_base = Path(attachment.filename).stem if attachment is not None else ""
                if attachment is None and link and "/folders/" in link:
                    try:
                        archive_base = await asyncio.to_thread(drive_folder_title, link)
                    except Exception as e:
                        log.warning("Could not read Drive folder title: %r", e)
                files = await self.acquire_inputs(attachment, link, in_dir)
                if not archive_base and attachment is None and link and "/folders/" in link:
                    # gdown may preserve the Drive folder as a local subfolder.
                    top_levels = {p.relative_to(in_dir).parts[0]
                                  for p in files if len(p.relative_to(in_dir).parts) > 1}
                    if len(top_levels) == 1:
                        archive_base = next(iter(top_levels))
                if not archive_base:
                    archive_base = files[0].stem if len(files) == 1 else "cleaned"
                archive_base = safe_archive_name(archive_base)
                if len(files) > MAX_IMAGES:
                    raise UserError("عدد الصور (%d) أكبر من الحد المسموح (%d)." % (len(files), MAX_IMAGES))
                total = len(files)
                await msg.update("🔍 جاري اكتشاف النصوص... (%d صورة)" % total, force=True)
                failures, results = [], []
                await self.process_all(files, sfx, out_dir, msg, failures, results)
                results.sort(key=lambda r: r[0])

            ok = len(results)
            lines = ["✅ اكتملت المعالجة: %d/%d صورة خلال %d ثانية" % (ok, total, int(time.time() - t0))]
            stat = "🫧 فقاعات منظّفة: %d" % sum(r[2]["bubbles"] for r in results)
            if sfx:
                stat += "  |  🔊 نصوص خارج الفقاعات/SFX: %d" % sum(r[2]["sfx"] for r in results)
                poly = sum(r[2]["sfx_poly"] for r in results)
                if poly:
                    stat += "\n   (منها %d بمسح كامل للمضلع لتعذّر فصل الحروف؛ راجعي الرسم حولها)" % poly
            lines.append(stat)
            no_text = sum(1 for r in results if r[2]["no_text"])
            if no_text:
                lines.append("ℹ️ لم يُعثر على نص قابل للتنظيف في %d صورة (أُعيدت كما هي)" % no_text)
            unsure = [(r[1].name, r[2]["uncertain"]) for r in results if r[2]["uncertain"]]
            if unsure:
                lines.append("🔎 نصوص تُركت دون مسّ لانخفاض الثقة (راجعيها يدويًا): %d" % sum(u[1] for u in unsure))
                for name, cnt in unsure[:5]:
                    lines.append("• %s (%d)" % (name, cnt))
            if total == 50 and attachment is None:
                lines.append("ℹ️ gdown يحمّل أول 50 ملفًا فقط من المجلد؛ إن كان لديك أكثر فقسّميه.")
            if failures:
                lines.append("⚠️ فشلت %d صورة:" % len(failures))
                for name, reason in failures[:15]:
                    lines.append("• %s — %s" % (name, reason))
                if len(failures) > 15:
                    lines.append("… و%d أخرى" % (len(failures) - 15))
            content = "\n".join(lines)
            content = content if len(content) <= 1850 else content[:1840] + "…"
            mention = interaction.user.mention

            if ok == 0:
                await msg.update("❌ فشلت كل الصور.", force=True)
                await msg.send("%s\n%s" % (mention, content), [])
                return

            await msg.update("📦 جاري تجهيز النتائج...", force=True)
            limit = upload_limit_bytes(interaction.guild)
            out_paths = [r[1] for r in results]
            archive_path = await asyncio.to_thread(pack_outputs, out_paths, pack_dir, archive_base)
            await msg.update("📤 جاري إرسال ملف ZIP واحد...", force=True)
            try:
                # Discord cannot accept a file larger than the server upload limit.
                # Keep the requested single archive intact instead of splitting it.
                if archive_path.stat().st_size > limit - 256 * 1024:
                    saved_dir = BASE_DIR / "saved_results" / job_id
                    saved_dir.mkdir(parents=True, exist_ok=True)
                    saved_archive = saved_dir / archive_path.name
                    await asyncio.to_thread(shutil.copy2, archive_path, saved_archive)
                    if len(content) > 1500:
                        content = content[:1490] + "…"
                    content += "\n📁 ملف ZIP واحد جاهز، لكنه أكبر من حد رفع Discord. حفظته على جهازك هنا:\n%s" % saved_archive
                    log.warning("ZIP exceeds Discord upload limit; saved in %s", saved_archive)
                    await msg.send("%s\n%s" % (mention, content), [])
                else:
                    await msg.send("%s\n%s" % (mention, content), [archive_path])
            except Exception as e:
                # Never lose finished work: keep the single ZIP locally if delivery fails.
                saved_dir = BASE_DIR / "saved_results" / job_id
                try:
                    saved_dir.mkdir(parents=True, exist_ok=True)
                    saved_archive = saved_dir / archive_path.name
                    if archive_path.exists():
                        await asyncio.to_thread(shutil.copy2, archive_path, saved_archive)
                    log.error("Delivery failed (%r); archive kept in %s", e, saved_archive)
                except Exception:
                    log.exception("Delivery failed AND saving ZIP locally failed")
                    saved_dir = None
                if isinstance(e, UserError):
                    raise
                raise UserError("تعذّر إرسال النتائج إلى Discord (%s)." % type(e).__name__) from e
            await msg.update("✅ اكتملت المعالجة.", force=True)
        except UserError as e:
            note = "\n📁 النتائج محفوظة في: %s" % saved_dir if saved_dir else ""
            if saved_dir:
                log.error("Results are saved in: %s", saved_dir)
            await msg.final("❌ %s%s" % (e, note), new_message=bool(saved_dir))
        except Exception:
            log.exception("Unexpected error in job %s", job_id)
            note = "\n📁 النتائج محفوظة في: %s" % saved_dir if saved_dir else ""
            await msg.final("❌ حدث خطأ غير متوقع. راجعي نافذة CMD.%s" % note, new_message=bool(saved_dir))
        finally:
            if counted:
                self.pending -= 1
            # only after everything was sent (or copied to saved_results)
            await asyncio.to_thread(shutil.rmtree, workdir, True)


def build_bot():
    bot = CleanBot()

    @bot.tree.command(name="clean", description="تنظيف صفحات مانهوا من النصوص بأعلى جودة")
    @app_commands.describe(
        image="صورة مرفقة لتنظيفها",
        link="رابط Google Drive عام (ملف أو مجلد) أو رابط صورة مباشر",
        sfx="تنظيف المؤثرات الصوتية والنصوص خارج الفقاعات أيضًا",
    )
    async def clean(interaction: discord.Interaction,
                    image: Optional[discord.Attachment] = None,
                    link: Optional[str] = None,
                    sfx: bool = False):
        # Acknowledge first so Discord's short interaction deadline is not
        # consumed by any later work (downloads, queueing, or image processing).
        await interaction.response.defer(thinking=True)
        if (image is None) == (not link):
            await interaction.edit_original_response(
                content="أرفقي صورة **أو** ضعي رابطًا (واحد فقط من الاثنين).")
            return
        await bot.run_job(interaction, image, link, sfx)

    return bot


# ============================================================================
#  PART 4 - entry point
# ============================================================================


def cli_test(path_str, include_sfx):
    src = Path(path_str)
    if not src.is_file():
        print("File not found:", src)
        return
    dst = src.with_name(src.stem + "_clean.png")
    print("Loading models (first run downloads them)...")
    init_worker(THREADS, OCR_LANG)
    info = process_image(str(src), str(dst), include_sfx, debug=True)
    print("Done:", {k: v for k, v in info.items() if k != "uncertain_rects"})
    if info["uncertain"]:
        print("Low-confidence boxes left untouched:", info["uncertain_rects"])
    print("Saved:", dst)
    print("Debug overlay (magenta = mask, green = bubble, yellow = kept, red = uncertain):",
          BASE_DIR / "debug" / (src.stem + "_debug.png"))


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if len(sys.argv) >= 3 and sys.argv[1].lower() == "test":
        cli_test(sys.argv[2], "--sfx" in sys.argv)
        return
    token = os.getenv("DISCORD_TOKEN", "").strip()
    if not token:
        print("ERROR: DISCORD_TOKEN not found. Put it in a .env file next to bot_fixed.py:")
        print("DISCORD_TOKEN=your_token_here")
        return
    log.info("discord.py %s | numpy %s | opencv %s", discord.__version__, np.__version__, cv2.__version__)
    build_bot().run(token, log_handler=None)


if __name__ == "__main__":
    multiprocessing.freeze_support()
    main()