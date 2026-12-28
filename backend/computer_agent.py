"""Skydive-style desktop perception, Set-of-Mark grounding, zoom verification, annotations, and OS input."""

from __future__ import annotations

import asyncio
import base64
import io
import os
import platform
import shutil
import subprocess
import time
import uuid
from dataclasses import dataclass, field
from typing import Any

from PIL import Image, ImageDraw, ImageFont

try:
    import mss
except Exception:
    mss = None

try:
    import pyautogui  # type: ignore
    pyautogui.FAILSAFE = True
except Exception:
    pyautogui = None

try:
    import pytesseract  # type: ignore
except Exception:
    pytesseract = None


@dataclass
class UIElement:
    element_id: int
    label: str
    x1: int
    y1: int
    x2: int
    y2: int
    source: str = "ocr"

    @property
    def cx(self) -> int:
        return (self.x1 + self.x2) // 2

    @property
    def cy(self) -> int:
        return (self.y1 + self.y2) // 2

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.element_id,
            "label": self.label,
            "bbox": [self.x1, self.y1, self.x2, self.y2],
            "center": [self.cx, self.cy],
            "source": self.source,
        }


@dataclass
class Annotation:
    id: str
    kind: str  # pointer | circle | note | arrow
    x: float   # normalized 0..1
    y: float   # normalized 0..1
    x2: float | None = None
    y2: float | None = None
    w: float = 0.08
    h: float = 0.08
    text: str = ""
    color: str = "#4B8DF8"
    created_at: float = field(default_factory=time.time)

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "kind": self.kind,
            "x": self.x,
            "y": self.y,
            "x2": self.x2,
            "y2": self.y2,
            "w": self.w,
            "h": self.h,
            "text": self.text,
            "color": self.color,
            "created_at": self.created_at,
        }


REGION_COORDS: dict[str, tuple[float, float]] = {
    "top left": (0.14, 0.14),
    "top right": (0.86, 0.14),
    "bottom left": (0.14, 0.86),
    "bottom right": (0.86, 0.86),
    "center": (0.5, 0.5),
    "middle": (0.5, 0.5),
    "left": (0.16, 0.5),
    "right": (0.84, 0.5),
    "top": (0.5, 0.14),
    "bottom": (0.5, 0.86),
}


def _img_to_b64(img: Image.Image, fmt: str = "PNG") -> str:
    buf = io.BytesIO()
    img.save(buf, format=fmt)
    return base64.b64encode(buf.getvalue()).decode("ascii")


def _load_font(size: int = 13) -> ImageFont.ImageFont | ImageFont.FreeTypeFont:
    candidates = [
        "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
        "/System/Library/Fonts/Helvetica.ttc",
        "C:\\Windows\\Fonts\\arialbd.ttf",
    ]
    for path in candidates:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, size)
            except Exception:
                pass
    return ImageFont.load_default()


def render_sandbox_preview(width: int = 1280, height: int = 720) -> tuple[Image.Image, list[UIElement]]:
    """Generate a realistic interactive reference frame when no physical OS display is attached."""
    img = Image.new("RGB", (width, height), (20, 23, 27))
    draw = ImageDraw.Draw(img)
    font = _load_font(15)
    font_sm = _load_font(13)
    font_lg = _load_font(22)

    # Top bar
    draw.rectangle([0, 0, width, 46], fill=(28, 32, 38))
    draw.text((20, 14), "SkyLocal Virtual Display  •  Headless Preview Mode", fill=(235, 240, 246), font=font)
    draw.text((width - 280, 15), "Set-of-Mark Grounding Ready", fill=(75, 141, 248), font=font_sm)

    # Sample supplier quote window (left)
    draw.rounded_rectangle([40, 82, 610, 650], radius=14, fill=(30, 34, 41), outline=(54, 61, 72), width=2)
    draw.text((68, 108), "Supplier Quotes — 8 Field Kits", fill=(242, 244, 247), font=font_lg)
    draw.text((68, 144), "Goal: Cheapest offer ≤ $400 shipped, ≤ 2 business days", fill=(160, 170, 184), font=font_sm)

    rows = [
        ("Oak", "8×$38 + $12 = $316", "3 days", "Too late", (224, 159, 62)),
        ("Juniper", "8×$43 + $90 = $434", "1 day", "Over budget", (224, 102, 102)),
        ("Cedar", "8×$45 + $27 = $387", "2 days", "Best match", (46, 160, 117)),
        ("Pine", "8×$48 + $40 = $424", "2 days", "Over budget", (224, 102, 102)),
    ]
    elements: list[UIElement] = []
    y = 198
    for idx, (sup, total, days, note, color) in enumerate(rows, start=1):
        draw.rounded_rectangle([68, y, 582, y + 72], radius=10, fill=(38, 43, 52), outline=(66, 74, 86), width=1)
        draw.text((88, y + 14), f"{sup}   •   {days}", fill=(240, 243, 247), font=font)
        draw.text((88, y + 40), total, fill=(175, 186, 200), font=font_sm)
        draw.text((460, y + 26), note, fill=color, font=font_sm)
        elements.append(UIElement(idx, f"Select {sup}", 68, y, 582, y + 72, "sandbox"))
        y += 90

    # Sample action form window (right)
    draw.rounded_rectangle([660, 82, 1240, 650], radius=14, fill=(30, 34, 41), outline=(54, 61, 72), width=2)
    draw.text((690, 108), "Decision Log Draft (PO-142)", fill=(242, 244, 247), font=font_lg)

    fields = [
        ("Selected Supplier", "Cedar", 180),
        ("Total Shipped Cost", "$387.00", 265),
        ("Reason", "Under $400 & arrives in 2 days", 350),
    ]
    for fidx, (lbl, val, fy) in enumerate(fields, start=5):
        draw.text((690, fy - 24), lbl, fill=(162, 174, 190), font=font_sm)
        draw.rounded_rectangle([690, fy, 1210, fy + 44], radius=8, fill=(22, 25, 30), outline=(66, 74, 86), width=1)
        draw.text((706, fy + 13), val, fill=(235, 240, 246), font=font_sm)
        elements.append(UIElement(fidx, lbl, 690, fy, 1210, fy + 44, "sandbox"))

    # Buttons
    draw.rounded_rectangle([690, 440, 910, 492], radius=10, fill=(75, 141, 248))
    draw.text((754, 456), "Save Draft", fill=(255, 255, 255), font=font)
    elements.append(UIElement(8, "Save Draft", 690, 440, 910, 492, "sandbox"))

    draw.rounded_rectangle([935, 440, 1210, 492], radius=10, fill=(44, 50, 60), outline=(78, 86, 98), width=1)
    draw.text((1002, 456), "Clear Form", fill=(225, 230, 238), font=font)
    elements.append(UIElement(9, "Clear Form", 935, 440, 1210, 492, "sandbox"))

    return img, elements


class ComputerAgent:
    """Controls desktop screen observation, Set-of-Mark overlays, zoom crops, and safe OS input."""

    def __init__(self) -> None:
        self.last_elements: list[UIElement] = []
        self.last_frame_size: tuple[int, int] = (1280, 720)
        self.annotations: list[Annotation] = []
        self.is_virtual_display = False
        self.last_capture_ts = 0.0

    def has_real_display(self) -> bool:
        if platform.system() in ("Windows", "Darwin"):
            return True
        return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))

    def capture_screen(self, with_som: bool = False) -> dict[str, Any]:
        """Capture real desktop via mss, or fallback to virtual preview canvas if headless."""
        img: Image.Image
        elements: list[UIElement] = []

        if self.has_real_display() and mss is not None:
            try:
                mss_cls = getattr(mss, "MSS", mss.mss)
                with mss_cls() as sct:
                    monitor = sct.monitors[1] if len(sct.monitors) > 1 else sct.monitors[0]
                    raw = sct.grab(monitor)
                    img = Image.frombytes("RGB", raw.size, raw.bgra, "raw", "BGRX")
                    self.is_virtual_display = False
            except Exception:
                img, elements = render_sandbox_preview()
                self.is_virtual_display = True
        else:
            img, elements = render_sandbox_preview()
            self.is_virtual_display = True

        self.last_frame_size = img.size
        self.last_capture_ts = time.time()

        if with_som:
            if not self.is_virtual_display:
                elements = self.detect_elements(img)
            self.last_elements = elements
            annotated = self.draw_som_overlay(img.copy(), elements)
        else:
            if self.is_virtual_display:
                self.last_elements = elements
            annotated = img

        return {
            "width": img.size[0],
            "height": img.size[1],
            "virtual_display": self.is_virtual_display,
            "image_b64": _img_to_b64(annotated),
            "elements": [e.to_dict() for e in (elements if with_som else self.last_elements)],
            "annotations": [a.to_dict() for a in self.annotations],
            "captured_at": self.last_capture_ts,
        }

    def active_window_title(self) -> str:
        """Return active window title on Windows or Linux X11 for password-manager blackout checks."""
        if platform.system() == "Windows":
            try:
                import ctypes
                user32 = ctypes.windll.user32  # type: ignore[attr-defined]
                hwnd = user32.GetForegroundWindow()
                length = user32.GetWindowTextLengthW(hwnd)
                buf = ctypes.create_unicode_buffer(length + 1)
                user32.GetWindowTextW(hwnd, buf, length + 1)
                return buf.value or ""
            except Exception:
                return ""
        if shutil.which("xdotool") and os.environ.get("DISPLAY"):
            try:
                return subprocess.check_output(
                    ["xdotool", "getactivewindow", "getwindowname"],
                    stderr=subprocess.DEVNULL,
                    text=True,
                    timeout=1.5,
                ).strip()
            except Exception:
                return ""
        return ""

    def detect_windows_uia_elements(self, max_elements: int = 40) -> list[UIElement]:
        """Extract exact clickable button/input bounds on Windows 11 via built-in UIAutomation (0 extra RAM / 0 LLM wait)."""
        if platform.system() != "Windows":
            return []
        ps_script = (
            "Add-Type -AssemblyName UIAutomationClient;"
            "$root=[System.Windows.Automation.AutomationElement]::FocusedElement;"
            "if(-not $root){exit 0};"
            "$win=$root;"
            "while($win -and $win.Current.ControlType.ProgrammaticName -ne 'ControlType.Window'){"
            "  $p=[System.Windows.Automation.TreeWalker]::ControlViewWalker.GetParent($win);"
            "  if(-not $p -or $p -eq [System.Windows.Automation.AutomationElement]::RootElement){break};"
            "  $win=$p;"
            "};"
            "$cond=[System.Windows.Automation.Condition]::TrueCondition;"
            "$items=$win.FindAll([System.Windows.Automation.TreeScope]::Descendants,$cond);"
            "$res=@();"
            f"foreach($e in $items){{if($res.Count -ge {max_elements}){{break}};$n=$e.Current.Name;$r=$e.Current.BoundingRectangle;"
            "if($n -and $r.Width -gt 12 -and $r.Height -gt 10 -and -not $e.Current.IsOffscreen){"
            "$ct=$e.Current.ControlType.ProgrammaticName -replace 'ControlType\\.','';"
            "if($ct -in 'Button','Edit','Hyperlink','MenuItem','TabItem','CheckBox','ComboBox'){"
            "$res += [PSCustomObject]@{n=$n.Substring(0,[Math]::Min(36,$n.Length));x1=[int]$r.Left;y1=[int]$r.Top;x2=[int]$r.Right;y2=[int]$r.Bottom;t=$ct}}}};"
            "$res | ConvertTo-Json -Compress"
        )
        try:
            import json
            out = subprocess.check_output(
                ["powershell", "-NoProfile", "-Command", ps_script],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=3.5,
            ).strip()
            if not out:
                return []
            rows = json.loads(out)
            if isinstance(rows, dict):
                rows = [rows]
            return [
                UIElement(i + 1, str(r["n"]), int(r["x1"]), int(r["y1"]), int(r["x2"]), int(r["y2"]), "uia")
                for i, r in enumerate(rows)
            ]
        except Exception:
            return []

    def detect_elements(self, img: Image.Image, max_elements: int = 40) -> list[UIElement]:
        """Extract clickable bounds: Windows UIAutomation first (exact), Tesseract OCR second, anchor grid fallback."""
        uia = self.detect_windows_uia_elements(max_elements=max_elements)
        if uia:
            return uia

        elements: list[UIElement] = []
        if pytesseract is not None and shutil.which("tesseract"):
            try:
                data = pytesseract.image_to_data(img, output_type=pytesseract.Output.DICT)
                eid = 1
                n = len(data.get("text", []))
                for i in range(n):
                    txt = (data["text"][i] or "").strip()
                    conf = int(float(data["conf"][i])) if str(data["conf"][i]).strip() not in ("", "-1") else 0
                    if len(txt) < 2 or conf < 55:
                        continue
                    x, y, w, h = data["left"][i], data["top"][i], data["width"][i], data["height"][i]
                    if w < 14 or h < 10:
                        continue
                    elements.append(UIElement(eid, txt[:32], x, y, x + w, y + h, "ocr"))
                    eid += 1
                    if eid > max_elements:
                        break
                if elements:
                    return elements
            except Exception:
                pass

        # Fallback: lightweight uniform anchor grid so numbered pointing still works with zero OCR libs
        w, h = img.size
        eid = 1
        for gy, row_lbl in [(0.16, "Top"), (0.50, "Mid"), (0.84, "Low")]:
            for gx, col_lbl in [(0.18, "Left"), (0.50, "Center"), (0.82, "Right")]:
                cx, cy = int(w * gx), int(h * gy)
                elements.append(UIElement(eid, f"{row_lbl}-{col_lbl}", cx - 44, cy - 22, cx + 44, cy + 22, "grid"))
                eid += 1
        return elements

    def draw_som_overlay(self, img: Image.Image, elements: list[UIElement]) -> Image.Image:
        """Stamp crisp Set-of-Mark numbered badges so small local VLMs hit 90%+ click accuracy."""
        draw = ImageDraw.Draw(img)
        font = _load_font(12)
        for el in elements:
            draw.rounded_rectangle([el.x1, el.y1, el.x2, el.y2], radius=4, outline=(75, 141, 248), width=2)
            badge_w = 22 if el.element_id < 10 else 28
            bx, by = max(0, el.x1), max(0, el.y1 - 18)
            draw.rounded_rectangle([bx, by, bx + badge_w, by + 18], radius=4, fill=(75, 141, 248))
            draw.text((bx + 6, by + 2), str(el.element_id), fill=(255, 255, 255), font=font)
        return img

    def make_zoom_crop(self, img_b64: str, x: int, y: int, box_radius: int = 90) -> str:
        """Produce a magnified crosshair crop around the target point for human/model verification."""
        raw = base64.b64decode(img_b64.split(",", 1)[1] if "," in img_b64 else img_b64)
        img = Image.open(io.BytesIO(raw)).convert("RGB")
        w, h = img.size
        left = max(0, x - box_radius)
        top = max(0, y - box_radius)
        right = min(w, x + box_radius)
        bottom = min(h, y + box_radius)
        crop = img.crop((left, top, right, bottom)).resize((260, 260), Image.Resampling.LANCZOS)
        draw = ImageDraw.Draw(crop)
        cx = int(((x - left) / max(1, right - left)) * 260)
        cy = int(((y - top) / max(1, bottom - top)) * 260)
        draw.ellipse([cx - 14, cy - 14, cx + 14, cy + 14], outline=(75, 141, 248), width=3)
        draw.line([cx - 22, cy, cx + 22, cy], fill=(255, 255, 255), width=2)
        draw.line([cx, cy - 22, cx, cy + 22], fill=(255, 255, 255), width=2)
        return _img_to_b64(crop)

    def add_annotation(
        self,
        kind: str,
        x: float | None = None,
        y: float | None = None,
        region: str | None = None,
        text: str = "",
        color: str = "#4B8DF8",
        x2: float | None = None,
        y2: float | None = None,
    ) -> dict[str, Any]:
        if region and region.lower() in REGION_COORDS:
            x, y = REGION_COORDS[region.lower()]
        ax = 0.5 if x is None else max(0.03, min(0.97, float(x)))
        ay = 0.14 if y is None else max(0.03, min(0.97, float(y)))
        ax2 = max(0.03, min(0.97, float(x2))) if x2 is not None else None
        ay2 = max(0.03, min(0.97, float(y2))) if y2 is not None else None
        ann = Annotation(
            id=f"ann_{uuid.uuid4().hex[:8]}",
            kind=kind,
            x=ax,
            y=ay,
            x2=ax2,
            y2=ay2,
            text=text,
            color=color,
        )
        self.annotations.append(ann)
        if len(self.annotations) > 12:
            self.annotations = self.annotations[-12:]
        return ann.to_dict()

    def clear_annotations(self) -> None:
        self.annotations.clear()

    def get_element(self, element_id: int) -> UIElement | None:
        for el in self.last_elements:
            if el.element_id == element_id:
                return el
        return None

    async def execute_input(self, action_type: str, args: dict[str, Any], speed: str = "balanced") -> tuple[bool, str]:
        """Execute real OS click/type/scroll/hotkey using pyautogui or xdotool."""
        delay = {"deliberate": 0.45, "balanced": 0.18, "fast": 0.05}.get(speed, 0.18)
        await asyncio.sleep(delay)

        if self.is_virtual_display or not self.has_real_display():
            return True, f"Simulated `{action_type}` on headless preview stage ({args}). Attach a PC display for real OS mouse/keyboard control."

        try:
            if action_type == "scroll":
                direction = args.get("direction", "down")
                amount = int(args.get("amount", 420))
                if pyautogui is not None:
                    pyautogui.scroll(-amount if direction == "down" else amount)
                elif shutil.which("xdotool"):
                    btn = "5" if direction == "down" else "4"
                    subprocess.run(["xdotool", "click", "--repeat", "5", btn], check=False, timeout=5)
                else:
                    return False, "Install `pyautogui` or `xdotool` for real scrolling."
                return True, f"Scrolled {direction}."

            if action_type == "click":
                x, y = int(args["x"]), int(args["y"])
                if pyautogui is not None:
                    pyautogui.moveTo(x, y, duration=delay)
                    pyautogui.click()
                elif shutil.which("xdotool"):
                    subprocess.run(["xdotool", "mousemove", str(x), str(y), "click", "1"], check=False, timeout=5)
                else:
                    return False, "Install `pyautogui` or `xdotool` for real clicking."
                return True, f"Clicked ({x}, {y})."

            if action_type == "type":
                text = str(args.get("text", ""))
                if pyautogui is not None:
                    pyautogui.write(text, interval=0.015 if speed == "fast" else 0.03)
                elif shutil.which("xdotool"):
                    subprocess.run(["xdotool", "type", "--clearmodifiers", text], check=False, timeout=10)
                else:
                    return False, "Install `pyautogui` or `xdotool` for real typing."
                return True, f"Typed {len(text)} characters."

            if action_type == "hotkey":
                keys = args.get("keys", [])
                if isinstance(keys, str):
                    keys = [k.strip() for k in keys.split("+")]
                if pyautogui is not None:
                    pyautogui.hotkey(*keys)
                elif shutil.which("xdotool"):
                    subprocess.run(["xdotool", "key", "+".join(keys)], check=False, timeout=5)
                else:
                    return False, "Install `pyautogui` or `xdotool` for hotkeys."
                return True, f"Pressed {'+'.join(keys)}."

            return False, f"Unknown input action: {action_type}"
        except Exception as exc:
            return False, f"Input error: {exc}"
