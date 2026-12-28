"""Zero-API-key real tools: web search, page reader, safe AST math, files, safe shell, system telemetry."""

from __future__ import annotations

import ast
import asyncio
import html
import operator
import os
import platform
import re
import shutil
import subprocess
import webbrowser
from html.parser import HTMLParser
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, unquote, urlparse

import httpx
import psutil

from .config import BASE_DIR, detect_hardware

SAFE_OPS: dict[type[ast.operator], Any] = {
    ast.Add: operator.add,
    ast.Sub: operator.sub,
    ast.Mult: operator.mul,
    ast.Div: operator.truediv,
    ast.FloorDiv: operator.floordiv,
    ast.Mod: operator.mod,
    ast.Pow: operator.pow,
}

SAFE_UNARY: dict[type[ast.unaryop], Any] = {
    ast.UAdd: operator.pos,
    ast.USub: operator.neg,
}


def _eval_node(node: ast.AST) -> float:
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return float(node.value)
    if isinstance(node, ast.BinOp) and type(node.op) in SAFE_OPS:
        left = _eval_node(node.left)
        right = _eval_node(node.right)
        if isinstance(node.op, ast.Pow) and abs(right) > 1000:
            raise ValueError("Exponent too large")
        return float(SAFE_OPS[type(node.op)](left, right))
    if isinstance(node, ast.UnaryOp) and type(node.op) in SAFE_UNARY:
        return float(SAFE_UNARY[type(node.op)](_eval_node(node.operand)))
    raise ValueError("Unsupported expression")


def safe_calculate(expression: str) -> str:
    """Safely evaluate arithmetic expressions like '18% of 2450' or '(45*8)+27'."""
    expr = expression.strip()
    expr = expr.replace("^", "**").replace("×", "*").replace("÷", "/")
    expr = re.sub(r"(\d+(?:\.\d+)?)\s*%\s*of\s*(\d+(?:\.\d+)?)", r"((\1/100)*\2)", expr, flags=re.IGNORECASE)
    expr = re.sub(r"(\d+(?:\.\d+)?)\s*%", r"(\1/100)", expr)
    tree = ast.parse(expr, mode="eval")
    val = _eval_node(tree.body)
    if val == int(val):
        return str(int(val))
    return f"{val:.6f}".rstrip("0").rstrip(".")


class _DDGParser(HTMLParser):
    """Lightweight HTML parser for DuckDuckGo Lite search results (zero external API keys)."""

    def __init__(self) -> None:
        super().__init__()
        self.results: list[dict[str, str]] = []
        self._in_title = False
        self._in_snippet = False
        self._cur_url = ""
        self._cur_title: list[str] = []
        self._cur_snippet: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        attr_map = dict(attrs)
        cls = attr_map.get("class") or ""
        if tag == "a" and "result__a" in cls:
            self._in_title = True
            self._cur_url = attr_map.get("href") or ""
            self._cur_title = []
        elif tag in ("a", "div", "span") and "result__snippet" in cls:
            self._in_snippet = True
            self._cur_snippet = []

    def handle_endtag(self, tag: str) -> None:
        if tag == "a" and self._in_title:
            self._in_title = False
            url = self._cur_url
            if "duckduckgo.com/l/" in url:
                qs = parse_qs(urlparse(url).query)
                url = unquote(qs.get("uddg", [url])[0])
            self.results.append({
                "title": html.unescape("".join(self._cur_title).strip()),
                "url": url,
                "snippet": "",
            })
        elif self._in_snippet and tag in ("a", "div", "span"):
            self._in_snippet = False
            if self.results and not self.results[-1]["snippet"]:
                self.results[-1]["snippet"] = html.unescape("".join(self._cur_snippet).strip())

    def handle_data(self, data: str) -> None:
        if self._in_title:
            self._cur_title.append(data)
        elif self._in_snippet:
            self._cur_snippet.append(data)


async def web_search(query: str, max_results: int = 5) -> list[dict[str, str]]:
    """Search the public web via DuckDuckGo HTML endpoint — 100% free, zero API keys."""
    headers = {"User-Agent": "Mozilla/5.0 (compatible; SkyLocal/1.0)"}
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(10.0), follow_redirects=True) as client:
            resp = await client.get("https://html.duckduckgo.com/html/", params={"q": query}, headers=headers)
            resp.raise_for_status()
            parser = _DDGParser()
            parser.feed(resp.text)
            return [r for r in parser.results if r.get("title")][:max_results]
    except Exception as exc:
        return [{"title": "Search unavailable offline", "url": "", "snippet": str(exc)}]


def system_status_summary() -> dict[str, Any]:
    hw = detect_hardware()
    return {
        **hw,
        "cpu_percent": psutil.cpu_percent(interval=0.1),
        "text": (
            f"{hw['os']} ({hw['cpu_cores']} cores) · CPU {psutil.cpu_percent(interval=0.05):.0f}% · "
            f"RAM {hw['ram_total_gb'] - hw['ram_available_gb']:.1f}/{hw['ram_total_gb']} GB ({hw['ram_percent']:.0f}%) · "
            f"Disk free {hw['disk_free_gb']} GB · GPU: {hw['gpu']['name']} · "
            f"Recommended local model: `{hw['recommended_vision_model']}` (unlimited, 0 cloud tokens)."
        ),
    }


def list_safe_files(subpath: str = "") -> dict[str, Any]:
    """List files safely within user home directory or SkyLocal workspace."""
    home = Path.home().resolve()
    target = (home / subpath).resolve() if subpath else BASE_DIR.resolve()
    if not (str(target).startswith(str(home)) or str(target).startswith(str(BASE_DIR.resolve()))):
        return {"error": "Path outside permitted user directory", "files": []}
    if not target.exists():
        return {"error": f"Path not found: {target}", "files": []}

    items = []
    try:
        for entry in sorted(target.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower()))[:60]:
            items.append({
                "name": entry.name,
                "is_dir": entry.is_dir(),
                "size_kb": round(entry.stat().st_size / 1024, 1) if entry.is_file() else None,
            })
    except PermissionError:
        return {"error": "Permission denied", "files": []}
    return {"path": str(target), "files": items}


def open_target(target: str, is_url: bool = False) -> tuple[bool, str]:
    """Open a website or local desktop app cross-platform."""
    if is_url:
        try:
            webbrowser.open(target)
            return True, f"Opened `{target}` in your browser."
        except Exception as exc:
            return False, f"Could not open URL: {exc}"

    system = platform.system()
    try:
        if system == "Darwin":
            subprocess.Popen(["open", "-a", target], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        elif system == "Windows":
            os.startfile(target)  # type: ignore[attr-defined]
        else:
            binary = shutil.which(target.lower()) or shutil.which(target)
            if binary:
                subprocess.Popen([binary], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            elif shutil.which("xdg-open"):
                subprocess.Popen(["xdg-open", target], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            else:
                return False, f"Could not find app `{target}` on this Linux system."
        return True, f"Launched **{target}**."
    except Exception as exc:
        return False, f"Could not launch `{target}`: {exc}"


async def run_shell_command(command: str, timeout_s: float = 20.0) -> dict[str, Any]:
    """Execute an approved shell command with timeout and output capping."""
    try:
        proc = await asyncio.create_subprocess_shell(
            command,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=str(Path.home()),
        )
        stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout_s)
        out = stdout.decode("utf-8", errors="replace").strip()
        err = stderr.decode("utf-8", errors="replace").strip()
        combined = (out + ("\n" + err if err else "")).strip()
        if len(combined) > 4000:
            combined = combined[:4000] + "\n... (output truncated)"
        return {"exit_code": proc.returncode, "output": combined or "(no output)"}
    except asyncio.TimeoutError:
        return {"exit_code": -1, "output": f"Command timed out after {timeout_s}s"}
    except Exception as exc:
        return {"exit_code": -1, "output": f"Error: {exc}"}
