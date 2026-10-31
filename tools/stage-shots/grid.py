"""Lay frames out in a grid with their numbers: python grid.py out.png columns cell_width frame.png..."""
import sys
from PIL import Image, ImageDraw

out, cols, cell = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
files = sys.argv[4:]
ims = [Image.open(f).convert('RGB') for f in files]
h = int(cell * ims[0].height / ims[0].width)
rows = (len(ims) + cols - 1) // cols
sheet = Image.new('RGB', (cols * cell, rows * h), 'black')
d = ImageDraw.Draw(sheet)
for i, (f, im) in enumerate(zip(files, ims)):
    x, y = i % cols * cell, i // cols * h
    sheet.paste(im.resize((cell, h)), (x, y))
    d.text((x + 4, y + 4), f.rsplit('_', 1)[-1].split('.')[0], fill='yellow')
sheet.save(out)
