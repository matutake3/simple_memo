import sys, os
import numpy as np
from PIL import Image, ImageDraw, ImageFont

SRC = sys.argv[1]   # folder with Codex output
DST = sys.argv[2]   # folder for fixed images
FONT = r'C:\Windows\Fonts\NotoSansJP-VF.ttf'


def font(size, weight):
    f = ImageFont.truetype(FONT, size)
    f.set_variation_by_axes([weight])
    return f


def lines_in(arr, box, thr=90):
    """Row groups that contain ink inside box -> [(top, bottom, left, right)] in image coords."""
    x0, y0, x1, y1 = box
    reg = arr[y0:y1, x0:x1].astype(int)
    bg = reg[:, :3].mean(axis=1, keepdims=True)          # per-row background from the left edge
    ink = np.abs(reg - bg).sum(axis=2) > thr
    rows = ink.any(axis=1)
    out, start = [], None
    for i, r in enumerate(list(rows) + [False]):
        if r and start is None:
            start = i
        elif not r and start is not None:
            if i - start > 6:
                cols = np.where(ink[start:i].any(axis=0))[0]
                out.append((y0 + start, y0 + i - 1, x0 + cols.min(), x0 + cols.max()))
            start = None
    return out


def ink_color(arr, ln):
    t, b, l, r = ln
    reg = arr[t:b + 1, l:r + 1].reshape(-1, 3).astype(int)
    dark = reg[reg.sum(axis=1) <= np.percentile(reg.sum(axis=1), 12)]
    return tuple(int(v) for v in np.median(dark, axis=0))


def ink_left(f, text):
    """Real distance from the drawing x to the first inked column (getbbox under-reports it)."""
    tmp = Image.new('L', (2400, 400), 0)
    ImageDraw.Draw(tmp).text((100, 250), text, font=f, fill=255, anchor='ls')
    cols = np.where((np.asarray(tmp) > 110).any(axis=0))[0]
    return int(cols.min()) - 100


def clear(im, box, pad=4):
    """Repaint box with the background, interpolating each row between its left and right edge."""
    arr = np.asarray(im).astype(float)
    x0, y0, x1, y1 = box
    x0 -= pad; x1 += pad; y0 -= pad; y1 += pad
    left = arr[y0:y1, x0 - 6:x0 - 1].mean(axis=1)
    right = arr[y0:y1, x1 + 1:x1 + 6].mean(axis=1)
    t = np.linspace(0, 1, x1 - x0)[None, :, None]
    arr[y0:y1, x0:x1] = left[:, None, :] * (1 - t) + right[:, None, :] * t
    return Image.fromarray(arr.round().astype('uint8'))


def replace(name, box, old_lines, new_lines, size, weight, right_limit):
    im = Image.open(os.path.join(SRC, name)).convert('RGB')
    arr = np.asarray(im)
    found = lines_in(arr, box)
    assert len(found) == len(old_lines), (name, found)
    f = font(size, weight)
    specs = []
    for ln, old, new in zip(found, old_lines, new_lines):
        t, b, l, r = ln
        ob = f.getbbox(old, anchor='ls')
        baseline = b - ob[3]
        x = l - ink_left(f, new)
        specs.append((x, baseline, ink_color(arr, ln), old, new, (r - l + 1), (ob[2] - ob[0])))
    for x, base, col, old, new, w_meas, w_font in specs:
        print(name, 'old width measured/font:', w_meas, w_font, 'color', col)
    x0 = min(s[2] for s in found); y0 = min(s[0] for s in found)
    x1 = max(s[3] for s in found); y1 = max(s[1] for s in found)
    im = clear(im, (x0, y0, x1, y1))
    d = ImageDraw.Draw(im)
    for x, base, col, old, new, _, _ in specs:
        nb = f.getbbox(new, anchor='ls')
        assert x + nb[2] <= right_limit, (name, new, x + nb[2])
        d.text((x, base), new, font=f, fill=col, anchor='ls')
    im.save(os.path.join(DST, name))
    return im


os.makedirs(DST, exist_ok=True)
for n in os.listdir(SRC):
    if n.endswith('.png'):
        Image.open(os.path.join(SRC, n)).save(os.path.join(DST, n))

HS, HW = int(sys.argv[3]), int(sys.argv[4])   # headline size / weight
SS, SW = int(sys.argv[5]), int(sys.argv[6])   # sub size / weight
FS = int(sys.argv[7])                          # feature graphic sub size

replace('01.png', (60, 400, 1060, 560),
        ['カードの色で見分けられる。', '開かなくても中身や進み具合が見える。'],
        ['カードの色で見分けられる。', '開かなくても内容と残りの数が見える。'], SS, SW, 1040)
replace('05.png', (60, 190, 1060, 380),
        ['家のことだけ', 'まとめて見返せる'],
        ['メモが増えても', 'すぐに見つけられる'], HS, HW, 1040)
SRC = DST  # feature graphic is edited once; keep reading from the copy
replace('feature_graphic_1024x500.png', (80, 335, 520, 395),
        ['色分けして中身をひと目で確認。'],
        ['必要な機能だけのシンプルなメモ帳。'], FS, SW, 520)
print('done')
