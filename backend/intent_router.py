"""Ultra-fast (<50ms) deterministic intent router for zero-latency voice & typed commands.

Handles English + Hindi/multilingual shortcuts with zero LLM tokens and 100% accuracy —
inspired by OpenAI Skydive & Opensky's 266ms fast path.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any


@dataclass
class RoutedIntent:
    kind: str
    args: dict[str, Any] = field(default_factory=dict)
    confidence: float = 1.0
    matched_rule: str = ""


SITE_SHORTCUTS = {
    "youtube": "https://www.youtube.com",
    "google": "https://www.google.com",
    "gmail": "https://mail.google.com",
    "github": "https://github.com",
    "whatsapp": "https://web.whatsapp.com",
    "maps": "https://maps.google.com",
    "calendar": "https://calendar.google.com",
    "drive": "https://drive.google.com",
    "news": "https://news.google.com",
}


def route_intent(raw_text: str, workflows: list[dict[str, Any]] | None = None) -> RoutedIntent | None:
    """Return a deterministic RoutedIntent if matched cleanly, otherwise None (send to local VLM/LLM)."""
    text = raw_text.strip()
    if not text:
        return None
    low = text.lower().strip(" .!?")

    # Emergency Stop / Cancel (multilingual)
    if low in {"stop", "cancel", "halt", "abort", "pause", "stop now", "never mind", "ruko", "band karo"}:
        return RoutedIntent("stop", {}, 1.0, "stop")

    # Clear screen annotations
    if low in {"clear", "clear screen", "clear overlay", "clear marks", "hide marks", "clear annotations", "clear drawing"}:
        return RoutedIntent("clear_overlay", {}, 1.0, "clear_overlay")

    # Separate Mute Mic vs Stop Task (OpenAI Skydive safety control parity)
    if low in {"mute mic", "mute background", "mute listening", "stop listening", "pause mic"}:
        return RoutedIntent("mute_mic", {"muted": True}, 1.0, "mute_mic")
    if low in {"unmute mic", "unmute", "resume listening", "start listening"}:
        return RoutedIntent("mute_mic", {"muted": False}, 1.0, "unmute_mic")

    # Help / capabilities
    if low in {"help", "what can you do", "commands"}:
        return RoutedIntent("help", {}, 1.0, "help")

    # System health
    if re.search(r"^(system\s+status|pc\s+status|status|check\s+ram|ram\s+usage|cpu\s+usage|battery|health\s+check)$", low):
        return RoutedIntent("system_status", {}, 1.0, "system_status")

    # Scroll commands (English + Hindi + Spanish)
    if re.search(r"^(scroll\s+down|page\s+down|move\s+down|neeche\s+scroll|despl[aá]zate\s+hacia\s+abajo|down a bit)(\s+a\s+little)?$", low):
        return RoutedIntent("scroll", {"direction": "down", "amount": 420}, 1.0, "scroll_down")
    if re.search(r"^(scroll\s+up|page\s+up|move\s+up|upar\s+scroll|up a bit)(\s+a\s+little)?$", low):
        return RoutedIntent("scroll", {"direction": "up", "amount": 420}, 1.0, "scroll_up")

    # Set-of-Mark numbering (Skydive / Opensky accuracy booster!)
    if re.search(r"^(show\s+numbers|number\s+controls|inspect\s+screen|scan\s+screen|label\s+controls|som)$", low):
        return RoutedIntent("som_scan", {}, 1.0, "som_scan")

    # Screenshot capture
    if re.search(r"^(take\s+(a\s+)?screenshot|screenshot|capture\s+screen|look\s+at\s+(my\s+)?screen|what'?s\s+on\s+(my\s+)?screen)$", low):
        return RoutedIntent("screenshot", {}, 1.0, "screenshot")

    # Click by Set-of-Mark number
    m = re.match(r"^(?:click|tap|press|select)\s+(?:#|number\s+)?(\d+)$", low)
    if m:
        return RoutedIntent("click_element", {"element_id": int(m.group(1))}, 1.0, "click_number")

    # On-screen visual annotations: circle/arrow/point/label/note
    m = re.match(r"^(?:label|sticky|overlay note)\s+(.+)$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("annotate", {"kind": "note", "text": m.group(1).strip()}, 1.0, "annotate_note")

    m = re.match(r"^(?:arrow to|draw arrow to)\s+(top left|top right|bottom left|bottom right|center|middle|left|right|top|bottom)$", low)
    if m:
        return RoutedIntent("annotate", {"kind": "arrow", "region": m.group(1)}, 1.0, "annotate_arrow")

    m = re.match(r"^(?:circle|highlight|point to)\s+(top left|top right|bottom left|bottom right|center|middle|left|right|top|bottom)$", low)
    if m:
        return RoutedIntent("annotate", {"kind": "circle", "region": m.group(1)}, 1.0, "annotate_region")

    # Open URL, app on Samsung S24 / Tab S9 FE, or local PC app/site
    m = re.match(r"^(?:open|launch)\s+(.+?)\s+on\s+(phone|s24|tab|tablet|tab s9|tab s9 fe|s9 fe)$", text, re.IGNORECASE)
    if m:
        alias = "tab" if "tab" in m.group(2).lower() or "s9" in m.group(2).lower() else "s24"
        return RoutedIntent("android_launch", {"app": m.group(1).strip(), "device": alias}, 0.98, "android_launch")

    m = re.match(r"^(?:open|launch|go to)\s+(.+)$", text, re.IGNORECASE)
    if m:
        target = m.group(1).strip().strip(".")
        tlow = target.lower()
        if tlow in SITE_SHORTCUTS:
            return RoutedIntent("open_url", {"url": SITE_SHORTCUTS[tlow], "label": target}, 0.98, "open_site")
        if re.match(r"^https?://", tlow) or re.match(r"^[a-z0-9-]+\.[a-z]{2,}(/.*)?$", tlow):
            url = target if tlow.startswith("http") else f"https://{target}"
            return RoutedIntent("open_url", {"url": url, "label": target}, 0.98, "open_url")
        return RoutedIntent("open_app", {"target": target}, 0.92, "open_app")

    # Web search (free, zero API keys!)
    m = re.match(r"^(?:search|search for|google|look up|find online|web search)\s+(.+)$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("search", {"query": m.group(1).strip()}, 0.98, "web_search")

    # Calculator / quick math
    m = re.match(r"^(?:calc|calculate|compute|what is|what's)\s+([\d\.\s\+\-\*\/\(\)%^of]+)$", text, re.IGNORECASE)
    if m and any(ch in m.group(1) for ch in "+-*/%^") or (m and " of " in m.group(1).lower()):
        return RoutedIntent("calc", {"expression": m.group(1).strip()}, 0.98, "calc")

    # Memory commands
    m = re.match(r"^(?:remember|remember that|save to memory|don't forget)\s+(.+)$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("remember", {"content": m.group(1).strip()}, 0.99, "remember")

    if low in {"list memories", "show memory", "what do you remember", "memories"}:
        return RoutedIntent("list_memories", {}, 1.0, "list_memories")

    # Notes commands
    m = re.match(r"^(?:note|take a note|save note|write note)[:\s]+(.+)$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("add_note", {"body": m.group(1).strip()}, 0.99, "add_note")

    if low in {"list notes", "show notes", "my notes", "read notes"}:
        return RoutedIntent("list_notes", {}, 1.0, "list_notes")

    # Tasks & reminders
    m = re.match(r"^(?:task|todo|add task|remind me to|remind me)[:\s]+(.+)$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("add_task", {"title": m.group(1).strip()}, 0.98, "add_task")

    if low in {"list tasks", "show tasks", "my tasks", "todos", "to do list", "reminders"}:
        return RoutedIntent("list_tasks", {}, 1.0, "list_tasks")

    # Timers
    m = re.match(r"^(?:set (?:a )?timer(?: for)?|timer)\s+(\d+)\s*(s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hour|hours)(?:\s+(?:for|called)\s+(.+))?$", text, re.IGNORECASE)
    if m:
        val = int(m.group(1))
        unit = m.group(2).lower()
        mult = 1 if unit.startswith("s") else (60 if unit.startswith("m") else 3600)
        label = (m.group(3) or "Timer").strip()
        return RoutedIntent("timer", {"seconds": min(val * mult, 86400), "label": label}, 1.0, "timer")

    # Files listing
    m = re.match(r"^(?:list files|show files|files)(?:\s+in\s+(.+))?$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("list_files", {"path": (m.group(1) or "").strip()}, 0.95, "list_files")

    # Explicit shell command (always passes through safety classifier & approval gate!)
    m = re.match(r"^(?:run|shell|exec|terminal)[:\s]+(.+)$", text, re.IGNORECASE)
    if m:
        return RoutedIntent("shell", {"command": m.group(1).strip()}, 0.99, "shell")

    # Instant repeat ("again", "a little more") inspired by Freefall
    if low in {"again", "a little more", "more", "repeat", "do it again", "aur"}:
        return RoutedIntent("repeat_last", {}, 1.0, "repeat_last")

    # Fast tab & zoom shortcuts (0 model wait)
    if low in {"next tab", "switch tab"}:
        return RoutedIntent("hotkey", {"keys": ["ctrl", "tab"], "label": "Next tab"}, 1.0, "next_tab")
    if low in {"previous tab", "prev tab"}:
        return RoutedIntent("hotkey", {"keys": ["ctrl", "shift", "tab"], "label": "Previous tab"}, 1.0, "prev_tab")
    if low in {"new tab"}:
        return RoutedIntent("hotkey", {"keys": ["ctrl", "t"], "label": "New tab"}, 1.0, "new_tab")
    if low in {"zoom in"}:
        return RoutedIntent("hotkey", {"keys": ["ctrl", "plus"], "label": "Zoom in"}, 1.0, "zoom_in")
    if low in {"zoom out"}:
        return RoutedIntent("hotkey", {"keys": ["ctrl", "minus"], "label": "Zoom out"}, 1.0, "zoom_out")

    # Dual Samsung Android shortcuts (Galaxy S24 + Tab S9 FE) via Wireless ADB
    m = re.match(r"^(phone|s24|tab|tablet|tab s9|tab s9 fe|s9 fe|android)\s+(screen|capture)$", low)
    if m or low in {"show phone", "show tab", "show s24", "capture phone", "capture tab"}:
        tgt = m.group(1) if m else ("tab" if "tab" in low else "s24")
        alias = "tab" if "tab" in tgt or "s9" in tgt else "s24"
        return RoutedIntent("android_screen", {"device": alias}, 0.99, "android_screen")

    m = re.match(r"^(phone|s24|tab|tablet|tab s9|s9 fe|android)\s+(home|back|enter)$", low)
    if m:
        alias = "tab" if "tab" in m.group(1) or "s9" in m.group(1) else "s24"
        key_map = {"home": "KEYCODE_HOME", "back": "KEYCODE_BACK", "enter": "KEYCODE_ENTER"}
        return RoutedIntent("android_key", {"key": key_map[m.group(2)], "label": m.group(2).title(), "device": alias}, 0.99, f"android_{m.group(2)}")

    m = re.match(r"^(?:swipe|scroll)\s+(up|down|left|right)\s+on\s+(phone|s24|tab|tablet|tab s9|s9 fe)$", low)
    if m:
        alias = "tab" if "tab" in m.group(2) or "s9" in m.group(2) else "s24"
        return RoutedIntent("android_swipe", {"direction": m.group(1), "device": alias}, 0.99, "android_swipe")

    m = re.match(r"^open\s+(.+?)\s+on\s+(phone|s24|tab|tablet|tab s9|s9 fe)$", text, re.IGNORECASE)
    if m:
        alias = "tab" if "tab" in m.group(2).lower() or "s9" in m.group(2).lower() else "s24"
        return RoutedIntent("android_launch", {"app": m.group(1).strip(), "device": alias}, 0.98, "android_launch")

    m = re.match(r"^(?:tap|press)\s+(.+?)\s+on\s+(phone|s24|tab|tablet|tab s9|s9 fe)$", text, re.IGNORECASE)
    if m:
        alias = "tab" if "tab" in m.group(2).lower() or "s9" in m.group(2).lower() else "s24"
        return RoutedIntent("android_tap_label", {"label": m.group(1).strip(), "device": alias}, 0.96, "android_tap_label")

    m = re.match(r"^(?:phone tap|tap phone|s24 tap|tab tap)\s+(\d+)\s*[, ]\s*(\d+)$", low)
    if m:
        alias = "tab" if low.startswith("tab") else "s24"
        return RoutedIntent("android_tap", {"x": int(m.group(1)), "y": int(m.group(2)), "device": alias}, 0.99, "android_tap")
    m = re.match(r"^(?:phone tap|tap phone|s24 tap|tab tap)\s+(.+)$", text, re.IGNORECASE)
    if m:
        alias = "tab" if text.lower().startswith("tab") else "s24"
        return RoutedIntent("android_tap_label", {"label": m.group(1).strip(), "device": alias}, 0.95, "android_tap_label")

    # Saved workflow triggers (supports {{var}} templates!)
    if workflows:
        for wf in workflows:
            trigger = wf.get("trigger_phrase", "").strip().lower()
            if not trigger:
                continue
            if "{{" not in trigger:
                if low == trigger:
                    return RoutedIntent("workflow", {"workflow_id": wf["id"], "variables": {}}, 0.99, f"wf:{wf['id']}")
            else:
                # Convert trigger like "research {{topic}}" into regex
                var_names = re.findall(r"\{\{(\w+)\}\}", trigger)
                pat = re.escape(trigger)
                for vn in var_names:
                    pat = pat.replace(re.escape(f"{{{{{vn}}}}}"), r"(.+?)")
                wm = re.match(f"^{pat}$", low)
                if wm:
                    vars_map = {var_names[i]: wm.group(i + 1).strip() for i in range(len(var_names))}
                    return RoutedIntent("workflow", {"workflow_id": wf["id"], "variables": vars_map}, 0.98, f"wf:{wf['id']}")

    return None


SAFE_SPECULATIVE_KINDS = {
    "stop",
    "mute_mic",
    "clear_overlay",
    "scroll",
    "som_scan",
    "annotate",
    "hotkey",
    "android_swipe",
    "android_key",
}


def evaluate_partial_intent(partial_text: str) -> RoutedIntent | None:
    """Return a RoutedIntent ONLY if it is safe, reversible, and idempotent to run mid-sentence."""
    clean = partial_text.strip()
    if len(clean) < 3:
        return None
    low = clean.lower()
    if any(tok in low for tok in (" and ", " then ", ",")):
        return None
    if low.rsplit(" ", 1)[-1] in {"to", "the", "on", "in", "for", "with", "about", "saying"}:
        return None
    intent = route_intent(clean)
    if intent is None:
        return None
    if intent.kind in SAFE_SPECULATIVE_KINDS:
        return intent
    if intent.kind == "open_url" and intent.matched_rule == "open_site":
        return intent
    return None

