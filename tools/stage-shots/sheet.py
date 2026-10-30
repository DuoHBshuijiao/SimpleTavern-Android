# Usage: python sheet.py out.png width a.png b.png ...  (labels = file stems)
import sys, os
from PIL import Image, ImageDraw
out, w = sys.argv[1], int(sys.argv[2]); files = sys.argv[3:]
ims = [Image.open(f).convert('RGB') for f in files]
h = int(ims[0].height * w / ims[0].width)
sheet = Image.new('RGB', (w * len(ims), h + 24), (30, 30, 30))
d = ImageDraw.Draw(sheet)
for i, (im, f) in enumerate(zip(ims, files)):
    sheet.paste(im.resize((w, h), Image.LANCZOS), (i * w, 24))
    d.text((i * w + 6, 5), os.path.splitext(os.path.basename(f))[0], fill=(230, 230, 230))
sheet.save(out)
