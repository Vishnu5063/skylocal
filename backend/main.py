"""SkyLocal FastAPI + WebSocket hub serving PC, Electron Overlay, and Mobile Phone PWA."""

from __future__ import annotations

import asyncio
import base64
import json
import os
import re
import time
import uuid
from pathlib import Path
from typing import Any

from fastapi import FastAPI, File, Form, HTTPException, Query, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from . import __version__
from .android_bridge import AndroidBridge
from .computer_agent import ComputerAgent
from .config import FRONTEND_DIR, MODEL_CATALOG, UPLOADS_DIR, detect_hardware
from .agent_loop import SkydiveAgentLoop, frame_diff_ratio
from .context_manager import ContextManager
from .database import Database
from .intent_router import route_intent
from .llm_engine import LocalLLMEngine
from .qr_util import get_pairing_info
from .safety import SafetyController, is_sensitive_window, sanitize_audit_details
from .tools import list_safe_files, open_target, run_shell_command, safe_calculate, system_status_summary, web_search
from .voice_engine import VoiceEngine

PORT = int(os.environ.get("SKYLOCAL_PORT", "8765"))

app = FastAPI(title="SkyLocal", version=__version__, description="Personal zero-limit voice & screen AI for PC and Mobile")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)

db = Database()
context_mgr = ContextManager(db)
llm = LocalLLMEngine()
safety = SafetyController()
agent = ComputerAgent()
agent_loop = SkydiveAgentLoop()
android = AndroidBridge()
voice = VoiceEngine()


class ConnectionHub:
    """Broadcasts live messages, overlays, approvals, and timers across PC + Mobile + Overlay clients."""

    def __init__(self) -> None:
        self.clients: dict[WebSocket, dict[str, Any]] = {}

    async def connect(self, ws: WebSocket, device: str = "pc") -> None:
        await ws.accept()
        self.clients[ws] = {"device": device, "connected_at": time.time()}

    def disconnect(self, ws: WebSocket) -> None:
        self.clients.pop(ws, None)

    async def broadcast(self, payload: dict[str, Any]) -> None:
        dead: list[WebSocket] = []
        raw = json.dumps(payload)
        for ws in list(self.clients.keys()):
            try:
                await ws.send_text(raw)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.disconnect(ws)

    def summary(self) -> dict[str, int]:
        counts = {"total": len(self.clients), "pc": 0, "mobile": 0, "overlay": 0}
        for info in self.clients.values():
            d = info.get("device", "pc")
            if d in counts:
                counts[d] += 1
        return counts


hub = ConnectionHub()
safety.set_broadcaster(hub.broadcast)

_active_timers: dict[str, asyncio.Task[None]] = {}
_live_watch_task: asyncio.Task[None] | None = None
_runtime_state: dict[str, Any] = {
    "last_reversible": None,
    "metrics": [],
    "live_watch": False,
}


async def _schedule_timer(seconds: int, label: str) -> None:
    tid = f"tmr_{uuid.uuid4().hex[:6]}"
    due_at = time.time() + seconds

    async def _run() -> None:
        try:
            await asyncio.sleep(seconds)
            msg = f"Timer finished: **{label}** ({seconds}s)."
            saved = db.add_message("default", "assistant", msg, source="timer", device="pc", metadata={"timer_id": tid})
            await hub.broadcast({"type": "timer_done", "label": label, "seconds": seconds, "message": saved})
        except asyncio.CancelledError:
            pass
        finally:
            _active_timers.pop(tid, None)

    _active_timers[tid] = asyncio.create_task(_run())
    await hub.broadcast({"type": "timer_started", "id": tid, "label": label, "seconds": seconds, "due_at": due_at})


async def _execute_action(action_type: str, args: dict[str, Any], device: str = "pc", session_id: str = "default") -> dict[str, Any]:
    """Unified action runner with safety approval, audit logging, and real-time broadcasts."""
    settings = db.get_settings()
    approval_mode = settings.get("approval_mode", "smart")
    speed = settings.get("action_speed", "balanced")

    summary = f"{action_type}: {json.dumps(args)[:120]}"
    preview_b64: str | None = None

    if action_type == "click_element":
        el = agent.get_element(int(args.get("element_id", 0)))
        if not el:
            return {"ok": False, "reply": "Control number not found yet — say `show numbers` first to inspect the screen."}
        args = {"x": el.cx, "y": el.cy, "label": el.label, "element_id": el.element_id}
        action_type = "click"
        summary = f"Click [{el.element_id}] '{el.label}' at ({el.cx}, {el.cy})"
        if settings.get("zoom_verify", True):
            shot = agent.capture_screen(with_som=False)
            preview_b64 = agent.make_zoom_crop(shot["image_b64"], el.cx, el.cy)

    elif action_type == "click":
        x, y = int(args.get("x", 0)), int(args.get("y", 0))
        summary = f"Click ({x}, {y})"
        if settings.get("zoom_verify", True):
            shot = agent.capture_screen(with_som=False)
            preview_b64 = agent.make_zoom_crop(shot["image_b64"], x, y)

    elif action_type == "shell":
        summary = f"Run shell: {args.get('command', '')}"

    # Check safety approval gate for interactive/risky actions
    if action_type in {"click", "type", "hotkey", "shell", "android_tap", "android_type", "android_swipe"}:
        allowed, reason = await safety.request_approval(
            action_type=action_type,
            summary=summary,
            details=args,
            approval_mode=approval_mode,
            preview_b64=preview_b64,
        )
        if not allowed:
            db.log_action(action_type, summary, "high" if "irreversible" in reason.lower() else "medium", "denied", device, args)
            return {"ok": False, "reply": f"Action paused/denied: {reason}", "denied": True}

    # Execute actual tool
    if action_type == "stop":
        res = safety.trigger_stop("Voice/text Stop command")
        await hub.broadcast({"type": "stopped", **res})
        db.log_action("stop", "Emergency stop triggered", "safe", "executed", device)
        return {"ok": True, "reply": "Stopped immediately. Everything is paused and your mouse/keyboard take priority."}

    if action_type == "clear_overlay":
        agent.clear_annotations()
        await hub.broadcast({"type": "annotations_updated", "annotations": []})
        return {"ok": True, "reply": "Cleared all on-screen annotations."}

    if action_type == "mute_mic":
        muted = bool(args.get("muted", True))
        _runtime_state["mic_muted"] = muted
        await hub.broadcast({"type": "mic_state", "muted": muted})
        return {"ok": True, "reply": "Background mic muted (tasks keep running)." if muted else "Background mic listening resumed.", "data": {"muted": muted}}

    if action_type == "system_status":
        st = system_status_summary()
        return {"ok": True, "reply": st["text"], "data": st}

    if action_type == "som_scan":
        cap = agent.capture_screen(with_som=True)
        await hub.broadcast({"type": "screen_updated", "capture": cap})
        preview = ", ".join(f"`[{e['id']}]` {e['label']}" for e in cap["elements"][:10])
        return {
            "ok": True,
            "reply": f"Numbered **{len(cap['elements'])}** controls on screen: {preview}. Say `click <number>` to target any control accurately.",
            "data": {"element_count": len(cap["elements"])},
            "open_view": "screen",
        }

    if action_type == "screenshot":
        cap = agent.capture_screen(with_som=settings.get("show_som_badges", True))
        await hub.broadcast({"type": "screen_updated", "capture": cap})
        return {"ok": True, "reply": f"Captured screen ({cap['width']}×{cap['height']}). Open **Screen Control** to inspect or annotate.", "data": {"width": cap["width"], "height": cap["height"]}, "open_view": "screen"}

    if action_type == "repeat_last":
        prev = _runtime_state.get("last_reversible")
        if not prev:
            return {"ok": False, "reply": "Nothing repeatable yet — try `scroll down` first, then say `again`."}
        return await _execute_action(prev["type"], prev["args"], device=device, session_id=session_id)

    if action_type == "scroll":
        _runtime_state["last_reversible"] = {"type": "scroll", "args": dict(args)}
        ok, msg = await agent.execute_input("scroll", args, speed=speed)
        db.log_action("scroll", f"Scroll {args.get('direction', 'down')}", "safe", "executed" if ok else "error", device)
        return {"ok": ok, "reply": msg}

    if action_type in {"click", "type", "hotkey"}:
        # Highlight target on overlay briefly for visual clarity
        if action_type == "click":
            w, h = agent.last_frame_size
            agent.add_annotation("pointer", int(args["x"]) / max(1, w), int(args["y"]) / max(1, h), text=str(args.get("label", "click")))
            await hub.broadcast({"type": "annotations_updated", "annotations": [a.to_dict() for a in agent.annotations]})
        if action_type == "hotkey":
            _runtime_state["last_reversible"] = {"type": "hotkey", "args": dict(args)}
        ok, msg = await agent.execute_input(action_type, args, speed=speed)
        safe_details = sanitize_audit_details(action_type, args)
        db.log_action(action_type, summary, "medium", "executed" if ok else "error", device, safe_details)
        return {"ok": ok, "reply": msg}

    if action_type == "annotate":
        ann = agent.add_annotation(
            kind=args.get("kind", "note"),
            x=args.get("x"),
            y=args.get("y"),
            region=args.get("region"),
            text=args.get("text", args.get("region", "")),
            color=args.get("color", "#4B8DF8"),
            x2=args.get("x2"),
            y2=args.get("y2"),
        )
        await hub.broadcast({"type": "annotations_updated", "annotations": [a.to_dict() for a in agent.annotations]})
        return {"ok": True, "reply": f"Added on-screen {ann['kind']} ({ann.get('text') or 'highlighted'}).", "data": ann}

    if action_type == "open_url":
        ok, msg = open_target(args["url"], is_url=True)
        db.log_action("open_url", args["url"], "safe", "executed" if ok else "error", device)
        return {"ok": ok, "reply": msg, "open_url": args["url"]}

    if action_type == "open_app":
        ok, msg = open_target(args["target"], is_url=False)
        db.log_action("open_app", args["target"], "safe", "executed" if ok else "error", device)
        return {"ok": ok, "reply": msg}

    if action_type == "search":
        q = args["query"]
        results = await web_search(q, max_results=5)
        lines = [f"**Web results for _{q}_** (zero API keys):"]
        for i, r in enumerate(results, 1):
            link = f"[{r['title']}]({r['url']})" if r.get("url") else r["title"]
            snip = f" — {r['snippet'][:140]}" if r.get("snippet") else ""
            lines.append(f"{i}. {link}{snip}")
        db.log_action("search", f"Search: {q}", "safe", "executed", device)
        return {"ok": True, "reply": "\n".join(lines), "data": {"results": results}}

    if action_type == "calc":
        try:
            ans = safe_calculate(args["expression"])
            return {"ok": True, "reply": f"`{args['expression']}` = **{ans}**"}
        except Exception as exc:
            return {"ok": False, "reply": f"Could not calculate `{args['expression']}`: {exc}"}

    if action_type == "remember":
        mem = db.add_memory(args["content"], category="user_memory", importance=4)
        await hub.broadcast({"type": "memory_updated"})
        return {"ok": True, "reply": f"Saved permanently to local memory: _{mem['content']}_", "data": mem}

    if action_type == "list_memories":
        mems = db.list_memories(limit=15)
        if not mems:
            return {"ok": True, "reply": "No saved memories yet. Say `remember <anything>` to store facts forever."}
        lines = ["**Saved personal memories:**"] + [f"- {m['content']}" for m in mems]
        return {"ok": True, "reply": "\n".join(lines)}

    if action_type == "add_note":
        body = args["body"]
        title = body.split("—", 1)[0][:48] if "—" in body else body[:40]
        note = db.add_note(title=title, body=body)
        await hub.broadcast({"type": "notes_updated"})
        return {"ok": True, "reply": f"Saved note: **{note['title']}**", "data": note}

    if action_type == "list_notes":
        notes = db.list_notes(limit=10)
        if not notes:
            return {"ok": True, "reply": "No notes yet. Say `note <text>` to save one."}
        lines = ["**Your notes (synced PC & phone):**"] + [f"- **{n['title']}**: {n['body'][:110]}" for n in notes]
        return {"ok": True, "reply": "\n".join(lines)}

    if action_type == "add_task":
        task = db.add_task(title=args["title"])
        await hub.broadcast({"type": "tasks_updated"})
        return {"ok": True, "reply": f"Added task: **{task['title']}**", "data": task}

    if action_type == "list_tasks":
        tasks = db.list_tasks(include_done=False)
        if not tasks:
            return {"ok": True, "reply": "You have zero open tasks. Say `task <todo>` or `remind me to <todo>`."}
        lines = ["**Open tasks & reminders:**"] + [f"- [ ] {t['title']}" for t in tasks]
        return {"ok": True, "reply": "\n".join(lines)}

    if action_type == "timer":
        secs = int(args["seconds"])
        label = args.get("label", "Timer")
        await _schedule_timer(secs, label)
        mins = secs / 60
        human = f"{secs}s" if secs < 60 else (f"{mins:.0f} min" if mins == int(mins) else f"{mins:.1f} min")
        return {"ok": True, "reply": f"Started timer **{label}** for **{human}**. I'll alert both your PC & phone."}

    if action_type == "list_files":
        res = list_safe_files(args.get("path", ""))
        if res.get("error"):
            return {"ok": False, "reply": res["error"]}
        lines = [f"**Files in `{res['path']}`:**"]
        for f in res["files"][:20]:
            tag = "Folder" if f["is_dir"] else f"{f['size_kb']} KB"
            lines.append(f"- `{f['name']}` ({tag})")
        return {"ok": True, "reply": "\n".join(lines)}

    if action_type == "shell":
        res = await run_shell_command(args["command"])
        db.log_action("shell", summary, "medium", "executed" if res["exit_code"] == 0 else "error", device, {"exit_code": res["exit_code"]})
        return {"ok": res["exit_code"] == 0, "reply": f"Exit `{res['exit_code']}`:\n```\n{res['output']}\n```"}

    if action_type == "android_screen":
        target = args.get("device") or settings.get("default_android_alias", "s24")
        cap = await android.capture_phone(serial=target)
        if not cap["ok"]:
            return {"ok": False, "reply": cap["error"]}
        await hub.broadcast({"type": "phone_screen_updated", "capture": cap})
        return {"ok": True, "reply": f"Captured **{target.upper()}** screen with **{len(cap['elements'])}** exact accessibility controls.", "open_view": "devices"}

    if action_type == "android_key":
        target = args.get("device") or settings.get("default_android_alias", "s24")
        res = await android.press_key(args["key"], serial=target)
        return {"ok": res["ok"], "reply": res["output"]}

    if action_type == "android_swipe":
        target = args.get("device") or settings.get("default_android_alias", "s24")
        _runtime_state["last_reversible"] = {"type": "android_swipe", "args": dict(args)}
        res = await android.swipe_direction(args.get("direction", "down"), serial=target)
        return {"ok": res["ok"], "reply": res["output"]}

    if action_type == "android_launch":
        target = args.get("device") or settings.get("default_android_alias", "s24")
        res = await android.launch_app(args["app"], serial=target)
        return {"ok": res["ok"], "reply": res["output"]}

    if action_type == "android_tap":
        target = args.get("device") or settings.get("default_android_alias", "s24")
        res = await android.tap(int(args["x"]), int(args["y"]), serial=target)
        return {"ok": res["ok"], "reply": res["output"]}

    if action_type == "android_tap_label":
        target = args.get("device") or settings.get("default_android_alias", "s24")
        res = await android.tap_label(args["label"], serial=target)
        return {"ok": res["ok"], "reply": res["output"]}

    if action_type == "workflow":
        wf_id = args["workflow_id"]
        vars_map = args.get("variables", {})
        wfs = db.list_workflows()
        wf = next((w for w in wfs if w["id"] == wf_id), None)
        if not wf:
            return {"ok": False, "reply": "Workflow not found."}
        db.bump_workflow_run(wf_id)
        outputs = [f"Running workflow **{wf['name']}**:"]
        for step in wf["steps"]:
            cmd = step.get("cmd", "")
            for k, v in vars_map.items():
                cmd = cmd.replace(f"{{{{{k}}}}}", str(v))
            sub_intent = route_intent(cmd)
            if sub_intent:
                sub_res = await _execute_action(sub_intent.kind, sub_intent.args, device=device, session_id=session_id)
                outputs.append(sub_res["reply"])
        return {"ok": True, "reply": "\n\n".join(outputs)}

    if action_type == "help":
        return {
            "ok": True,
            "reply": (
                "**SkyLocal Quick Commands (instant, 0 LLM wait):**\n"
                "- Screen: `show numbers`, `click 8`, `circle top right`, `label Check this`, `clear marks`, `scroll down`, `again`\n"
                "- Tabs & Zoom: `next tab`, `previous tab`, `new tab`, `zoom in`, `zoom out`\n"
                "- Web & Math: `search best local models`, `calc 18% of 2450`, `open youtube`\n"
                "- Memory & Tasks: `remember I prefer dark mode`, `note Buy adapter`, `task Send report`, `timer 5 min tea`\n"
                "- PC & Files: `system status`, `list files`, `run ls -la`\n"
                "- Samsung S24 & Tab S9 FE: `s24 screen`, `tab screen`, `open youtube on tab`, `tap Settings on s24`, `swipe down on tab`, `s24 home`, `tab back`\n"
                "- Safety: Say `stop` or press **Esc twice** anytime to halt immediately."
            ),
        }

    return {"ok": False, "reply": f"Unhandled action `{action_type}`."}


# --- Pydantic Models ---
class ChatRequest(BaseModel):
    text: str
    session_id: str = "default"
    source: str = "text"
    device: str = "pc"
    image_b64: str | None = None
    attach_screen: bool = False


class ApprovalDecision(BaseModel):
    decision: str  # allow | deny | always


class AnnotationRequest(BaseModel):
    kind: str = "circle"
    x: float | None = None
    y: float | None = None
    x2: float | None = None
    y2: float | None = None
    region: str | None = None
    text: str = ""
    color: str = "#4B8DF8"


class NoteCreate(BaseModel):
    title: str = ""
    body: str
    pinned: bool = False


class TaskCreate(BaseModel):
    title: str
    due_text: str = ""
    priority: str = "normal"


class MemoryCreate(BaseModel):
    content: str
    category: str = "fact"
    importance: int = 3


class WorkflowSave(BaseModel):
    id: str | None = None
    name: str
    trigger_phrase: str
    description: str = ""
    steps: list[dict[str, Any]]
    variables: list[str] = []


class ADBPairRequest(BaseModel):
    host_port: str
    pairing_code: str = ""
    alias: str = ""


class ADBActionRequest(BaseModel):
    action: str
    x: int = 0
    y: int = 0
    x2: int = 0
    y2: int = 0
    text: str = ""
    key: str = ""
    label: str = ""
    serial: str | None = None
    direction: str = "down"
    app: str = ""


class SandboxActionRequest(BaseModel):
    command: str


# --- Core REST Endpoints ---
@app.get("/api/health")
async def api_health() -> dict[str, Any]:
    settings = db.get_settings()
    llm_health = await llm.health(settings)
    return {
        "ok": True,
        "version": __version__,
        "name": settings.get("assistant_name", "SkyLocal"),
        "token_limit": "unlimited",
        "llm": llm_health,
        "voice": voice.capabilities(),
        "clients": hub.summary(),
        "context": context_mgr.stats("default"),
        "stopped": safety.stop_requested,
        "pending_approvals": len(safety.pending),
        "virtual_display": not agent.has_real_display(),
    }


@app.get("/api/hardware")
async def api_hardware() -> dict[str, Any]:
    return {"hardware": detect_hardware(), "catalog": MODEL_CATALOG}


@app.get("/api/settings")
async def api_get_settings() -> dict[str, Any]:
    return db.get_settings()


@app.patch("/api/settings")
async def api_update_settings(patch: dict[str, Any]) -> dict[str, Any]:
    updated = db.update_settings(patch)
    await hub.broadcast({"type": "settings_updated", "settings": updated})
    return updated


@app.get("/api/sessions")
async def api_sessions() -> dict[str, Any]:
    return {"sessions": db.list_sessions()}


@app.post("/api/sessions")
async def api_create_session(payload: dict[str, str] | None = None) -> dict[str, Any]:
    title = (payload or {}).get("title") or "New Chat"
    return db.create_session(title)


@app.get("/api/messages")
async def api_messages(session_id: str = "default", limit: int = 200) -> dict[str, Any]:
    return {
        "messages": db.get_messages(session_id, limit=limit),
        "context": context_mgr.stats(session_id),
    }


@app.delete("/api/messages")
async def api_clear_messages(session_id: str = "default") -> dict[str, Any]:
    db.clear_session_messages(session_id)
    await hub.broadcast({"type": "chat_cleared", "session_id": session_id})
    return {"ok": True}


@app.post("/api/chat")
async def api_chat(req: ChatRequest) -> dict[str, Any]:
    started = time.perf_counter()
    safety.clear_stop()
    user_text = req.text.strip()
    if not user_text and not req.image_b64:
        raise HTTPException(status_code=400, detail="Empty prompt")

    settings = db.get_settings()
    user_msg = db.add_message(
        req.session_id,
        "user",
        user_text or "[Image attached]",
        source=req.source,
        device=req.device,
        metadata={"has_image": bool(req.image_b64)},
    )
    await hub.broadcast({"type": "message_created", "message": user_msg})

    # 1) Fast deterministic router (<50ms, 0 LLM wait!)
    if not req.image_b64 and not req.attach_screen:
        intent = route_intent(user_text, workflows=db.list_workflows())
        if intent:
            res = await _execute_action(intent.kind, intent.args, device=req.device, session_id=req.session_id)
            latency_ms = round((time.perf_counter() - started) * 1000)
            asst_msg = db.add_message(
                req.session_id,
                "assistant",
                res["reply"],
                source="fast_router",
                device=req.device,
                metadata={
                    "intent": intent.kind,
                    "latency_ms": latency_ms,
                    "open_view": res.get("open_view"),
                    "open_url": res.get("open_url"),
                },
            )
            await hub.broadcast({"type": "message_created", "message": asst_msg})
            return {"user_message": user_msg, "assistant_message": asst_msg, "latency_ms": latency_ms, "mode": "fast_router"}

    # 2) Unlimited local LLM / Vision model loop with infinite rolling context
    image_b64 = req.image_b64
    extra_sys = ""
    if req.attach_screen and not image_b64:
        active_title = agent.active_window_title()
        if settings.get("exclude_password_managers", True) and is_sensitive_window(active_title):
            return {
                "user_message": user_msg,
                "assistant_message": db.add_message(
                    req.session_id,
                    "assistant",
                    f"Paused screen capture for your privacy because **`{active_title}`** looks like a password manager or security prompt.",
                    source="safety_gate",
                    device=req.device,
                ),
                "latency_ms": round((time.perf_counter() - started) * 1000),
                "mode": "privacy_paused",
            }
        cap = agent.capture_screen(with_som=settings.get("show_som_badges", True))
        image_b64 = cap["image_b64"]
        el_desc = ", ".join(f"[{e['id']}] {e['label']}" for e in cap["elements"][:25])
        extra_sys = f"Attached screen ({cap['width']}x{cap['height']}) has Set-of-Mark controls: {el_desc}"

    ctx = context_mgr.build_prompt_window(req.session_id, user_text, max_active=int(settings.get("max_context_messages", 24)))
    llm_res = await llm.chat(user_text or "Describe what you see and suggest the best next action.", ctx, settings, image_b64=image_b64, extra_system=extra_sys)

    reply_text = llm_res["reply"]
    action = llm_res.get("action")
    action_result = None
    if action and isinstance(action, dict) and action.get("type") not in (None, "none"):
        action_result = await _execute_action(action["type"], action.get("args", {}), device=req.device, session_id=req.session_id)
        if action_result and action_result.get("reply"):
            reply_text = f"{reply_text}\n\n{action_result['reply']}"

    latency_ms = round((time.perf_counter() - started) * 1000)
    _runtime_state["metrics"].append({"ts": time.time(), "mode": llm_res.get("provider"), "model": llm_res.get("model"), "latency_ms": latency_ms})
    if len(_runtime_state["metrics"]) > 100:
        _runtime_state["metrics"] = _runtime_state["metrics"][-100:]
    asst_msg = db.add_message(
        req.session_id,
        "assistant",
        reply_text,
        source=llm_res.get("provider", "local"),
        device=req.device,
        metadata={
            "model": llm_res.get("model"),
            "offline": llm_res.get("offline", False),
            "latency_ms": latency_ms,
            "compacted_now": ctx.get("compacted_now", 0),
            "action": action,
        },
    )
    await hub.broadcast({"type": "message_created", "message": asst_msg})
    return {
        "user_message": user_msg,
        "assistant_message": asst_msg,
        "latency_ms": latency_ms,
        "context": context_mgr.stats(req.session_id),
        "mode": llm_res.get("provider"),
    }


@app.post("/api/intent/partial")
async def api_intent_partial(payload: dict[str, Any]) -> dict[str, Any]:
    """Evaluate a streaming partial transcript; execute immediately ONLY if safe & reversible."""
    from backend.intent_router import evaluate_partial_intent

    text = str(payload.get("text", "")).strip()
    device = str(payload.get("device", "pc"))
    t0 = time.perf_counter()
    intent = evaluate_partial_intent(text)
    if intent is None:
        return {"fired": False, "reason": "not_safe_or_incomplete", "latency_ms": round((time.perf_counter() - t0) * 1000, 1)}
    if intent.kind == "stop":
        agent_loop.cancel()
        res = safety.trigger_stop("Voice mid-sentence Stop")
        await hub.broadcast({"type": "stopped", **res})
        return {"fired": True, "kind": "stop", "reply": "Stopped.", "latency_ms": round((time.perf_counter() - t0) * 1000, 1)}
    res = await _execute_action(intent.kind, intent.args, device=device)
    return {
        "fired": True,
        "kind": intent.kind,
        "matched_rule": intent.matched_rule,
        "reply": res.get("reply", ""),
        "ok": res.get("ok", True),
        "latency_ms": round((time.perf_counter() - t0) * 1000, 1),
    }


@app.post("/api/stop")
async def api_stop() -> dict[str, Any]:
    agent_loop.cancel()
    res = safety.trigger_stop("Emergency Stop")
    await hub.broadcast({"type": "stopped", **res})
    return res


@app.get("/api/agent/status")
async def api_agent_status() -> dict[str, Any]:
    return {"agent": agent_loop.state.to_public(), "live_watch": bool(_runtime_state.get("live_watch"))}


@app.post("/api/agent/run")
async def api_agent_run(payload: dict[str, Any]) -> dict[str, Any]:
    goal = str(payload.get("goal", "")).strip()
    if not goal:
        raise HTTPException(status_code=400, detail="Missing goal")
    settings = db.get_settings()
    safety.clear_stop()
    max_steps = int(payload.get("max_steps") or settings.get("max_agent_steps", 12))
    device = str(payload.get("device", "pc"))

    db.add_message("default", "user", f"[Auto Task] {goal}", source="agent_goal", device=device)
    await hub.broadcast({"type": "message_created", "message": db.get_messages("default", limit=1)[-1]})

    async def _plan(prompt_text: str, img_b64: str, _hist: list[dict[str, Any]], _steer: list[str]) -> dict[str, Any]:
        return await llm.plan_step(prompt_text, img_b64, db.get_settings())

    async def _exec(act_type: str, act_args: dict[str, Any]) -> dict[str, Any]:
        return await _execute_action(act_type, act_args, device=device)

    def _privacy_check() -> str | None:
        if not db.get_settings().get("exclude_password_managers", True):
            return None
        title = agent.active_window_title()
        return title if is_sensitive_window(title) else None

    st = await agent_loop.start(
        goal=goal,
        max_steps=max_steps,
        capture_fn=lambda: agent.capture_screen(with_som=bool(db.get_settings().get("show_som_badges", True))),
        plan_fn=_plan,
        execute_fn=_exec,
        is_stopped_fn=lambda: safety.stop_requested,
        broadcast_fn=hub.broadcast,
        check_privacy_fn=_privacy_check,
    )
    return {"ok": True, "agent": st.to_public()}


@app.post("/api/agent/steer")
async def api_agent_steer(payload: dict[str, str]) -> dict[str, Any]:
    text = (payload.get("text") or "").strip()
    res = agent_loop.steer(text)
    if res.get("ok"):
        await hub.broadcast({"type": "agent_steered", "text": text, "agent": agent_loop.state.to_public()})
    return res


@app.get("/api/approvals")
async def api_list_approvals() -> dict[str, Any]:
    return {"approvals": safety.list_pending()}


@app.post("/api/approvals/{approval_id}")
async def api_decide_approval(approval_id: str, body: ApprovalDecision) -> dict[str, Any]:
    ok = safety.resolve(approval_id, body.decision)
    if not ok:
        raise HTTPException(status_code=404, detail="Approval request not found or expired")
    await hub.broadcast({"type": "approval_resolved", "id": approval_id, "decision": body.decision})
    return {"ok": True, "decision": body.decision}


# --- Screen & Overlay ---
@app.get("/api/screen/capture")
async def api_capture_screen(som: bool = Query(default=True)) -> dict[str, Any]:
    cap = agent.capture_screen(with_som=som)
    return cap


async def _live_watch_worker(fps: float = 1.0) -> None:
    """Change-gated continuous screen watcher (~1 fps, skips unchanged frames to keep 8GB CPUs light)."""
    interval = max(0.5, min(3.0, 1.0 / max(0.3, fps)))
    prev_b64: str | None = None
    try:
        while _runtime_state.get("live_watch"):
            settings = db.get_settings()
            if settings.get("exclude_password_managers", True) and is_sensitive_window(agent.active_window_title()):
                await asyncio.sleep(interval)
                continue
            cap = agent.capture_screen(with_som=False)
            diff = frame_diff_ratio(prev_b64, cap["image_b64"])
            if prev_b64 is None or diff >= 0.008:
                prev_b64 = cap["image_b64"]
                await hub.broadcast({"type": "screen_updated", "capture": cap, "live_watch": True, "diff": diff})
            await asyncio.sleep(interval)
    except asyncio.CancelledError:
        pass
    finally:
        _runtime_state["live_watch"] = False
        await hub.broadcast({"type": "live_watch_status", "enabled": False})


@app.post("/api/screen/watch")
async def api_screen_watch(payload: dict[str, Any]) -> dict[str, Any]:
    global _live_watch_task
    enabled = bool(payload.get("enabled", False))
    fps = float(payload.get("fps", db.get_settings().get("capture_fps", 1.0)))
    if enabled:
        _runtime_state["live_watch"] = True
        if _live_watch_task is None or _live_watch_task.done():
            _live_watch_task = asyncio.create_task(_live_watch_worker(fps=fps))
        await hub.broadcast({"type": "live_watch_status", "enabled": True, "fps": fps})
    else:
        _runtime_state["live_watch"] = False
        if _live_watch_task and not _live_watch_task.done():
            _live_watch_task.cancel()
        await hub.broadcast({"type": "live_watch_status", "enabled": False})
    return {"ok": True, "enabled": bool(_runtime_state["live_watch"])}


@app.get("/api/screen/annotations")
async def api_get_annotations() -> dict[str, Any]:
    return {"annotations": [a.to_dict() for a in agent.annotations]}


@app.post("/api/screen/annotations")
async def api_add_annotation(req: AnnotationRequest) -> dict[str, Any]:
    ann = agent.add_annotation(req.kind, req.x, req.y, req.region, req.text, req.color, x2=req.x2, y2=req.y2)
    await hub.broadcast({"type": "annotations_updated", "annotations": [a.to_dict() for a in agent.annotations]})
    return ann


@app.delete("/api/screen/annotations")
async def api_clear_annotations() -> dict[str, Any]:
    agent.clear_annotations()
    await hub.broadcast({"type": "annotations_updated", "annotations": []})
    return {"ok": True}


# --- Models (Ollama Pull Streaming) ---
@app.post("/api/models/pull")
async def api_pull_model(payload: dict[str, str]) -> StreamingResponse:
    model_name = payload.get("model", "").strip()
    if not model_name or not re.match(r"^[a-zA-Z0-9_.:/\-]+$", model_name):
        raise HTTPException(status_code=400, detail="Invalid model name")
    settings = db.get_settings()
    ollama_url = settings.get("ollama_url", "http://127.0.0.1:11434")

    async def gen() -> Any:
        async for ev in llm.pull_ollama_model(model_name, ollama_url):
            yield f"data: {json.dumps(ev)}\n\n"

    return StreamingResponse(gen(), media_type="text/event-stream")


# --- Mobile Phone Pairing & Android ADB ---
@app.get("/api/pairing")
async def api_pairing() -> dict[str, Any]:
    return {**get_pairing_info(PORT), "devices": db.list_devices(), "live_clients": hub.summary()}


@app.get("/api/android/devices")
async def api_android_devices() -> dict[str, Any]:
    return await android.list_devices()


@app.get("/api/metrics")
async def api_metrics() -> dict[str, Any]:
    entries = _runtime_state["metrics"]
    avg_ms = round(sum(e["latency_ms"] for e in entries) / len(entries), 1) if entries else 0.0
    return {"count": len(entries), "avg_latency_ms": avg_ms, "recent": entries[-20:]}


@app.post("/api/android/pair")
async def api_android_pair(req: ADBPairRequest) -> dict[str, Any]:
    if req.pairing_code:
        return await android.pair_wireless(req.host_port, req.pairing_code, alias=req.alias)
    return await android.connect_wireless(req.host_port, alias=req.alias)


@app.get("/api/android/screen")
async def api_android_screen(serial: str | None = None) -> dict[str, Any]:
    return await android.capture_phone(serial=serial)


@app.post("/api/android/action")
async def api_android_action(req: ADBActionRequest) -> dict[str, Any]:
    if req.action == "tap":
        return await android.tap(req.x, req.y, serial=req.serial)
    if req.action == "tap_label":
        return await android.tap_label(req.label, serial=req.serial)
    if req.action == "swipe":
        if req.x == 0 and req.y == 0 and req.x2 == 0 and req.y2 == 0:
            return await android.swipe_direction(req.direction, serial=req.serial)
        return await android.swipe(req.x, req.y, req.x2, req.y2, serial=req.serial)
    if req.action == "launch":
        return await android.launch_app(req.app, serial=req.serial)
    if req.action == "type":
        return await android.type_text(req.text, serial=req.serial)
    if req.action == "key":
        return await android.press_key(req.key or "KEYCODE_HOME", serial=req.serial)
    raise HTTPException(status_code=400, detail="Unsupported Android action")


# --- Voice Endpoints ---
@app.get("/api/voice/status")
async def api_voice_status() -> dict[str, Any]:
    return voice.capabilities()


@app.post("/api/voice/transcribe")
async def api_voice_transcribe(file: UploadFile = File(...), language: str = Form("auto")) -> dict[str, Any]:
    settings = db.get_settings()
    data = await file.read()
    suffix = Path(file.filename or "audio.webm").suffix or ".webm"
    return voice.transcribe_bytes(data, suffix=suffix, model_name=settings.get("whisper_model", "base"), language=language)


@app.post("/api/voice/speak")
async def api_voice_speak(payload: dict[str, str]) -> Response:
    text = (payload.get("text") or "").strip()
    if not text:
        raise HTTPException(status_code=400, detail="Empty text")
    settings = db.get_settings()
    wav, engine = voice.synthesize_wav(text, voice=settings.get("tts_voice", "af_heart"))
    if wav is None:
        return JSONResponse({"ok": False, "engine": "browser", "text": text})
    return Response(content=wav, media_type="audio/wav", headers={"X-Voice-Engine": engine})


# --- Photo / Phone Camera Upload ---
@app.post("/api/upload/image")
async def api_upload_image(file: UploadFile = File(...)) -> dict[str, Any]:
    content = await file.read()
    if len(content) > 15 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="Image too large (max 15 MB)")
    safe_name = f"{uuid.uuid4().hex[:8]}_{Path(file.filename or 'snap.png').name}"
    out_path = UPLOADS_DIR / safe_name
    out_path.write_bytes(content)
    mime = file.content_type or "image/png"
    b64 = f"data:{mime};base64,{base64.b64encode(content).decode('ascii')}"
    return {"ok": True, "filename": safe_name, "image_b64": b64}


# --- Notes, Tasks, Memories, Workflows, Audit ---
@app.get("/api/notes")
async def api_list_notes() -> dict[str, Any]:
    return {"notes": db.list_notes()}


@app.post("/api/notes")
async def api_add_note(req: NoteCreate) -> dict[str, Any]:
    n = db.add_note(req.title, req.body, req.pinned)
    await hub.broadcast({"type": "notes_updated"})
    return n


@app.delete("/api/notes/{note_id}")
async def api_del_note(note_id: str) -> dict[str, Any]:
    return {"ok": db.delete_note(note_id)}


@app.get("/api/tasks")
async def api_list_tasks() -> dict[str, Any]:
    return {"tasks": db.list_tasks(include_done=True)}


@app.post("/api/tasks")
async def api_add_task(req: TaskCreate) -> dict[str, Any]:
    t = db.add_task(req.title, req.due_text, req.priority)
    await hub.broadcast({"type": "tasks_updated"})
    return t


@app.post("/api/tasks/{task_id}/toggle")
async def api_toggle_task(task_id: str) -> dict[str, Any]:
    t = db.toggle_task(task_id)
    if not t:
        raise HTTPException(status_code=404, detail="Task not found")
    await hub.broadcast({"type": "tasks_updated"})
    return t


@app.delete("/api/tasks/{task_id}")
async def api_del_task(task_id: str) -> dict[str, Any]:
    return {"ok": db.delete_task(task_id)}


@app.get("/api/memories")
async def api_list_memories(q: str = "") -> dict[str, Any]:
    return {"memories": db.list_memories(query=q), "context": context_mgr.stats("default")}


@app.post("/api/memories")
async def api_add_memory(req: MemoryCreate) -> dict[str, Any]:
    m = db.add_memory(req.content, req.category, req.importance)
    await hub.broadcast({"type": "memory_updated"})
    return m


@app.delete("/api/memories/{memory_id}")
async def api_del_memory(memory_id: str) -> dict[str, Any]:
    return {"ok": db.delete_memory(memory_id)}


@app.get("/api/workflows")
async def api_list_workflows() -> dict[str, Any]:
    return {"workflows": db.list_workflows()}


@app.post("/api/workflows")
async def api_save_workflow(req: WorkflowSave) -> dict[str, Any]:
    wf = db.save_workflow(req.name, req.trigger_phrase, req.steps, req.description, req.variables, req.id)
    await hub.broadcast({"type": "workflows_updated"})
    return wf


@app.delete("/api/workflows/{workflow_id}")
async def api_del_workflow(workflow_id: str) -> dict[str, Any]:
    return {"ok": db.delete_workflow(workflow_id)}


@app.post("/api/workflows/{workflow_id}/run")
async def api_run_workflow(workflow_id: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
    vars_map = (payload or {}).get("variables", {})
    res = await _execute_action("workflow", {"workflow_id": workflow_id, "variables": vars_map}, device="pc")
    msg = db.add_message("default", "assistant", res["reply"], source="workflow", device="pc")
    await hub.broadcast({"type": "message_created", "message": msg})
    return res


@app.get("/api/audit")
async def api_audit() -> dict[str, Any]:
    return {"audit": db.list_audit()}


# --- WebSocket Hub ---
@app.websocket("/ws")
async def ws_endpoint(ws: WebSocket, device: str = "pc", name: str = "") -> None:
    await hub.connect(ws, device=device)
    if name:
        db.register_device(f"{device}_{re.sub(r'[^a-zA-Z0-9]', '_', name)[:18]}", name, device, "websocket")
    await ws.send_text(json.dumps({
        "type": "hello",
        "version": __version__,
        "clients": hub.summary(),
        "annotations": [a.to_dict() for a in agent.annotations],
        "approvals": safety.list_pending(),
        "settings": db.get_settings(),
    }))
    try:
        while True:
            raw = await ws.receive_text()
            try:
                data = json.loads(raw)
            except Exception:
                continue
            kind = data.get("type")
            if kind == "ping":
                await ws.send_text(json.dumps({"type": "pong", "ts": time.time()}))
            elif kind == "stop":
                res = safety.trigger_stop("WebSocket Stop")
                await hub.broadcast({"type": "stopped", **res})
            elif kind == "approval":
                if safety.resolve(data.get("id", ""), data.get("decision", "deny")):
                    await hub.broadcast({"type": "approval_resolved", "id": data.get("id"), "decision": data.get("decision")})
            elif kind == "overlay_clear":
                agent.clear_annotations()
                await hub.broadcast({"type": "annotations_updated", "annotations": []})
    except WebSocketDisconnect:
        hub.disconnect(ws)
    except Exception:
        hub.disconnect(ws)


# --- Static PWA Frontend ---
if FRONTEND_DIR.exists():
    app.mount("/css", StaticFiles(directory=str(FRONTEND_DIR / "css")), name="css")
    app.mount("/js", StaticFiles(directory=str(FRONTEND_DIR / "js")), name="js")
    app.mount("/assets", StaticFiles(directory=str(FRONTEND_DIR / "assets")), name="assets")


@app.get("/manifest.json")
async def serve_manifest() -> FileResponse:
    return FileResponse(str(FRONTEND_DIR / "manifest.json"), media_type="application/manifest+json")


@app.get("/sw.js")
async def serve_sw() -> FileResponse:
    return FileResponse(str(FRONTEND_DIR / "sw.js"), media_type="application/javascript", headers={"Service-Worker-Allowed": "/"})


@app.get("/")
async def serve_index() -> FileResponse:
    return FileResponse(str(FRONTEND_DIR / "index.html"))


@app.get("/{full_path:path}")
async def spa_fallback(full_path: str) -> Response:
    if full_path.startswith("api/"):
        raise HTTPException(status_code=404, detail="API endpoint not found")
    candidate = (FRONTEND_DIR / full_path).resolve()
    if candidate.is_file() and str(candidate).startswith(str(FRONTEND_DIR.resolve())):
        return FileResponse(str(candidate))
    return FileResponse(str(FRONTEND_DIR / "index.html"))
