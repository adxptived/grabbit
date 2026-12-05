"""Screenshot regression (A-11): сравнивает свежие снимки ScreenshotsTest с эталоном.

    python3 compare_screenshots.py <эталон> <новые> <папка-для-diff> [--threshold 0.5]

Снимок «изменился», если отличается больше [threshold] % пикселей (с допуском 8/255 на канал —
сглаживание шрифтов немного плавает между машинами). Для каждого изменённого снимка пишется
картинка «эталон | новый | разница». Новые снимки без эталона и пропавшие эталоны — тоже ошибка.
Обновить эталон осознанно: скопировать новые снимки в app/src/test/screenshots/ (см. CONTRIBUTING.md).
"""
import argparse
import os
import sys

from PIL import Image, ImageChops

ap = argparse.ArgumentParser()
ap.add_argument("golden")
ap.add_argument("actual")
ap.add_argument("diffs")
ap.add_argument("--threshold", type=float, default=0.5, help="допустимая доля изменённых пикселей, %%")
ap.add_argument("--tolerance", type=int, default=8, help="допуск на канал, 0..255")
a = ap.parse_args()

os.makedirs(a.diffs, exist_ok=True)
golden = {f for f in os.listdir(a.golden) if f.endswith(".png")}
actual = {f for f in os.listdir(a.actual) if f.endswith(".png")}
bad = 0
for name in sorted(golden - actual):
    print(f"::error::Снимок {name} пропал (эталон есть, нового снимка нет)")
    bad += 1
for name in sorted(actual - golden):
    print(f"::error::Новый снимок {name} без эталона — добавьте его в app/src/test/screenshots/")
    bad += 1
for name in sorted(golden & actual):
    g = Image.open(os.path.join(a.golden, name)).convert("RGB")
    n = Image.open(os.path.join(a.actual, name)).convert("RGB")
    if g.size != n.size:
        print(f"::error::{name}: размер {g.size} → {n.size}")
        bad += 1
        continue
    diff = ImageChops.difference(g, n)
    mask = diff.point(lambda v: 255 if v > a.tolerance else 0).convert("L")
    changed = sum(mask.histogram()[1:])
    pct = 100.0 * changed / (g.size[0] * g.size[1])
    if pct > a.threshold:
        bad += 1
        print(f"::error::{name}: изменилось {pct:.2f}% пикселей (порог {a.threshold}%)")
        w, h = g.size
        out = Image.new("RGB", (w * 3, h))
        out.paste(g, (0, 0))
        out.paste(n, (w, 0))
        red = Image.new("RGB", (w, h), (255, 0, 64))
        out.paste(Image.composite(red, Image.new("RGB", (w, h)), mask), (2 * w, 0))
        out.save(os.path.join(a.diffs, name))
    else:
        print(f"{name}: ok ({pct:.3f}%)")
if bad:
    print(f"::error::Скриншоты отличаются от эталона: {bad}. Diff-картинки — в артефакте screenshots-diff")
    sys.exit(1)
print("::notice::Все скриншоты совпадают с эталоном")
