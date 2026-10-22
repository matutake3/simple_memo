# Simple Memo - adaptive launcher icon foreground generator.
#
# Pixel 系ランチャーはレガシー ic_launcher.png を縮小して白背景に載せるため、
# adaptive icon (mipmap-anydpi-v26) が必須。本スクリプトは branding/source.png
# (1061x1061 full-bleed パステルグラデ + 紙と鉛筆) から、108dp レイヤー用の
# ic_launcher_foreground.png を各密度で生成する。
#
# レイヤー仕様: 108dp キャンバスのうちマスク表示域は中央 ~72dp、セーフゾーンは
# 中央 66dp (= 61%)。source のモチーフ (紙 + 影) は下端が ~88% まで届くため、
# 等倍 full-bleed だと下が欠ける。CONTENT_SCALE で全体を縮小し、外周は
# グラデーションのエッジ延長 (np.pad mode='edge') で埋める。延長部分はマスク
# 表示域の外なので静止表示では見えず、パララックス時の余白埋めにのみ使われる。
#
# Usage:  python make_adaptive_icon.py
#
# Output:
#   - app/src/main/res/mipmap-{mdpi..xxxhdpi}/ic_launcher_foreground.png
#   - branding/preview_adaptive.png  (circle / squircle マスクの見え方確認用)
#   - stdout にモチーフ bbox と背景推奨色 (エッジ平均) を表示

from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "branding" / "source.png"
RES = ROOT / "app" / "src" / "main" / "res"
PREVIEW = ROOT / "branding" / "preview_adaptive.png"

# source を 108dp キャンバスの何割に縮小して置くか。
# 下げるほどモチーフが小さく安全になるが、アイコンの迫力が落ちる。
CONTENT_SCALE = 0.82

DENSITIES = {
    "mdpi": 108,
    "hdpi": 162,
    "xhdpi": 216,
    "xxhdpi": 324,
    "xxxhdpi": 432,
}

src = Image.open(SRC).convert("RGB")
W, H = src.size
arr = np.asarray(src, dtype=np.float32)

# --- 1) モチーフ bbox の測定 (紙 = 高輝度低彩度、鉛筆 = セージ) ---
mx = arr.max(axis=2)
mn = arr.min(axis=2)
sat = (mx - mn) / np.maximum(mx, 1.0)
r, g, b = arr[..., 0], arr[..., 1], arr[..., 2]
paper = (mx > 215) & (sat < 0.10)
sage = (sat > 0.12) & (g > r) & (g > b) & (mx < 215)
mask = paper | sage
ys, xs = mask.nonzero()
bx0, bx1 = xs.min() / W, xs.max() / W
by0, by1 = ys.min() / H, ys.max() / H
print(f"motif bbox: x {bx0:.1%}-{bx1:.1%}, y {by0:.1%}-{by1:.1%}")

# CONTENT_SCALE 適用後の位置 (キャンバス基準) とセーフゾーン判定
def scaled(p: float) -> float:
    return 0.5 + (p - 0.5) * CONTENT_SCALE

safe_lo, safe_hi = 21 / 108, 87 / 108
print(f"after scale {CONTENT_SCALE}: x {scaled(bx0):.1%}-{scaled(bx1):.1%}, "
      f"y {scaled(by0):.1%}-{scaled(by1):.1%}  (safe zone {safe_lo:.1%}-{safe_hi:.1%})")

# --- 2) 背景レイヤー推奨色 (エッジ 4% の平均) ---
edge = int(W * 0.04)
strip = np.concatenate([
    arr[:edge].reshape(-1, 3), arr[-edge:].reshape(-1, 3),
    arr[:, :edge].reshape(-1, 3), arr[:, -edge:].reshape(-1, 3),
])
bg = strip.mean(axis=0).round().astype(int)
print(f"background suggestion: #{bg[0]:02X}{bg[1]:02X}{bg[2]:02X}")

# --- 3) 前景 PNG 生成 ---
for name, size in DENSITIES.items():
    content = round(size * CONTENT_SCALE)
    if (size - content) % 2 != 0:
        content += 1
    pad = (size - content) // 2
    img = src.resize((content, content), Image.LANCZOS)
    a = np.asarray(img)
    a = np.pad(a, ((pad, pad), (pad, pad), (0, 0)), mode="edge")
    out_dir = RES / f"mipmap-{name}"
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / "ic_launcher_foreground.png"
    Image.fromarray(a).save(out)
    print(f"  {out.relative_to(ROOT)}  {size}x{size} (content {content})")

# --- 4) マスク見え方プレビュー (circle / 角丸 squircle 近似) ---
base = Image.open(RES / "mipmap-xxxhdpi" / "ic_launcher_foreground.png")
S = base.size[0]
visible = round(S * 72 / 108)  # マスク表示域
cell = 220
sheet = Image.new("RGB", (cell * 2, cell), (255, 255, 255))
for i, shape in enumerate(["circle", "squircle"]):
    m = Image.new("L", (S, S), 0)
    d = ImageDraw.Draw(m)
    o = (S - visible) // 2
    box = (o, o, o + visible, o + visible)
    if shape == "circle":
        d.ellipse(box, fill=255)
    else:
        d.rounded_rectangle(box, radius=int(visible * 0.27), fill=255)
    tile = Image.new("RGB", (S, S), (255, 255, 255))
    tile.paste(base, (0, 0), m)
    crop = tile.crop(box).resize((cell - 20, cell - 20), Image.LANCZOS)
    sheet.paste(crop, (cell * i + 10, 10))
sheet.save(PREVIEW)
print(f"preview: {PREVIEW.relative_to(ROOT)}")
