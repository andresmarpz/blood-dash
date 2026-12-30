#!/usr/bin/env python3
"""
Generate `packages/graphite/phosphor.blood` from vendored Phosphor `raw/regular` SVGs
in `assets/icons/phosphor/*.svg`.

Converts SVG `<line>`, `<circle>`, `<rect>`, `<polyline>`, `<polygon>`, and `<path>`
(M/m/L/l/H/h/V/v/C/c/S/s/Q/q/T/t/A/a/Z/z) directly into Blood `ui.canvas.Ctx` calls
(`c.line`, `c.quad`, `c.arc`) with zero runtime SVG parsing and identical rendering on
macOS Metal and Mali-400 MP2 GLES2.
"""

from __future__ import annotations

import glob
import math
import os
import re
import xml.etree.ElementTree as ET
from typing import List, Tuple

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SVG_DIR = os.path.join(ROOT, "assets", "icons", "phosphor")
OUT_BLOOD = os.path.join(ROOT, "packages", "graphite", "phosphor.blood")

TAU = 2.0 * math.pi


def to_pascal(name: str) -> str:
    return "".join(part.capitalize() for part in name.split("-"))


def parse_transform(tf: str | None):
    """Build a 2D affine transform function (x, y) -> (x', y') from SVG transform."""
    if not tf:
        return lambda x, y: (x, y)
    # Compose left-to-right as a 2x3 matrix: [a, b, c, d, e, f] -> x'=ax+cy+e, y'=bx+dy+f
    m = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0]

    def mul(m1, m2):
        a1, b1, c1, d1, e1, f1 = m1
        a2, b2, c2, d2, e2, f2 = m2
        return [
            a1 * a2 + c1 * b2,
            b1 * a2 + d1 * b2,
            a1 * c2 + c1 * d2,
            b1 * c2 + d1 * d2,
            a1 * e2 + c1 * f2 + e1,
            b1 * e2 + d1 * f2 + f1,
        ]

    for kind, args_s in re.findall(r"([a-zA-Z]+)\s*\(([^)]*)\)", tf):
        nums = [float(n) for n in re.findall(r"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?", args_s)]
        if kind == "translate":
            tx = nums[0]
            ty = nums[1] if len(nums) > 1 else 0.0
            m = mul(m, [1.0, 0.0, 0.0, 1.0, tx, ty])
        elif kind == "rotate":
            ang = math.radians(nums[0])
            ca, sa = math.cos(ang), math.sin(ang)
            if len(nums) == 3:
                cx, cy = nums[1], nums[2]
                m = mul(m, [1.0, 0.0, 0.0, 1.0, cx, cy])
                m = mul(m, [ca, sa, -sa, ca, 0.0, 0.0])
                m = mul(m, [1.0, 0.0, 0.0, 1.0, -cx, -cy])
            else:
                m = mul(m, [ca, sa, -sa, ca, 0.0, 0.0])
        elif kind == "scale":
            sx = nums[0]
            sy = nums[1] if len(nums) > 1 else sx
            m = mul(m, [sx, 0.0, 0.0, sy, 0.0, 0.0])

    a, b, c, d, e, f = m
    return lambda x, y: (a * x + c * y + e, b * x + d * y + f)


def cubic_to_quads(p0, p1, p2, p3):
    """Split one cubic Bezier into 2 quadratic Beziers (midpoint subdivision)."""
    def mid(u, v):
        return ((u[0] + v[0]) * 0.5, (u[1] + v[1]) * 0.5)

    # Check if nearly linear
    dx, dy = p3[0] - p0[0], p3[1] - p0[1]
    l2 = dx * dx + dy * dy
    if l2 > 1e-6:
        inv_l = 1.0 / math.sqrt(l2)
        d1 = abs((p1[0] - p0[0]) * dy - (p1[1] - p0[1]) * dx) * inv_l
        d2 = abs((p2[0] - p0[0]) * dy - (p2[1] - p0[1]) * dx) * inv_l
        if d1 < 0.35 and d2 < 0.35:
            return [("line", p0, p3)]

    # De Casteljau split at t = 0.5
    p01 = mid(p0, p1)
    p12 = mid(p1, p2)
    p23 = mid(p2, p3)
    p012 = mid(p01, p12)
    p123 = mid(p12, p23)
    pm = mid(p012, p123)

    # Optimal quadratic control point for each half: Q = (3*(P1+P2) - (P0+P3)) / 4
    def half_quad(a, b, c, d):
        qx = (3.0 * (b[0] + c[0]) - (a[0] + d[0])) * 0.25
        qy = (3.0 * (b[1] + c[1]) - (a[1] + d[1])) * 0.25
        return ("quad", a, (qx, qy), d)

    return [half_quad(p0, p01, p012, pm), half_quad(pm, p123, p23, p3)]


def svg_arc_to_ops(x1, y1, rx, ry, phi_deg, large_arc, sweep, x2, y2):
    """Convert SVG elliptical arc to exact `arc` (if circular) or `quad` segments."""
    if abs(x1 - x2) < 1e-5 and abs(y1 - y2) < 1e-5:
        return []
    rx, ry = abs(rx), abs(ry)
    if rx < 1e-5 or ry < 1e-5:
        return [("line", (x1, y1), (x2, y2))]

    phi = math.radians(phi_deg % 360.0)
    cp, sp = math.cos(phi), math.sin(phi)
    dx2 = (x1 - x2) * 0.5
    dy2 = (y1 - y2) * 0.5
    x1p = cp * dx2 + sp * dy2
    y1p = -sp * dx2 + cp * dy2

    # Correct radii if too small
    lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
    if lam > 1.0:
        s = math.sqrt(lam)
        rx *= s
        ry *= s

    rx2, ry2 = rx * rx, ry * ry
    x1p2, y1p2 = x1p * x1p, y1p * y1p
    num = max(0.0, rx2 * ry2 - rx2 * y1p2 - ry2 * x1p2)
    den = rx2 * y1p2 + ry2 * x1p2
    coef = math.sqrt(num / den) if den > 1e-12 else 0.0
    if large_arc == sweep:
        coef = -coef
    cxp = coef * (rx * y1p / ry)
    cyp = coef * (-ry * x1p / rx)

    cx = cp * cxp - sp * cyp + (x1 + x2) * 0.5
    cy = sp * cxp + cp * cyp + (y1 + y2) * 0.5

    def vec_angle(ux, uy, vx, vy):
        dot = ux * vx + uy * vy
        mag = math.hypot(ux, uy) * math.hypot(vx, vy)
        c = max(-1.0, min(1.0, dot / mag)) if mag > 1e-12 else 1.0
        ang = math.acos(c)
        if ux * vy - uy * vx < 0:
            ang = -ang
        return ang

    ux, uy = (x1p - cxp) / rx, (y1p - cyp) / ry
    vx, vy = (-x1p - cxp) / rx, (-y1p - cyp) / ry
    theta1 = vec_angle(1.0, 0.0, ux, uy)
    dtheta = vec_angle(ux, uy, vx, vy)
    if not sweep and dtheta > 0:
        dtheta -= TAU
    elif sweep and dtheta < 0:
        dtheta += TAU

    # Circular arc -> emit native `c.arc(center, r, a0, a1, st)` (always positive sweep!)
    if abs(rx - ry) < 0.05:
        a0 = theta1 + phi
        a1 = a0 + dtheta
        if a1 < a0:
            a0, a1 = a1, a0
        return [("arc", (cx, cy), rx, a0, a1)]

    # Elliptical arc -> split into <= 60 deg quadratic segments
    segs = max(1, int(math.ceil(abs(dtheta) / (math.pi / 3.0))))
    step = dtheta / segs
    ops = []
    for k in range(segs):
        t0 = theta1 + k * step
        t1 = t0 + step
        tm = (t0 + t1) * 0.5
        def ept(t):
            ex, ey = rx * math.cos(t), ry * math.sin(t)
            return (cp * ex - sp * ey + cx, sp * ex + cp * ey + cy)
        p0 = ept(t0)
        p2 = ept(t1)
        # Tangent intersection for exact quadratic fit on ellipse
        pm = ept(tm)
        # Control point such that quad(0.5) = pm: Q = 2*pm - 0.5*(p0+p2)
        q = (2.0 * pm[0] - 0.5 * (p0[0] + p2[0]), 2.0 * pm[1] - 0.5 * (p0[1] + p2[1]))
        ops.append(("quad", p0, q, p2))
    return ops


TOKEN_RE = re.compile(r"[A-Za-z]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")


def parse_path_d(d: str):
    """Parse an SVG path `d` string into primitive draw ops."""
    tokens = TOKEN_RE.findall(d)
    idx = 0
    n = len(tokens)
    ops = []

    cx, cy = 0.0, 0.0
    sx, sy = 0.0, 0.0
    last_ctrl = None
    last_cmd = ""

    def next_f():
        nonlocal idx
        v = float(tokens[idx])
        idx += 1
        return v

    def has_num():
        return idx < n and not tokens[idx].isalpha()

    cmd = ""
    while idx < n:
        if tokens[idx].isalpha():
            cmd = tokens[idx]
            idx += 1
        elif cmd == "M":
            cmd = "L"
        elif cmd == "m":
            cmd = "l"

        if cmd in ("M", "m"):
            x, y = next_f(), next_f()
            if cmd == "m":
                x += cx
                y += cy
            cx, cy = x, y
            sx, sy = x, y
            last_ctrl = None
            last_cmd = cmd
            while has_num():
                nx, ny = next_f(), next_f()
                if cmd == "m":
                    nx += cx
                    ny += cy
                ops.append(("line", (cx, cy), (nx, ny)))
                cx, cy = nx, ny
                last_cmd = "L"
        elif cmd in ("L", "l"):
            while has_num():
                nx, ny = next_f(), next_f()
                if cmd == "l":
                    nx += cx
                    ny += cy
                ops.append(("line", (cx, cy), (nx, ny)))
                cx, cy = nx, ny
            last_ctrl = None
            last_cmd = cmd
        elif cmd in ("H", "h"):
            while has_num():
                nx = next_f()
                if cmd == "h":
                    nx += cx
                ops.append(("line", (cx, cy), (nx, cy)))
                cx = nx
            last_ctrl = None
            last_cmd = cmd
        elif cmd in ("V", "v"):
            while has_num():
                ny = next_f()
                if cmd == "v":
                    ny += cy
                ops.append(("line", (cx, cy), (cx, ny)))
                cy = ny
            last_ctrl = None
            last_cmd = cmd
        elif cmd in ("C", "c"):
            while has_num():
                x1, y1 = next_f(), next_f()
                x2, y2 = next_f(), next_f()
                x3, y3 = next_f(), next_f()
                if cmd == "c":
                    x1 += cx; y1 += cy
                    x2 += cx; y2 += cy
                    x3 += cx; y3 += cy
                ops.extend(cubic_to_quads((cx, cy), (x1, y1), (x2, y2), (x3, y3)))
                last_ctrl = (x2, y2)
                cx, cy = x3, y3
            last_cmd = cmd
        elif cmd in ("S", "s"):
            while has_num():
                if last_cmd in ("C", "c", "S", "s") and last_ctrl is not None:
                    x1 = 2.0 * cx - last_ctrl[0]
                    y1 = 2.0 * cy - last_ctrl[1]
                else:
                    x1, y1 = cx, cy
                x2, y2 = next_f(), next_f()
                x3, y3 = next_f(), next_f()
                if cmd == "s":
                    x2 += cx; y2 += cy
                    x3 += cx; y3 += cy
                ops.extend(cubic_to_quads((cx, cy), (x1, y1), (x2, y2), (x3, y3)))
                last_ctrl = (x2, y2)
                cx, cy = x3, y3
            last_cmd = cmd
        elif cmd in ("Q", "q"):
            while has_num():
                x1, y1 = next_f(), next_f()
                x2, y2 = next_f(), next_f()
                if cmd == "q":
                    x1 += cx; y1 += cy
                    x2 += cx; y2 += cy
                ops.append(("quad", (cx, cy), (x1, y1), (x2, y2)))
                last_ctrl = (x1, y1)
                cx, cy = x2, y2
            last_cmd = cmd
        elif cmd in ("T", "t"):
            while has_num():
                if last_cmd in ("Q", "q", "T", "t") and last_ctrl is not None:
                    x1 = 2.0 * cx - last_ctrl[0]
                    y1 = 2.0 * cy - last_ctrl[1]
                else:
                    x1, y1 = cx, cy
                x2, y2 = next_f(), next_f()
                if cmd == "t":
                    x2 += cx; y2 += cy
                ops.append(("quad", (cx, cy), (x1, y1), (x2, y2)))
                last_ctrl = (x1, y1)
                cx, cy = x2, y2
            last_cmd = cmd
        elif cmd in ("A", "a"):
            while has_num():
                rx, ry = next_f(), next_f()
                rot = next_f()
                large = int(next_f()) != 0
                sweep = int(next_f()) != 0
                nx, ny = next_f(), next_f()
                if cmd == "a":
                    nx += cx
                    ny += cy
                ops.extend(svg_arc_to_ops(cx, cy, rx, ry, rot, large, sweep, nx, ny))
                cx, cy = nx, ny
            last_ctrl = None
            last_cmd = cmd
        elif cmd in ("Z", "z"):
            if math.hypot(cx - sx, cy - sy) > 1e-3:
                ops.append(("line", (cx, cy), (sx, sy)))
            cx, cy = sx, sy
            last_ctrl = None
            last_cmd = cmd
        else:
            raise ValueError(f"Unsupported SVG path cmd: {cmd}")
    return ops


def parse_svg_ops(svg_path: str):
    root = ET.parse(svg_path).getroot()
    ops = []
    for el in root.iter():
        tag = el.tag.split("}")[-1]
        if tag == "svg":
            continue
        if (
            tag == "rect"
            and el.attrib.get("width") == "256"
            and el.attrib.get("height") == "256"
            and el.attrib.get("fill") == "none"
            and "stroke" not in el.attrib
        ):
            continue

        tf = parse_transform(el.attrib.get("transform"))
        is_filled = el.attrib.get("fill") != "none" and "stroke" not in el.attrib

        if tag == "line":
            p0 = tf(float(el.attrib["x1"]), float(el.attrib["y1"]))
            p1 = tf(float(el.attrib["x2"]), float(el.attrib["y2"]))
            ops.append(("line", p0, p1))
        elif tag == "circle":
            cx, cy = tf(float(el.attrib["cx"]), float(el.attrib["cy"]))
            r = float(el.attrib["r"])
            if is_filled:
                ops.append(("dot", (cx, cy), r))
            else:
                ops.append(("arc", (cx, cy), r, 0.0, TAU))
        elif tag == "rect":
            x = float(el.attrib.get("x", "0"))
            y = float(el.attrib.get("y", "0"))
            w = float(el.attrib["width"])
            h = float(el.attrib["height"])
            rx = min(float(el.attrib.get("rx", "0")), w * 0.5, h * 0.5)
            # Build path in local coordinates, then apply transform to endpoints
            x0, y0 = x, y
            x1, y1 = x + w, y + h
            if rx < 0.5:
                pts = [tf(x0, y0), tf(x1, y0), tf(x1, y1), tf(x0, y1)]
                for i in range(4):
                    ops.append(("line", pts[i], pts[(i + 1) % 4]))
            else:
                # Transform the 4 corners; for axis-aligned or 180-deg rotate, compute new bbox
                c0 = tf(x0, y0)
                c1 = tf(x1, y1)
                bx0, bx1 = min(c0[0], c1[0]), max(c0[0], c1[0])
                by0, by1 = min(c0[1], c1[1]), max(c0[1], c1[1])
                ops.append(("line", (bx0 + rx, by0), (bx1 - rx, by0)))
                ops.append(("arc", (bx1 - rx, by0 + rx), rx, -math.pi * 0.5, 0.0))
                ops.append(("line", (bx1, by0 + rx), (bx1, by1 - rx)))
                ops.append(("arc", (bx1 - rx, by1 - rx), rx, 0.0, math.pi * 0.5))
                ops.append(("line", (bx1 - rx, by1), (bx0 + rx, by1)))
                ops.append(("arc", (bx0 + rx, by1 - rx), rx, math.pi * 0.5, math.pi))
                ops.append(("line", (bx0, by1 - rx), (bx0, by0 + rx)))
                ops.append(("arc", (bx0 + rx, by0 + rx), rx, math.pi, math.pi * 1.5))
        elif tag in ("polyline", "polygon"):
            nums = [float(v) for v in re.findall(r"[-+]?(?:\d+\.?\d*|\.\d+)", el.attrib["points"])]
            pts = [tf(nums[i], nums[i + 1]) for i in range(0, len(nums) - 1, 2)]
            for i in range(len(pts) - 1):
                ops.append(("line", pts[i], pts[i + 1]))
            if tag == "polygon" and len(pts) > 2:
                ops.append(("line", pts[-1], pts[0]))
        elif tag == "path":
            for op in parse_path_d(el.attrib["d"]):
                if op[0] == "line":
                    ops.append(("line", tf(*op[1]), tf(*op[2])))
                elif op[0] == "quad":
                    ops.append(("quad", tf(*op[1]), tf(*op[2]), tf(*op[3])))
                elif op[0] == "arc":
                    ops.append(("arc", tf(*op[1]), op[2], op[3], op[4]))
        else:
            raise ValueError(f"Unsupported SVG tag <{tag}> in {svg_path}")
    return ops


def fmt(v: float) -> str:
    s = f"{v:.2f}".rstrip("0").rstrip(".")
    if s == "-0" or s == "":
        return "0.0"
    if "." not in s:
        s += ".0"
    return s


def main():
    svg_files = sorted(glob.glob(os.path.join(SVG_DIR, "*.svg")))
    if not svg_files:
        raise SystemExit(f"No SVGs found in {SVG_DIR}")

    icons: List[Tuple[str, str, list]] = []
    for path in svg_files:
        slug = os.path.splitext(os.path.basename(path))[0]
        variant = to_pascal(slug)
        ops = parse_svg_ops(path)
        icons.append((slug, variant, ops))

    # Also synthesize MonitorOff from Phosphor `monitor` + Phosphor's canonical slash (48,40 -> 208,216)
    monitor_ops = dict((slug, ops) for slug, _, ops in icons)["monitor"]
    icons.append(("monitor-off", "MonitorOff", list(monitor_ops) + [("line", (48.0, 40.0), (208.0, 216.0))]))

    lines: List[str] = []
    lines.append("/// Phosphor Icons (`@phosphor-icons/core` MIT) ported to pure Blood `ui.canvas` vectors.")
    lines.append("/// AUTO-GENERATED by `scripts/gen-phosphor-icons.py` from `assets/icons/phosphor/*.svg`.")
    lines.append("/// Do not edit geometry by hand; re-run `python3 scripts/gen-phosphor-icons.py`.")
    lines.append("namespace graphite")
    lines.append("")
    lines.append("@derive(Copy, Eq, Hash, Show)")
    lines.append("pub enum PhosphorIcon {")
    for _, variant, _ in icons:
        lines.append(f"    {variant}")
    lines.append("}")
    lines.append("")
    lines.append("priv fn ph_pt(x: f32, y: f32, s: f32) -> ui.canvas.Pt {")
    lines.append("    ui.canvas.Pt.new(x * s, y * s)")
    lines.append("}")
    lines.append("")
    lines.append("priv fn ph_dot(mut c: ui.canvas.Ctx, x: f32, y: f32, r: f32, s: f32, color: ui.Color) {")
    lines.append("    let st = ui.canvas.StrokeStyle {")
    lines.append("        width: r * 2.0 * s")
    lines.append("        ink: color")
    lines.append("        caps: ui.CAP_ROUND")
    lines.append("    }")
    lines.append("    c.line(ph_pt(x - 0.05, y, s), ph_pt(x + 0.05, y, s), st)")
    lines.append("}")
    lines.append("")
    lines.append("/// Draws a Phosphor vector icon into an active `ui.canvas.Ctx` (256x256 viewBox).")
    lines.append("/// Uses 19.5/256 stroke weight (~1.83px at 24px) for crisp automotive touchscreen legibility.")
    lines.append("pub fn draw_phosphor_ctx(")
    lines.append("    mut c: ui.canvas.Ctx,")
    lines.append("    icon: PhosphorIcon,")
    lines.append("    size: f32,")
    lines.append("    color: ui.Color,")
    lines.append(") {")
    lines.append("    let s: f32 = size / 256.0")
    lines.append("    let st = ui.canvas.StrokeStyle {")
    lines.append("        width: std.num.max<f32>(1.4, 19.5 * s)")
    lines.append("        ink: color")
    lines.append("        caps: ui.CAP_ROUND")
    lines.append("    }")
    lines.append("    match icon {")

    max_ops = 0
    max_name = ""
    for slug, variant, ops in icons:
        if len(ops) > max_ops:
            max_ops = len(ops)
            max_name = slug
        lines.append(f"        .{variant} => {{")
        for op in ops:
            kind = op[0]
            if kind == "line":
                (x0, y0), (x1, y1) = op[1], op[2]
                lines.append(f"            c.line(ph_pt({fmt(x0)}, {fmt(y0)}, s), ph_pt({fmt(x1)}, {fmt(y1)}, s), st)")
            elif kind == "quad":
                (x0, y0), (qx, qy), (x1, y1) = op[1], op[2], op[3]
                lines.append(
                    f"            c.quad_bezier(ph_pt({fmt(x0)}, {fmt(y0)}, s), ph_pt({fmt(qx)}, {fmt(qy)}, s), ph_pt({fmt(x1)}, {fmt(y1)}, s), st)"
                )
            elif kind == "arc":
                (cx, cy), r, a0, a1 = op[1], op[2], op[3], op[4]
                lines.append(
                    f"            c.arc(ph_pt({fmt(cx)}, {fmt(cy)}, s), {fmt(r)} * s, {a0:.5f}, {a1:.5f}, st)"
                )
            elif kind == "dot":
                (cx, cy), r = op[1], op[2]
                lines.append(f"            ph_dot(mut c, {fmt(cx)}, {fmt(cy)}, {fmt(r)}, s, color)")
        lines.append("        }")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    lines.append("/// Renders a Phosphor icon widget in `v.canvas_static`.")
    lines.append("pub fn phosphor_icon<Msg>(")
    lines.append("    mut v: ui.View<Msg>,")
    lines.append("    key: str,")
    lines.append("    icon: PhosphorIcon,")
    lines.append("    size: f32,")
    lines.append("    color: ui.Color,")
    lines.append(") {")
    lines.append("    v.canvas_static(key, ui.Size.new(size, size)) { mut c =>")
    lines.append("        draw_phosphor_ctx(mut c, icon, size, color)")
    lines.append("    }")
    lines.append("}")
    lines.append("")

    with open(OUT_BLOOD, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))

    print(f"Generated {OUT_BLOOD}: {len(icons)} Phosphor icons (max {max_ops} ops in '{max_name}')")
    for slug, variant, ops in icons:
        if len(ops) > 20:
            print(f"  high-op icon: {slug} ({len(ops)} ops)")


if __name__ == "__main__":
    main()
