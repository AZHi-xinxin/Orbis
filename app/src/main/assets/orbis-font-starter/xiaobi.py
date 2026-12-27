#!/usr/bin/env python3
"""小笔 · 100 × 100 的笔画轨迹 → 手写 TrueType 字体，仅用 Python 3 标准库。"""

import argparse
import hashlib
import json
import math
import random
import struct
import unicodedata
from math import cos, pi, sin
from pathlib import Path


def read(raw):
    """按 | 分笔画，空格分控制点，末尾的 ! 收紧折角。"""
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError("请填写笔画轨迹")
    strokes = []
    for row in raw.split("|"):
        tokens = row.split()
        style = ""
        if tokens and tokens[0].isalpha():
            style = tokens.pop(0)
        if not tokens or set(style) - set("dflhb"):
            raise ValueError(f"请核对笔画「{row}」")
        ps = []
        for token in tokens:
            hard = token.endswith("!")
            k = token[:-1] if hard else token
            if "," in k:
                x, y = map(float, k.split(","))
            elif k.isdecimal() and len(k) == 4:
                x, y = int(k[:2]), int(k[2:])
            else:
                raise ValueError(f"坐标「{token}」应写作 0950 或 9,50")
            if not (0 <= x <= 100 and 0 <= y <= 100):
                raise ValueError(f"坐标「{token}」应在 0 到 100 之间")
            point = complex(x, y)
            if not ps or point != ps[-1][0]:
                ps.append((point, hard))
        if len(ps) == 1:
            ps.append((ps[0][0] + 1 + 1j, False))
        strokes.append((style, ps))
    return strokes


# 沿用「又及体」的运笔模型。按字设定随机种子，扩字后原有笔迹保持一致。
def sample(ps):
    curve=[ps[0][0]]
    for i,((a,ca),(b,cb)) in enumerate(zip(ps,ps[1:])):
        u=ps[i-1][0] if i else a
        v=ps[i+2][0] if i+2<len(ps) else b
        length=abs(b-a)
        h=(b-u)*length/(abs(a-u)+length or 1)*(.12 if ca else .92)
        k=(v-a)*length/(abs(v-b)+length or 1)*(.12 if cb else .92)
        steps=max(5,math.ceil(length/1.55))
        for j in range(1,steps+1):
            x=j/steps
            curve.append(a+(b-a)*x*x*(3-2*x)+x*(1-x)*(h*(1-x)-k*x))
    return curve

def simplify(poly,tol=.062):
    if len(poly)<3:return poly
    a=poly[0]; u=poly[-1]-a
    if abs(u)<.001:return poly
    u/=abs(u)
    mx,i=max((abs(((p-a)*u.conjugate()).imag),j) for j,p in enumerate(poly))
    if mx<tol or i==0 or i==len(poly)-1:return [a,poly[-1]]
    return simplify(poly[:i+1],tol)[:-1]+simplify(poly[i:],tol)

def pen(ps,style,base,rng):
    points=sample(ps); d=[0.]
    for a,b in zip(points,points[1:]):d.append(d[-1]+abs(b-a))
    length=d[-1]; end=points[-1]-points[-4]; z=points[-1]-points[0]
    dot=length<15 or 'd' in style
    axis=z.imag>25 and abs(z.real)<z.imag*.29
    flat=abs(z.imag)<abs(z.real)*.43 and length<abs(z)*1.23
    taper=('f' in style or end.real<-.12 and end.imag>.1 or (end.imag<-.3 and not flat) or axis and length>58) and 'b' not in style
    press=base*rng.uniform(.93,1.06)*(.81 if 'l' in style else 1.16 if 'h' in style else 1)
    amp=rng.uniform(-.50,.62)*min(1,length/42)
    u=z/(abs(z) or 1)
    points=[p+1j*u*amp*sin(pi*dist/length) for p,dist in zip(points,d)]
    left=[];right=[]
    for i,(pt,dist) in enumerate(zip(points,d)):
        direction=(points[min(i+1,len(d)-1)]-points[max(0,i-1)])
        tangent=direction/(abs(direction) or 1)
        v=dist/length
        nib=.81+.31*abs(tangent.imag+.25*tangent.real)
        flow=.93+.13*sin(2*pi*v-.38)+.055*sin(10*v+.62)
        if flat:flow=.9+.12*cos(2*pi*v)+.12*v
        flow*=.56+.44*min(1,dist/5)**.5
        if dot:flow=(.24+1.02*sin(v*1.98)) if length>5 else 1.18
        if taper:flow*=.055+.945*min(1,(length-dist)/min(length*.85,22))**.68
        elif not dot:flow*=.64+.36*min(1,(length-dist)/3)
        r=press*nib*flow/2
        left.append(pt+tangent*1j*r);right.append(pt-tangent*1j*r)
    def cap(center,p):
        return [center+(p-center)*complex(cos(k*pi/6),-sin(k*pi/6)) for k in range(1,6)]
    return simplify(left)+cap(points[-1],left[-1])+simplify(right)[::-1]+cap(points[0],right[0])

def draw(ch, raw, weight):
    strokes = read(raw)
    rng = random.Random(ord(ch) * 3)
    lean = rng.uniform(.058, .093)
    tilt = rng.uniform(.028, .06)
    shift = (rng.random() - .5) * 1.35
    base = weight * (1 if len(strokes) < 5 else .92 if len(strokes) < 9
                     else .84 if len(strokes) < 13 else .78)

    def transform(p):
        return complex((p.real - 50) * .936 + 50 + (51 - p.imag) * lean,
                       p.imag + shift - (p.real - 50) * tilt)

    outlines = []
    for style, points in strokes:
        ps = [(transform(p), corner) for p, corner in points]
        contour = []
        for z in pen(ps, style, base, rng):
            xy = (round(z.real * 10), round(862 - z.imag * 10))
            if not contour or xy != contour[-1]:
                contour.append(xy)
        if contour[-1] == contour[0]:
            contour.pop()
        area = sum(x*v - y*u for (x, y), (u, v) in zip(contour, contour[1:] + contour[:1]))
        if not area:
            raise ValueError("请加长笔画或加粗笔迹")
        if area > 0:
            contour.reverse()
        outlines.append(contour)
    return outlines


# TrueType 表按大端字节序编码。笔迹都是闭合折线，每个采样点都在轮廓上。
def pack(fmt, *values):
    return struct.pack(">" + fmt, *values)


def glyph(outlines):
    if not outlines:
        return b"", (0, 0, 0, 0), 0
    xs, ys, ends = [], [], []
    for contour in outlines:
        for x, y in contour:
            xs.append(x)
            ys.append(y)
        ends.append(len(xs) - 1)
    n = len(xs)
    if n > 65535 or len(ends) > 32767:
        raise ValueError("单字轮廓点数过多，请简化轨迹")
    bounds = min(xs), min(ys), max(xs), max(ys)
    header = pack("5h", len(ends), *bounds) + pack(f"{len(ends)}HH", *ends, 0)
    # 首点标记 OVERLAP_SIMPLE，让交叉笔画以非零绕数填充。
    flags = bytes([0x41 if len(ends) > 1 else 1]) + b"\x01" * (n - 1)

    def deltas(values):
        return pack(f"{n}h", *(b - a for a, b in zip([0] + values, values)))

    data = header + flags + deltas(xs) + deltas(ys)
    return data + bytes(len(data) % 2), bounds, n


def search_fields(count, step):
    power = count.bit_length() - 1
    span = step << power
    return span, power, count * step - span


def cmap(codes):
    # 字符按码点排序，连续区段只需记录一次起始字形号。
    groups = []
    for gid, code in enumerate(codes, 1):
        if groups and code == groups[-1][1] + 1:
            groups[-1][1] = code
        else:
            groups.append([code, code, gid])
    bmp = [(a, b, (g-a) & 0xFFFF) for a, b, g in groups if b < 0xFFFF]
    bmp.append((0xFFFF, 0xFFFF, 1))
    n = len(bmp)
    length = 16 + 8 * n
    records, data = [], bytearray()
    if length <= 65535:
        records.extend([(0, 3, 0), (3, 1, 0)])
        data += pack("7H", 4, length, 0, 2*n, *search_fields(n, 2))
        starts, ends, deltas = zip(*bmp)
        data += pack(f"{3*n+1}H", *ends, 0, *starts, *deltas) + bytes(2*n)
    if not records or codes[-1] > 0xFFFF:
        records.extend([(0, 4, len(data)), (3, 10, len(data))])
        data += pack("HHIII", 12, 0, 16 + 12*len(groups), 0, len(groups))
        for group in groups:
            data += pack("III", *group)
    start = 4 + 8 * len(records)
    header = pack("HH", 0, len(records))
    return header + b"".join(pack("HHI", p, e, start + off)
                             for p, e, off in sorted(records)) + data


def names(family, outlines):
    ps = "Xiaobi-" + hashlib.sha256(family.encode()).hexdigest()[:16] + "-Regular"
    uid = ps + "-" + hashlib.sha256(outlines).hexdigest()[:16]
    records, strings = bytearray(), bytearray()
    for lang, style in ((0x409, "Regular"), (0x804, "常规")):
        for i, text in enumerate((family, style, uid, family, "Version 1.000", ps), 1):
            raw = text.encode("utf-16-be")
            records += pack("6H", 3, 1, lang, i, len(raw), len(strings))
            strings += raw
    return pack("HHH", 0, len(records)//12, 6 + len(records)) + records + strings


def os2(codes, widths, top, bottom):
    han = any(0x3400 <= c <= 0x9FFF or 0x20000 <= c <= 0x3347F for c in codes)
    ranges = (1 << 16) | ((codes[-1] > 65535) << 25) | (han << 27)
    return (pack("Hh3H", 4, round(sum(widths)/len(widths)), 400, 5, 0)
            + pack("11h", 650, 600, 0, 75, 650, 600, 0, 350, 45, 280, 0)
            + bytes(10) + pack("4I", 1, ranges, 0, 0) + b"NONE"
            + pack("3H3h2H", 0x40, codes[0], min(codes[-1], 65535),
                   920, -230, 35, max(920, top), max(230, -bottom))
            + pack("2I2h3H", 0, 0, 500, 720, 0, 32, 1))


def checksum(data):
    return sum(v for v, in struct.iter_unpack(">I", data)) & 0xFFFFFFFF


def sfnt(tables):
    count = len(tables)
    directory = bytearray(pack("I4H", 65536, count, *search_fields(count, 16)))
    body = bytearray()
    for tag, raw in sorted(tables.items()):
        offset = 12 + count * 16 + len(body)
        if tag == "head":
            adjustment = offset + 8
        padded = raw + bytes(-len(raw) % 4)
        directory += pack("4sIII", tag.encode(), checksum(padded), offset, len(raw))
        body += padded
    result = directory + body
    struct.pack_into(">I", result, adjustment, (0xB1B0AFBA - checksum(result)) & 0xFFFFFFFF)
    return result


def build(source):
    if not isinstance(source, dict):
        raise ValueError("请提供带 name 和 glyphs 的 JSON 对象")
    family, letters = source.get("name"), source.get("glyphs")
    weight = source.get("weight", 4.55)
    if not isinstance(family, str) or not family.strip() or len(family) > 100 or not family.isprintable():
        raise ValueError("name 请填 1 到 100 个可打印字符")
    if type(weight) not in (int, float) or not 1 <= weight <= 15:
        raise ValueError("weight 请填 1 到 15 之间的数")
    if not isinstance(letters, dict) or not 1 <= len(letters) <= 65532:
        raise ValueError("glyphs 请填 1 到 65532 个字")
    for ch in letters:
        if len(ch) != 1 or ch.isspace() or unicodedata.category(ch) in ("Cc", "Cf", "Cs", "Cn"):
            raise ValueError(f"请用单个可见字符作为字名，收到 {ch!r}")

    codes = sorted([32, 0x3000] + [ord(ch) for ch in letters])
    widths, boxes, offsets = [], [], [0]
    glyf, hmtx = bytearray(), bytearray()
    max_points = max_contours = 0
    missing = [[(100, 0), (100, 700), (700, 700), (700, 0)],
               [(140, 40), (660, 40), (660, 660), (140, 660)]]
    for cp in [0] + codes:
        ch = chr(cp)
        try:
            contours = missing if cp == 0 else [] if ch.isspace() else draw(ch, letters[ch], weight)
            raw, bounds, n = glyph(contours)
        except ValueError as exc:
            raise ValueError(f"「{ch}」{exc}") from exc
        glyf += raw
        offsets.append(len(glyf))
        width = 800 if cp == 0 else 330 if cp == 32 else 1000
        hmtx += pack("Hh", width, bounds[0])
        widths.append(width)
        boxes.append(bounds)
        max_points = max(max_points, n)
        max_contours = max(max_contours, len(contours))

    count = len(widths)
    lefts, bottoms, rights, tops = zip(*boxes)
    left, bottom, right, top = min(lefts), min(bottoms), max(rights), max(tops)
    rsb = min(w - x for w, x in zip(widths, rights))
    stamp = 3881001600
    return sfnt({
        "head": pack("4I2H2Q4h2H3h", 65536, 65536, 0, 0x5F0F3CF5, 3, 1000,
                     stamp, stamp, left, bottom, right, top, 0, 8, 2, 1, 0),
        "maxp": pack("I14H", 65536, count, max_points, max_contours, 0, 0, 1, *([0]*8)),
        "hhea": pack("I3hH11hH", 65536, 920, -230, 35, 1000, left, rsb, right, 1, *([0]*7), count),
        "hmtx": hmtx,
        "loca": pack(f"{count+1}I", *offsets),
        "glyf": glyf,
        "name": names(family.strip(), glyf),
        "cmap": cmap(codes),
        "OS/2": os2(codes, widths, top, bottom),
        "post": pack("Iihh5I", 3 << 16, 0, -100, 50, 0, 0, 0, 0, 0),
    })


def unique_keys(items):
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError(f"重复的键「{key}」")
        result[key] = value
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="UTF-8 字稿 JSON")
    parser.add_argument("output", type=Path, nargs="?", default=Path("font.ttf"))
    args = parser.parse_args()
    try:
        if args.output.suffix.lower() != ".ttf" or args.source.resolve() == args.output.resolve():
            raise ValueError("请为成品指定独立的 .ttf 文件名")
        source = json.loads(args.source.read_text(encoding="utf-8-sig"), object_pairs_hook=unique_keys)
        raw = build(source)
        args.output.write_bytes(raw)
    except (OSError, ValueError) as exc:
        parser.error(str(exc))
    print(json.dumps(dict(name=source["name"].strip(), characters=len(source["glyphs"]),
                          path=str(args.output), bytes=len(raw)), ensure_ascii=False))


if __name__ == "__main__":
    main()
