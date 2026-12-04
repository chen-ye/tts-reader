#!/usr/bin/env python3
"""
Parametric Adaptive + Monochrome App Icon Generator for TTS Reader
Direction B ("Quiet Vessels") — Deep Pine Teal + Ceramic White + Mint Play Wedge.

Generates Android adaptive icon XML resources under app/src/main/res/:
  - mipmap-anydpi/ic_launcher.xml
  - drawable/ic_launcher_background.xml
  - drawable/ic_launcher_foreground.xml
  - drawable/ic_launcher_monochrome.xml

Usage:
  python3 scripts/generate_icon.py          # Write generated XML files
  python3 scripts/generate_icon.py --check  # Verify checked-in XMLs match byte-for-byte
"""

from __future__ import annotations

import argparse
import difflib
import math
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable

REPO_ROOT = Path(__file__).resolve().parent.parent
RES_DIR = REPO_ROOT / "app" / "src" / "main" / "res"

CX = 54.0
CY = 54.0
SAFE_R = 33.0
MONO_SCALE = 0.88
MONO_SAFE_R = 29.5
MIN_FEATURE_REQ = 4.4
MIN_FG_GAP_REQ = 4.0
MIN_MONO_GAP_REQ = 3.6

PALETTE = {
    "teal_hi": "#137D6E",
    "teal_lo": "#095046",
    "mint": "#A2F2E2",
    "white": "#FFFFFF",
}

ADAPTIVE_ICON_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
"""


def fmt(v: float) -> str:
    s = f"{v:.2f}"
    if "." in s:
        s = s.rstrip("0").rstrip(".")
    return "0" if s == "-0" else s


@dataclass
class Shape:
    """Single closed vector subpath plus densely sampled boundary points."""

    d: str
    points: list[tuple[float, float]] = field(default_factory=list)


def sample_line_points(
    p1: tuple[float, float], p2: tuple[float, float], steps: int = 16
) -> list[tuple[float, float]]:
    return [
        (p1[0] + (p2[0] - p1[0]) * (i / steps), p1[1] + (p2[1] - p1[1]) * (i / steps))
        for i in range(steps + 1)
    ]


def sample_arc_points(
    cx: float,
    cy: float,
    r: float,
    a_start: float,
    a_end: float,
    steps: int = 28,
) -> list[tuple[float, float]]:
    return [
        (
            cx + r * math.cos(a_start + (a_end - a_start) * (i / steps)),
            cy + r * math.sin(a_start + (a_end - a_start) * (i / steps)),
        )
        for i in range(steps + 1)
    ]


def circle_shape(cx: float, cy: float, r: float) -> Shape:
    d = (
        f"M {fmt(cx - r)} {fmt(cy)} "
        f"A {fmt(r)} {fmt(r)} 0 1 0 {fmt(cx + r)} {fmt(cy)} "
        f"A {fmt(r)} {fmt(r)} 0 1 0 {fmt(cx - r)} {fmt(cy)} Z"
    )
    pts = sample_arc_points(cx, cy, r, 0.0, 2.0 * math.pi, 48)
    return Shape(d=d, points=pts)


def capsule_h_shape(x_left: float, x_right: float, cy: float, height: float) -> Shape:
    r = height / 2.0
    w = x_right - x_left
    if w <= height + 1e-6:
        return circle_shape((x_left + x_right) / 2.0, cy, r)
    xc1 = x_left + r
    xc2 = x_right - r
    y0 = cy - r
    y1 = cy + r
    d = (
        f"M {fmt(xc1)} {fmt(y0)} "
        f"L {fmt(xc2)} {fmt(y0)} "
        f"A {fmt(r)} {fmt(r)} 0 0 1 {fmt(xc2)} {fmt(y1)} "
        f"L {fmt(xc1)} {fmt(y1)} "
        f"A {fmt(r)} {fmt(r)} 0 0 1 {fmt(xc1)} {fmt(y0)} Z"
    )
    pts = (
        sample_line_points((xc1, y0), (xc2, y0), 16)
        + sample_arc_points(xc2, cy, r, -math.pi / 2, math.pi / 2, 20)
        + sample_line_points((xc2, y1), (xc1, y1), 16)
        + sample_arc_points(xc1, cy, r, math.pi / 2, 3 * math.pi / 2, 20)
    )
    return Shape(d=d, points=pts)


def rounded_polygon_shape(
    vertices: list[tuple[float, float]], radii: list[float] | float
) -> Shape:
    """Analytical circular-fillet polygon supporting both convex and concave corners."""
    n = len(vertices)
    if isinstance(radii, (int, float)):
        rad_list = [float(radii)] * n
    else:
        rad_list = [float(r) for r in radii]

    fillets = []
    for i in range(n):
        p_prev = vertices[(i - 1) % n]
        p_curr = vertices[i]
        p_next = vertices[(i + 1) % n]
        r = rad_list[i]

        v1x, v1y = p_prev[0] - p_curr[0], p_prev[1] - p_curr[1]
        v2x, v2y = p_next[0] - p_curr[0], p_next[1] - p_curr[1]
        l1 = math.hypot(v1x, v1y)
        l2 = math.hypot(v2x, v2y)
        u1x, u1y = v1x / l1, v1y / l1
        u2x, u2y = v2x / l2, v2y / l2

        dot = max(-1.0, min(1.0, u1x * u2x + u1y * u2y))
        theta = math.acos(dot)
        if r <= 1e-6 or abs(math.pi - theta) < 1e-4:
            fillets.append((p_curr, p_curr, 0.0, 0, None))
            continue

        dist = r / math.tan(theta / 2.0)
        dist = min(dist, l1 * 0.49, l2 * 0.49)
        r_eff = dist * math.tan(theta / 2.0)

        t1 = (p_curr[0] + u1x * dist, p_curr[1] + u1y * dist)
        t2 = (p_curr[0] + u2x * dist, p_curr[1] + u2y * dist)

        cross = (-u1x) * u2y - (-u1y) * u2x
        sweep = 1 if cross > 0 else 0

        bx, by = u1x + u2x, u1y + u2y
        bl = math.hypot(bx, by)
        c_dist = r_eff / math.sin(theta / 2.0)
        arc_cx = p_curr[0] + (bx / bl) * c_dist
        arc_cy = p_curr[1] + (by / bl) * c_dist
        fillets.append((t1, t2, r_eff, sweep, (arc_cx, arc_cy)))

    parts = [f"M {fmt(fillets[0][0][0])} {fmt(fillets[0][0][1])}"]
    pts: list[tuple[float, float]] = []

    for i in range(n):
        t1, t2, r_eff, sweep, center = fillets[i]
        if i > 0:
            prev_t2 = fillets[i - 1][1]
            parts.append(f"L {fmt(t1[0])} {fmt(t1[1])}")
            pts.extend(sample_line_points(prev_t2, t1, 12))
        if r_eff > 1e-6 and center is not None:
            parts.append(
                f"A {fmt(r_eff)} {fmt(r_eff)} 0 0 {sweep} {fmt(t2[0])} {fmt(t2[1])}"
            )
            acx, acy = center
            a1 = math.atan2(t1[1] - acy, t1[0] - acx)
            a2 = math.atan2(t2[1] - acy, t2[0] - acx)
            if sweep == 1:
                while a2 < a1:
                    a2 += 2.0 * math.pi
            else:
                while a2 > a1:
                    a2 -= 2.0 * math.pi
            pts.extend(sample_arc_points(acx, acy, r_eff, a1, a2, 18))
        else:
            pts.append(t1)

    pts.extend(sample_line_points(fillets[-1][1], fillets[0][0], 12))
    parts.append("Z")
    return Shape(d=" ".join(parts), points=pts)


def play_triangle_shape(
    x_left: float, cy: float, height: float, corner_r: float = 2.6, aspect: float = 0.88
) -> Shape:
    w = height * aspect
    verts = [
        (x_left, cy - height / 2.0),
        (x_left + w, cy),
        (x_left, cy + height / 2.0),
    ]
    return rounded_polygon_shape(verts, corner_r)


def max_radius(shapes: Iterable[Shape]) -> float:
    mr = 0.0
    for s in shapes:
        for x, y in s.points:
            r = math.hypot(x - CX, y - CY)
            if r > mr:
                mr = r
    return mr


def min_shape_distance(s1: Shape, s2: Shape) -> float:
    best = float("inf")
    for x1, y1 in s1.points:
        for x2, y2 in s2.points:
            d = math.hypot(x1 - x2, y1 - y2)
            if d < best:
                best = d
    return best


@dataclass
class PathElem:
    d: str
    fill: str
    fill_rule: str = "nonzero"


@dataclass
class BackgroundSpec:
    color_start: str
    color_end: str


def to_android_argb(hex_color: str) -> str:
    c = hex_color.lstrip("#").upper()
    return f"#FF{c}" if len(c) == 6 else f"#{c}"


def render_android_bg_xml(bg: BackgroundSpec) -> str:
    c0 = to_android_argb(bg.color_start)
    c1 = to_android_argb(bg.color_end)
    grad = (
        '            <gradient\n'
        '                android:type="radial"\n'
        '                android:centerX="54.0"\n'
        '                android:centerY="49.68"\n'
        '                android:gradientRadius="66.96"\n'
        f'                android:startColor="{c0}"\n'
        f'                android:endColor="{c1}" />'
    )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    xmlns:aapt="http://schemas.android.com/aapt"\n'
        '    android:width="108dp"\n'
        '    android:height="108dp"\n'
        '    android:viewportWidth="108"\n'
        '    android:viewportHeight="108">\n'
        '    <path android:pathData="M 0 0 L 108 0 L 108 108 L 0 108 Z">\n'
        '        <aapt:attr name="android:fillColor">\n'
        f"{grad}\n"
        '        </aapt:attr>\n'
        '    </path>\n'
        '</vector>\n'
    )


def render_android_paths_xml(paths: list[PathElem]) -> str:
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
        '    android:width="108dp"',
        '    android:height="108dp"',
        '    android:viewportWidth="108"',
        '    android:viewportHeight="108">',
    ]
    for p in paths:
        lines.append("    <path")
        lines.append(f'        android:fillColor="{to_android_argb(p.fill)}"')
        if p.fill_rule == "evenodd":
            lines.append('        android:fillType="evenOdd"')
        lines.append(f'        android:pathData="{p.d}" />')
    lines.append("</vector>")
    return "\n".join(lines) + "\n"


def build_quiet_vessels_layer(
    scale: float = 1.0,
) -> tuple[str, str, list[Shape], float, float, float]:
    def sx(x: float) -> float:
        return CX + (x - CX) * scale

    def sy(y: float) -> float:
        return CY + (y - CY) * scale

    px0, px1 = 31.8, 76.2
    py0, py1 = 30.0, 78.0
    notch_x = 57.8
    notch_y = 58.5
    sheet_verts = [
        (sx(px0), sy(py0)),
        (sx(px1), sy(py0)),
        (sx(px1), sy(notch_y)),
        (sx(notch_x), sy(notch_y)),
        (sx(notch_x), sy(py1)),
        (sx(px0), sy(py1)),
    ]
    sheet_radii = [r * scale for r in (9.2, 9.2, 4.6, 7.2, 4.6, 9.2)]
    sheet = rounded_polygon_shape(sheet_verts, sheet_radii)

    lh = 5.4
    lgap = 5.8
    lpitch = lh + lgap
    ly0 = 42.1
    ly1 = ly0 + lpitch
    ly2 = ly1 + lpitch
    r0 = capsule_h_shape(sx(39.0), sx(69.0), sy(ly0), lh * scale)
    r1 = capsule_h_shape(sx(39.0), sx(66.0), sy(ly1), lh * scale)
    r2 = capsule_h_shape(sx(39.0), sx(52.6), sy(ly2), lh * scale)
    sheet_compound_d = " ".join([sheet.d, r0.d, r1.d, r2.d])

    play_x_left = notch_x + 4.8
    play_h = 15.6
    play_cy = 70.2
    play = play_triangle_shape(
        sx(play_x_left),
        sy(play_cy),
        play_h * scale,
        corner_r=2.4 * scale,
        aspect=0.92,
    )

    shapes = [sheet, r0, r1, r2, play]
    mr = max_radius(shapes)
    min_feat = round(lh * scale, 2)
    gap = round(min_shape_distance(sheet, play), 2)
    return sheet_compound_d, play.d, shapes, mr, min_feat, gap


def build_quiet_vessels_outputs() -> tuple[dict[Path, str], dict[str, float]]:
    fg_sheet_d, fg_play_d, _, mr_fg, feat_fg, gap_fg = build_quiet_vessels_layer(
        scale=1.0
    )
    mono_sheet_d, mono_play_d, _, mr_mono, feat_mono, gap_mono = (
        build_quiet_vessels_layer(scale=MONO_SCALE)
    )

    if mr_fg > SAFE_R:
        raise ValueError(f"Foreground safe-zone violation: max_r={mr_fg:.2f} > {SAFE_R}")
    if feat_fg < MIN_FEATURE_REQ:
        raise ValueError(
            f"Foreground min-feature violation: stroke={feat_fg:.2f} < {MIN_FEATURE_REQ}"
        )
    if gap_fg < MIN_FG_GAP_REQ:
        raise ValueError(
            f"Foreground gap violation: gap={gap_fg:.2f} < {MIN_FG_GAP_REQ}"
        )
    if mr_mono > MONO_SAFE_R:
        raise ValueError(
            f"Monochrome themed safe-zone violation: max_r={mr_mono:.2f} > {MONO_SAFE_R}"
        )
    if feat_mono < MIN_FEATURE_REQ:
        raise ValueError(
            f"Monochrome min-feature violation: stroke={feat_mono:.2f} < {MIN_FEATURE_REQ}"
        )
    if gap_mono < MIN_MONO_GAP_REQ:
        raise ValueError(
            f"Monochrome gap violation: gap={gap_mono:.2f} < {MIN_MONO_GAP_REQ}"
        )

    bg = BackgroundSpec(PALETTE["teal_hi"], PALETTE["teal_lo"])
    fg = [
        PathElem(fg_sheet_d, PALETTE["white"], fill_rule="evenodd"),
        PathElem(fg_play_d, PALETTE["mint"]),
    ]
    mono = [
        PathElem(mono_sheet_d, "#000000", fill_rule="evenodd"),
        PathElem(mono_play_d, "#000000"),
    ]

    bg_xml = render_android_bg_xml(bg)
    fg_xml = render_android_paths_xml(fg)
    mono_xml = render_android_paths_xml(mono)
    for xml_text in (ADAPTIVE_ICON_XML, bg_xml, fg_xml, mono_xml):
        ET.fromstring(xml_text)

    outputs = {
        RES_DIR / "mipmap-anydpi" / "ic_launcher.xml": ADAPTIVE_ICON_XML,
        RES_DIR / "drawable" / "ic_launcher_background.xml": bg_xml,
        RES_DIR / "drawable" / "ic_launcher_foreground.xml": fg_xml,
        RES_DIR / "drawable" / "ic_launcher_monochrome.xml": mono_xml,
    }
    metrics = {
        "max_r_fg": mr_fg,
        "max_r_mono": mr_mono,
        "min_feat_fg": feat_fg,
        "min_gap_fg": gap_fg,
        "min_feat_mono": feat_mono,
        "min_gap_mono": gap_mono,
    }
    return outputs, metrics


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate or verify Direction B (Quiet Vessels) adaptive launcher icon XMLs."
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Verify checked-in icon XML files match generated output byte-for-byte.",
    )
    args = parser.parse_args(argv)

    outputs, metrics = build_quiet_vessels_outputs()

    if args.check:
        mismatches = False
        for path, expected in outputs.items():
            rel = path.relative_to(REPO_ROOT)
            if not path.is_file():
                print(f"MISSING: {rel}", file=sys.stderr)
                mismatches = True
                continue
            actual = path.read_text(encoding="utf-8")
            if actual != expected:
                mismatches = True
                print(f"OUT OF DATE: {rel}", file=sys.stderr)
                diff = difflib.unified_diff(
                    actual.splitlines(keepends=True),
                    expected.splitlines(keepends=True),
                    fromfile=f"a/{rel}",
                    tofile=f"b/{rel}",
                )
                sys.stderr.writelines(diff)
        if mismatches:
            print(
                "Icon XML mismatch detected. Run: python3 scripts/generate_icon.py",
                file=sys.stderr,
            )
            return 1
        print(
            f"OK: {len(outputs)} Direction B (Quiet Vessels) icon XMLs match byte-for-byte "
            f"(fg: max_r={metrics['max_r_fg']:.2f}/{SAFE_R:.1f}, "
            f"min_feat={metrics['min_feat_fg']:.2f}, min_gap={metrics['min_gap_fg']:.2f}; "
            f"mono@{MONO_SCALE:.2f}x: max_r={metrics['max_r_mono']:.2f}/{MONO_SAFE_R:.1f}, "
            f"min_feat={metrics['min_feat_mono']:.2f}, min_gap={metrics['min_gap_mono']:.2f})."
        )
        return 0

    for path, content in outputs.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        print(f"WROTE: {path.relative_to(REPO_ROOT)}")
    print(
        f"OK: Generated Direction B (Quiet Vessels) icons "
        f"(fg: max_r={metrics['max_r_fg']:.2f}/{SAFE_R:.1f}, "
        f"min_feat={metrics['min_feat_fg']:.2f}, min_gap={metrics['min_gap_fg']:.2f}; "
        f"mono@{MONO_SCALE:.2f}x: max_r={metrics['max_r_mono']:.2f}/{MONO_SAFE_R:.1f}, "
        f"min_feat={metrics['min_feat_mono']:.2f}, min_gap={metrics['min_gap_mono']:.2f})."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
