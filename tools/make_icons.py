"""Generates every RTSPmic icon from one piece of geometry, with no third-party libraries:

  * launcher PNGs      <res>/mipmap-*/ic_launcher.png   white glyph on a #80AB3F rounded square
  * notification icon  <res>/drawable/ic_notification.xml   glyph only (Android tints it; see MonitoringService)
  * favicon            printed as a data: URI to paste into the <link rel="icon"> of the web pages

The glyph is a microphone whose capsule is replaced by a wifi symbol (dot + three arcs): wifi symbol, cradle, stem, base.
Usage: python -I tools/make_icons.py app/src/main/res
"""
import math, os, struct, sys, zlib
from urllib.parse import quote

GREEN = (0x80, 0xAB, 0x3F)
WHITE = (255, 255, 255)

# ---- glyph geometry, in a unit tile (0..1), before scaling. Wifi proportions are measured from the reference symbol.
CX, CY0 = .5, .5                   # centre of the wifi arcs and of the cradle
STROKE = .05                       # arc / cradle line width
DOT_R = .0556
ARCS = ((.310, 45.1), (.218, 47.6), (.1254, 53.7))   # (radius, half-angle in degrees from straight up)
CRADLE_R = .225                    # half circle, opening upward
STEM = (.475, .72, .525, .83)      # x0, y0, x1, y1
BASE = (.37, .82, .63, .87)
BBOX_CY = .5175                    # vertical centre of the whole glyph (spans v = .165 .. .870)


def glyph(s):
    """Primitives scaled by s about the glyph's own centre, so the glyph is centred in the tile."""
    def t(u, v): return (.5 + (u - .5) * s, .5 + (v - BBOX_CY) * s)
    cx, cy = t(CX, CY0)
    prims = [('dot', cx, cy, DOT_R * s)]
    prims += [('arc', cx, cy, r * s, th, 'up') for r, th in ARCS]
    prims.append(('arc', cx, cy, CRADLE_R * s, 90.0, 'down'))
    for x0, y0, x1, y1 in (STEM, BASE):
        a = t(x0, y0); b = t(x1, y1)
        prims.append(('rect', a[0], a[1], b[0], b[1]))
    return prims, STROKE * s


def arc_ends(cx, cy, r, th, d):
    dy = -r * math.cos(math.radians(th)) if d == 'up' else r * math.cos(math.radians(th))
    dx = r * math.sin(math.radians(th))
    return (cx - dx, cy + dy), (cx + dx, cy + dy)


def covers(prims, w, x, y):
    for p in prims:
        if p[0] == 'dot':
            if math.hypot(x - p[1], y - p[2]) <= p[3]: return True
        elif p[0] == 'rect':
            if p[1] <= x <= p[3] and p[2] <= y <= p[4]: return True
        else:
            _, cx, cy, r, th, d = p
            dx, dy = x - cx, y - cy
            ang = math.degrees(math.atan2(dx, -dy if d == 'up' else dy))
            if abs(ang) <= th: dist = abs(math.hypot(dx, dy) - r)
            else: dist = min(math.hypot(x - e[0], y - e[1]) for e in arc_ends(cx, cy, r, th, d))
            if dist <= w / 2: return True
    return False


def launcher_png(path, size, scale=0.78, ss=3):
    prims, w = glyph(scale)
    r_corner = size * 0.22
    def inside_round(x, y):
        dx = max(r_corner - x, 0, x - (size - 1 - r_corner)); dy = max(r_corner - y, 0, y - (size - 1 - r_corner))
        return dx * dx + dy * dy <= r_corner * r_corner
    rows = []
    for y in range(size):
        row = bytearray([0])
        for x in range(size):
            if not inside_round(x, y):
                row += bytes((0, 0, 0, 0)); continue
            hits = sum(covers(prims, w, (x + (i + .5) / ss) / size, (y + (j + .5) / ss) / size) for i in range(ss) for j in range(ss))
            t = hits / (ss * ss)
            row += bytes([round(GREEN[k] + (WHITE[k] - GREEN[k]) * t) for k in range(3)] + [255])
        rows.append(bytes(row))
    def chunk(tag, d): c = struct.pack('>I', len(d)) + tag + d; return c + struct.pack('>I', zlib.crc32(tag + d) & 0xffffffff)
    data = b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 6, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(b''.join(rows), 9)) + chunk(b'IEND', b'')
    os.makedirs(os.path.dirname(path), exist_ok=True)
    open(path, 'wb').write(data)


def n(v): return ('%.3f' % v).rstrip('0').rstrip('.')


def path_data(prims, k, sep):
    """(stroked, filled) path data strings for the primitives in a viewport k units wide."""
    stroked, filled = [], []
    for p in prims:
        if p[0] == 'arc':
            _, cx, cy, r, th, d = p
            a, b = arc_ends(cx, cy, r, th, d)
            sweep = 1 if d == 'up' else 0
            stroked.append(sep.join(['M' + n(a[0] * k), n(a[1] * k)]) + 'A' + sep.join([n(r * k), n(r * k), '0', '0', str(sweep), n(b[0] * k), n(b[1] * k)]))
        elif p[0] == 'dot':
            _, cx, cy, r = p
            filled.append('M' + sep.join([n((cx - r) * k), n(cy * k)]) + 'a' + sep.join([n(r * k), n(r * k), '0', '1', '0', n(2 * r * k), '0']) + 'a' + sep.join([n(r * k), n(r * k), '0', '1', '0', n(-2 * r * k), '0']) + 'z')
        else:
            _, x0, y0, x1, y1 = p
            filled.append('M' + sep.join([n(x0 * k), n(y0 * k)]) + 'H' + n(x1 * k) + 'V' + n(y1 * k) + 'H' + n(x0 * k) + 'z')
    return stroked, filled


def notification_xml(path, scale=1.06):
    prims, w = glyph(scale)
    stroked, filled = path_data(prims, 24, ',')
    xml = ('<?xml version="1.0" encoding="utf-8"?>\n'
           '<!-- Generated by tools/make_icons.py. Glyph only: Android draws small icons as a mask and tints them with the\n'
           '     notification colour (#80AB3F, set in MonitoringService), so no background tile here. -->\n'
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
           '    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">\n'
           '    <path android:fillColor="#FFFFFFFF" android:pathData="%s" />\n'
           '    <path android:strokeColor="#FFFFFFFF" android:strokeWidth="%s" android:strokeLineCap="round" android:pathData="%s" />\n'
           '</vector>\n') % (' '.join(filled), n(w * 24), ' '.join(stroked))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    open(path, 'w', encoding='utf-8', newline='\n').write(xml)


def favicon_uri(scale=1.1):
    prims, w = glyph(scale)
    stroked, filled = path_data(prims, 64, ' ')
    svg = ("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'>"
           "<rect width='64' height='64' rx='14' fill='#80AB3F'/>"
           "<path fill='#fff' d='%s'/>"
           "<path fill='none' stroke='#fff' stroke-width='%s' stroke-linecap='round' d='%s'/></svg>") % (' '.join(filled), n(w * 64), ' '.join(stroked))
    return 'data:image/svg+xml,' + quote(svg, safe="/:='() ,.")


if __name__ == '__main__':
    res = sys.argv[1]
    for name, size in (('mdpi', 48), ('hdpi', 72), ('xhdpi', 96), ('xxhdpi', 144), ('xxxhdpi', 192)):
        launcher_png(os.path.join(res, 'mipmap-' + name, 'ic_launcher.png'), size)
    notification_xml(os.path.join(res, 'drawable', 'ic_notification.xml'))
    print('icons written')
    print('FAVICON ' + favicon_uri())
