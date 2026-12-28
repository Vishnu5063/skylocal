"""LAN IP discovery and inline SVG QR code generation for zero-friction mobile phone pairing."""

from __future__ import annotations

import io
import socket
from typing import Any

import qrcode
import qrcode.image.svg


def get_lan_ips() -> list[str]:
    """Return non-loopback IPv4 addresses reachable from phones on the same Wi-Fi or Tailscale."""
    ips: list[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(0.2)
            s.connect(("8.8.8.8", 80))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127."):
                ips.append(primary)
    except Exception:
        pass

    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            addr = info[4][0]
            if addr and not addr.startswith("127.") and addr not in ips:
                ips.append(addr)
    except Exception:
        pass

    if not ips:
        ips.append("127.0.0.1")
    return ips


def build_qr_svg(url: str) -> str:
    """Generate a crisp inline SVG QR code without creating temporary files."""
    factory = qrcode.image.svg.SvgPathImage
    img = qrcode.make(url, image_factory=factory, box_size=10, border=2)
    buf = io.BytesIO()
    img.save(buf)
    svg = buf.getvalue().decode("utf-8")
    # Ensure responsive dark-on-light contrast cleanly
    return svg


def get_pairing_info(port: int = 8765) -> dict[str, Any]:
    ips = get_lan_ips()
    primary_ip = ips[0]
    url = f"http://{primary_ip}:{port}"
    return {
        "primary_url": url,
        "all_urls": [f"http://{ip}:{port}" for ip in ips],
        "qr_svg": build_qr_svg(url),
        "port": port,
        "tailscale_tip": "For access outside Wi-Fi (on 4G/5G anywhere), install free Tailscale on PC & phone — zero cloud tokens, end-to-end encrypted.",
    }
