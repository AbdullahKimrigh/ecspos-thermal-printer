from pathlib import Path

import imageio.v2 as imageio
import numpy as np
from PIL import Image

src = Path(
    r"C:\Users\AbdullahKimrigh\.cursor\projects\c-wamp64-www-open-escpos-print-service\assets"
)
dst = Path(r"C:\wamp64\www\open-escpos-print-service\play-store")
dst.mkdir(exist_ok=True)

frames = [
    ("fgs-demo-01-title.png", 4.0),
    ("fgs-demo-02-app.png", 7.0),
    ("fgs-demo-03-notification.png", 6.0),
    ("fgs-demo-04-share.png", 6.0),
    ("fgs-demo-05-background.png", 7.0),
    ("fgs-demo-06-output.png", 6.0),
    ("fgs-demo-07-end.png", 5.0),
]

size = (1920, 1080)
fps = 30
crossfade = 0.6


def load(name: str) -> Image.Image:
    img = Image.open(src / name).convert("RGB")
    img.thumbnail(size, Image.Resampling.LANCZOS)
    canvas = Image.new("RGB", size, (11, 31, 51))
    x = (size[0] - img.width) // 2
    y = (size[1] - img.height) // 2
    canvas.paste(img, (x, y))
    return canvas


loaded = [load(name) for name, _ in frames]
arrays = [np.asarray(img) for img in loaded]
durations = [d for _, d in frames]

out = dst / "fgs-connected-device-demo.mp4"
writer = imageio.get_writer(
    out,
    fps=fps,
    codec="libx264",
    quality=8,
    pixelformat="yuv420p",
    macro_block_size=None,
)

try:
    for i, arr in enumerate(arrays):
        hold = max(0.0, durations[i] - (crossfade if i < len(arrays) - 1 else 0.0))
        for _ in range(int(round(hold * fps))):
            writer.append_data(arr)
        if i < len(arrays) - 1:
            nxt = arrays[i + 1]
            n = int(round(crossfade * fps))
            for k in range(n):
                t = (k + 1) / (n + 1)
                blend = (arr.astype(np.float32) * (1 - t) + nxt.astype(np.float32) * t).astype(
                    np.uint8
                )
                writer.append_data(blend)
finally:
    writer.close()

print(out)
print(f"bytes={out.stat().st_size}")
