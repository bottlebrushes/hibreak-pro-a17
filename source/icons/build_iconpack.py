"""Build local.bigme.bwicons (Smart Launcher/ADW/Nova).

Personal update: python3 icons/build_iconpack.py components.txt OUT
  One package/activity per line, original stock-backup/icons-launcher-theme and
  existing tools/iconpack.keystore under ~/hibreak-flash. apksigner prompts for
  the key password unless ICONPACK_KEY_PASSWORD is supplied via the environment.
ROM (no personal artwork, unsigned for Soong): python3 icons/build_iconpack.py --rom OUT
"""
import argparse
import os
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw

HOME = Path.home() / 'hibreak-flash'
PKG = 'local.bigme.bwicons'
SIZE = 256
SCALE = 0.72
# The tile of make_bw_icons.py's hand-made icons (14 px in from the edge, 128 px corners at 512 px), so both kinds
# have the same shape, with a slightly thicker outline.
INSET, RADIUS, STROKE = 14 / 512, 128 / 512, .04

# package (or package-prefix ending in '*') -> icon resource name in ICONS
MAP = {
    'com.google.android.gm': 'app_google_email',
    'com.google.android.apps.maps': 'app_google_maps',
    'com.google.android.keep': 'app_google_keep',
    'com.google.android.youtube': 'app_google_youtube',
    'com.google.android.apps.photos': 'app_google_photos',
    'com.android.vending': 'app_google_vending',
    'com.google.android.calendar': 'app_google_calendar',
    'com.android.calendar': 'app_google_calendar',
    'org.lineageos.etar': 'app_google_calendar',
    'com.google.android.apps.docs': 'app_google_drive_icon',
    'com.google.android.apps.messaging': 'app_google_messaging',
    'com.android.messaging': 'app_google_messaging',
    'com.google.android.apps.tachyon': 'app_google_meet',
    'com.google.android.apps.meetings': 'app_google_meet',
    'com.google.android.apps.youtube.music': 'app_google_music',
    'com.google.android.googlequicksearchbox': 'app_google_search',
    'com.android.settings': 'x_settings',
    'com.zhiliaoapp.musically': 'x_tiktok',
    'org.lineageos.twelve': 'app_music',
    'org.lineageos.audiofx': 'app_music',
    'com.google.android.apps.nbu.files': 'inner_app_mysdcard',
    'com.google.android.apps.recorder': 'app_soundrecord',
    'com.android.chrome': 'app_browser',
    'org.mozilla.firefox': 'app_browser',
    'com.brave.browser': 'app_browser',
    'org.lineageos.jelly': 'app_browser',
    'com.google.android.contacts': 'app_contacts',
    'com.android.contacts': 'app_contacts',
    'com.google.android.dialer': 'ic_app_dialer',
    'com.android.dialer': 'ic_app_dialer',
    'com.android.camera2': 'app_camera',
    'org.lineageos.aperture': 'app_camera',
    'com.google.android.GoogleCamera': 'app_camera',
    'com.mediatek.camera': 'app_camera',
    'com.google.android.deskclock': 'app_deskclock',
    'com.android.deskclock': 'app_deskclock',
    'com.google.android.calculator': 'app_calculator',
    'com.android.calculator2': 'app_calculator',
    'com.android.email': 'app_email',
    'com.microsoft.office.outlook': 'app_email',
    'com.google.android.apps.recorder': 'app_soundrecord',
    'com.android.soundrecorder': 'app_soundrecord',
    'org.lineageos.recorder': 'app_soundrecord',
    'com.socialnmobile.colordict': 'app_color_dict',
    'com.google.android.apps.translate': 'app_btranslate',
    'com.google.android.documentsui': 'inner_app_mysdcard',
    'com.android.documentsui': 'inner_app_mysdcard',
    'com.google.android.apps.nbu.files': 'inner_app_mysdcard',
    'com.google.android.apps.tasks': 'inner_app_tasklist',
    'com.microsoft.skydrive': 'app_onedrive_icon',
    'com.anthropic.claude': 'app_bigmegpt',
    'com.openai.chatgpt': 'app_bigmegpt',
    'com.google.android.apps.bard': 'app_bigmegpt',
    'com.flyersoft.moonreader': 'inner_app_read_book',
    'org.koreader.launcher': 'inner_app_read_book',
    'org.koreader.launcher.hibreak': 'inner_app_read_book',
    'com.amazon.kindle': 'inner_app_read_book',
    'app.mihon': 'inner_app_read_wendang',
    'com.google.android.apps.docs.editors.docs': 'inner_app_writing',
    'com.tencent.mm': 'ic_wechat_icon',
    'cn.wps.moffice_eng': 'ic_wps_icon',
    'org.fossify.musicplayer': 'app_music',
    'com.android.music': 'app_music',
    'org.lineageos.twelve': 'app_music',
    'com.spotify.music': 'app_music',
    'com.google.android.apps.photosgo': 'app_image_manage',
    'org.fossify.gallery': 'app_image_manage',
    'com.android.gallery3d': 'app_image_manage',
}


def squircle(inset, radius, stroke=0):
    # Supersample so the corners survive both a 36 dp list and a 52 dp dock.
    size = 4 * SIZE
    edge = round(inset * size)
    alpha = Image.new('L', (size, size))
    draw = ImageDraw.Draw(alpha)
    draw.rounded_rectangle((edge, edge, size - edge - 1, size - edge - 1),
                           radius=round(radius * size), fill=None if stroke else 255,
                           outline=255, width=max(1, round(stroke * size)))
    return alpha.resize((SIZE, SIZE), Image.Resampling.LANCZOS)


def layers():
    paper = Image.new('RGBA', (SIZE, SIZE), 'white')
    paper.putalpha(squircle(INSET, RADIUS))
    # ADW composites with DST_OUT: opaque pixels erase the *outside* of
    # the scaled app, not the outside of its larger paper background.
    mask = Image.new('RGBA', paper.size, 'black')
    mask.putalpha(ImageChops.invert(squircle((1 - SCALE) / 2, RADIUS * SCALE)))
    ink = Image.new('RGBA', paper.size, 'black')
    ink.putalpha(squircle(INSET, RADIUS, STROKE))
    return {'iconback': paper, 'iconmask': mask, 'iconupon': ink}


def stock(art, name):
    for suffix in ('png', 'webp'):
        path = art / name / f'icon.{suffix}'
        if path.is_file():
            with Image.open(path) as src:
                return src.convert('RGBA').resize((SIZE, SIZE), Image.Resampling.LANCZOS)
    return None


def resources(build, components, art):
    res = build / 'res'
    icons = res / 'drawable-nodpi'
    for folder in (icons, res / 'values', res / 'xml', build / 'assets'):
        folder.mkdir(parents=True, exist_ok=True)
    drawables = layers()
    items = []
    names = set()
    if components is not None:
        for line in sorted(set(components.read_text().splitlines())):
            match = re.fullmatch(r'([\w.]+)/([.\w$]+)', line.strip())
            if not match:
                continue
            package, activity = match.groups()
            name = MAP.get(package)
            if not name:
                continue
            if name not in drawables:
                icon = stock(art, name)
                if icon is None:
                    continue
                drawables[name] = icon
            if activity.startswith('.'):
                activity = package + activity
            names.add(name)
            items.append(f'  <item component="ComponentInfo{{{package}/{activity}}}" drawable="{name}" />')
    logo = stock(art, 'icon_bk_launcher') if art else None
    if logo is None:
        logo = Image.alpha_composite(drawables['iconback'], drawables['iconupon'])
        pen = ImageDraw.Draw(logo)
        for x in (65, 138):
            for y in (65, 138):
                pen.rounded_rectangle((x, y, x + 53, y + 53), 16, fill='black')
    drawables['icon_bk_launcher'] = logo
    for name, image in drawables.items():
        image.save(icons / f'{name}.png')
    appfilter = ('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
                 '  <iconback img1="iconback" />\n  <iconmask img1="iconmask" />\n'
                 f'  <iconupon img1="iconupon" />\n  <scale factor="{SCALE}" />\n'
                 + '\n'.join(items) + '\n</resources>\n')
    for folder in (res / 'xml', build / 'assets'):
        (folder / 'appfilter.xml').write_text(appfilter)
    names.add('icon_bk_launcher')
    (res / 'xml' / 'drawable.xml').write_text('<resources>\n  <category title="All" />\n'
        + '\n'.join(f'  <item drawable="{n}" />' for n in sorted(names)) + '\n</resources>\n')
    (res / 'values' / 'strings.xml').write_text('<resources><string name="app_name">Bigme B&amp;W Icons</string></resources>')
    actions = ['org.adw.launcher.THEMES', 'com.novalauncher.THEME', 'com.gau.go.launcherex.theme',
               'org.adw.launcher.icons.ACTION_PICK_ICON', 'com.fede.launcher.THEME_ICONPACK',
               'com.anddoes.launcher.THEME', 'com.teslacoilsw.launcher.THEME', 'com.dlto.atom.launcher.THEME']
    filters = '\n'.join(f'      <intent-filter><action android:name="{a}" /><category android:name="android.intent.category.DEFAULT" /></intent-filter>' for a in actions)
    (build / 'AndroidManifest.xml').write_text(f'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{PKG}" android:versionCode="7" android:versionName="1.6">
  <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35" />
  <application android:label="@string/app_name" android:icon="@drawable/icon_bk_launcher" android:allowBackup="false" android:theme="@android:style/Theme.Material.Light.NoActionBar">
    <activity android:name=".IconPackActivity" android:exported="true">
      <intent-filter><action android:name="android.intent.action.MAIN" /><category android:name="android.intent.category.LAUNCHER" /></intent-filter>
{filters}
    </activity>
  </application>
</manifest>
''')
    return len(items)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('components', type=Path, nargs='?')
    parser.add_argument('out', type=Path)
    parser.add_argument('--rom', action='store_true')
    parser.add_argument('--icons', type=Path, default=HOME / 'stock-backup' / 'icons-launcher-theme')
    parser.add_argument('--keystore', type=Path, default=HOME / 'tools' / 'iconpack.keystore')
    args = parser.parse_args()
    if args.rom == bool(args.components):
        parser.error('specify either components.txt or --rom')
    if args.rom:
        prebuilts = Path(os.environ.get('ANDROID_BUILD_TOP', '/data/android17')) / 'prebuilts'
        bt = prebuilts / 'sdk/tools/linux/bin'
        platform = prebuilts / 'sdk/35/public/android.jar'
        java = prebuilts / 'jdk/jdk21/linux-x86'
    else:
        if not args.icons.is_dir() or not args.keystore.is_file():
            parser.error('personal updates require the original icon directory and signing key')
        sdk = Path(os.environ.get('ANDROID_SDK', HOME / 'sdk'))
        bt = sdk / 'build-tools/35.0.0'
        platform = sdk / 'platforms/android-35/android.jar'
        java = Path(os.environ.get('JAVA_HOME', '/opt/homebrew/opt/openjdk@17'))
    env = dict(os.environ, JAVA_HOME=str(java), PATH=f"{java}/bin:{os.environ['PATH']}")

    def run(*cmd):
        subprocess.run(cmd, check=True, env=env)

    args.out.mkdir(parents=True, exist_ok=True)
    apk = args.out / 'bigme-bw-iconpack.apk'
    with tempfile.TemporaryDirectory(dir=args.out) as tmp:
        build = Path(tmp)
        count = resources(build, args.components, None if args.rom else args.icons)
        run(bt / 'aapt2', 'compile', '--dir', build / 'res', '-o', build / 'res.zip')
        unsigned = build / 'unsigned.apk'
        run(bt / 'aapt2', 'link', '-o', unsigned, '-I', platform, '--manifest', build / 'AndroidManifest.xml',
            '-A', build / 'assets', build / 'res.zip')
        run(java / 'bin/javac', '-source', '11', '-target', '11', '-Xlint:-options', '-cp', platform,
            '-d', build, Path(__file__).with_name('IconPackActivity.java'))
        d8 = ([java / 'bin/java', '-cp', bt.parent / 'lib/d8.jar', 'com.android.tools.r8.D8']
              if args.rom else [bt / 'd8'])
        run(*d8, '--min-api', '26', '--lib', platform, '--output', build,
            build / 'local/bigme/bwicons/IconPackActivity.class')
        with zipfile.ZipFile(unsigned, 'a') as archive:
            archive.writestr(zipfile.ZipInfo('classes.dex'), (build / 'classes.dex').read_bytes())
        aligned = build / 'aligned.apk'
        run(bt / 'zipalign', '-f', '4', unsigned, aligned)
        if args.rom:
            aligned.replace(apk)
        else:
            password = ['--ks-pass', 'env:ICONPACK_KEY_PASSWORD'] if 'ICONPACK_KEY_PASSWORD' in env else []
            run(bt / 'apksigner', 'sign', '--ks', args.keystore, '--ks-key-alias', 'iconpack',
                *password, '--out', apk, aligned)
            run(bt / 'apksigner', 'verify', '--print-certs', apk)
    print(f'built {apk}: {count} mapped components; all others use the squircle fallback')


if __name__ == '__main__':
    main()
