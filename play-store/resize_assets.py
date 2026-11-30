from pathlib import Path

from PIL import Image

src = Path(
    r"C:\Users\AbdullahKimrigh\.cursor\projects\c-wamp64-www-open-escpos-print-service\assets"
)
dst = Path(r"C:\wamp64\www\open-escpos-print-service\play-store")
dst.mkdir(exist_ok=True)


def flatten(img: Image.Image, bg: tuple[int, int, int]) -> Image.Image:
    if img.mode in ("RGBA", "LA"):
        base = Image.new("RGB", img.size, bg)
        base.paste(img, mask=img.split()[-1])
        return base
    return img.convert("RGB")


icon = Image.open(src / "play-store-icon-512.png").convert("RGBA")
icon = icon.resize((512, 512), Image.Resampling.LANCZOS)
icon.save(dst / "app-icon-512.png", "PNG", optimize=True)

feat = flatten(Image.open(src / "play-store-feature-graphic.png"), (11, 31, 51))
width, height = feat.size
target_ratio = 1024 / 500
current_ratio = width / height
if current_ratio > target_ratio:
    new_w = int(height * target_ratio)
    left = (width - new_w) // 2
    feat = feat.crop((left, 0, left + new_w, height))
else:
    new_h = int(width / target_ratio)
    top = (height - new_h) // 2
    feat = feat.crop((0, top, width, top + new_h))
feat = feat.resize((1024, 500), Image.Resampling.LANCZOS)
feat.save(dst / "feature-graphic-1024x500.png", "PNG", optimize=True)

for i in range(1, 5):
    image = flatten(
        Image.open(src / f"play-store-screenshot-{i}.png"),
        (248, 249, 250),
    )
    image = image.resize((1080, 1920), Image.Resampling.LANCZOS)
    image.save(dst / f"phone-screenshot-{i}.png", "PNG", optimize=True)

print("written:")
for path in sorted(dst.glob("*.png")):
    with Image.open(path) as img:
        print(f"{path.name} {img.size} {img.mode}")
