"""Build the multi-resolution Windows icon from the approved PhotoSync logo."""
from pathlib import Path
from PIL import Image

assets = Path(__file__).resolve().parents[1] / "assets"
with Image.open(assets / "photosync.png") as original:
    image = original.convert("RGBA")
    image = image.resize((256, 256), Image.Resampling.LANCZOS)
    sizes = [(n,n) for n in (16,20,24,32,40,48,64,128,256)]
    image.save(assets / "photosync.ico", format="ICO", sizes=sizes)
with Image.open(assets / "photosync.ico") as icon:
    assert set(sizes) == icon.ico.sizes(), "Incomplete Windows icon"
