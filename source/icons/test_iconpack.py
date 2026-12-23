"""Exercise the APK's actual ADW layers in DST_OUT / DST_OVER / SRC_OVER order."""
import io
from pathlib import Path
import sys
import tempfile
from xml.etree import ElementTree as ET
import zipfile

from PIL import Image, ImageChops, ImageDraw

import build_iconpack as pack


def inspect(apk, output):
    with zipfile.ZipFile(apk) as archive:
        xml = ET.fromstring(archive.read('assets/appfilter.xml'))
        def layer(tag):
            name = xml.find(tag).get('img1')
            file = next(p for p in archive.namelist() if p.endswith('/' + name + '.png'))
            return Image.open(io.BytesIO(archive.read(file))).convert('RGBA')
        back, mask, upon = map(layer, ('iconback', 'iconmask', 'iconupon'))
    size = back.width
    edge = round(size * float(xml.find('scale').get('factor')))
    inset = (size - edge) // 2
    center = size // 2
    proof = Image.new('RGB', (size * 2, size), 'white')
    for i, clear in enumerate((False, True)):
        art = Image.new('RGBA', (edge, edge), (0, 0, 0, 0 if clear else 255))
        ImageDraw.Draw(art).line((edge // 3, 2 * edge // 3, 2 * edge // 3, edge // 3),
                                 fill='black' if clear else 'white', width=14)
        top = Image.new('RGBA', back.size)
        top.paste(art, (inset, inset))
        top.putalpha(ImageChops.multiply(top.getchannel('A'), ImageChops.invert(mask.getchannel('A'))))
        tile = Image.alpha_composite(Image.alpha_composite(back, top), upon)
        assert tile.getpixel((0, 0))[3] == 0, 'square outer tile'
        assert tile.getpixel((inset + 4, inset + 4)) == (255, 255, 255, 255), 'bare square artwork corners'
        *ink, alpha = tile.getpixel((center, round((pack.INSET + pack.STROKE / 2) * size)))
        assert max(ink) < 8 and alpha == 255, 'missing ink outline'
        assert tile.getpixel((center, center))[0] == (0 if clear else 255), 'mask erased the app glyph'
        assert tile.getpixel((center, inset + 5))[0] == (255 if clear else 0), 'wrong artwork bounds'
        proof.paste(tile, (i * size, 0), tile)
    proof.save(output)
    print('PASS: full-bleed square and transparent artwork, clipped corners, intact center and ink frame')


def mapping():
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        source = base / pack.MAP['com.android.settings']
        source.mkdir()
        art = Image.new('RGBA', (256, 256), 'white')
        ImageDraw.Draw(art).rectangle((50, 50, 120, 120), fill='black')
        art.save(source / 'icon.png')
        components = base / 'components.txt'
        components.write_text('com.android.settings/.Settings\nexample.sketch/.Sketch\n')
        build = base / 'pack'
        pack.resources(build, components, base)
        xml = (build / 'assets/appfilter.xml').read_bytes()
        assert xml == (build / 'res/xml/appfilter.xml').read_bytes()
        assert [node.get('component') for node in ET.fromstring(xml).findall('item')] == [
            'ComponentInfo{com.android.settings/com.android.settings.Settings}']
        assert Image.open(build / 'res/drawable-nodpi' / (source.name + '.png')).tobytes() == art.tobytes()
    print('PASS: original mapped artwork preserved; unknown app uses fallback')


if __name__ == '__main__':
    mapping()
    inspect(*sys.argv[1:])
