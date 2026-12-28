"""Autonomous multi-step Skydive-style agent loop: Observe -> Ground -> Plan -> Gate -> Act -> Verify -> Repeat.

Features:
- Mid-task user steering ("actually pick Pine") injected into the very next step.
- Frame change detection (diff ratio) to verify every action actually moved the screen.
- Stall detection (halts cleanly instead of looping forever when an action produces no change twice).
- Supports colored on-screen guidance (pointer, circle, arrow, note) as well as real clicks/typing/hotkeys.
- Emergency Stop cancels the running loop immediately between steps.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import io
import json
import re
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from PIL import Image, ImageChops, ImageStat

AGENT_SYSTEM_PROMPT = """You are SkyLocal Autonomous Agent operating the user's PC (similar to OpenAI Skydive).
You are given a GOAL, the current SCREEN image with numbered Set-of-Mark control badges `[1]`, `[2]`, ..., the list of grounded controls, your RECENT STEPS, and any MID-TASK USER STEERING.

Respond with ONLY one JSON object (no prose around it):
{
  "thought": "brief 1-sentence reasoning about what you see",
  "status": "continue" | "done" | "ask_user",
  "action": {
    "type": "click_element" | "click" | "type" | "hotkey" | "scroll" | "open_url" | "open_app" | "pointer" | "circle" | "arrow" | "note" | "clear_overlay" | "wait" | "none",
    "args": {}
  },
  "speak": "very short spoken status update (max 15 words)"
}

Action arg formats:
- click_element: {"element_id": 4, "label": "optional control name"}
- click: {"x": 640, "y": 360, "label": "description"}  (or normalized 0..1000 if nx/ny given)
- type: {"text": "hello", "label": "target field name"}
- hotkey: {"keys": ["ctrl", "l"], "label": "focus address bar"}
- scroll: {"direction": "down"|"up", "amount": 420}
- open_url: {"url": "https://..."}
- open_app: {"target": "notepad"}
- pointer|circle|note: {"region": "top right"|"center"|..., "x": 0.5, "y": 0.5, "text": "note text", "color": "#4B8DF8"}
- arrow: {"x": 0.2, "y": 0.2, "x2": 0.5, "y2": 0.5, "color": "#4B8DF8", "text": ""}
- clear_overlay: {}
- wait: {"seconds": 1}

Rules:
- Prefer `click_element` with the exact badge number `[N]` over guessing pixel coordinates.
- If the goal is fully achieved on screen, set `"status": "done"` and `"type": "none"`.
- If you need user confirmation, login, or missing info, set `"status": "ask_user"`.
- Never repeat an action that just produced zero screen change twice — try a different control or ask the user.
"""


def compute_frame_thumb(img_b64: str) -> Image.Image:
    clean = img_b64.split(",", 1)[1] if "," in img_b64 else img_b64
    raw = base64.b64decode(clean)
    return Image.open(io.BytesIO(raw)).convert("RGB").resize((64, 36), Image.Resampling.BILINEAR)


def frame_hash(img_b64: str) -> str:
    thumb = compute_frame_thumb(img_b64)
    return hashlib.blake2b(thumb.tobytes(), digest_size=8).hexdigest()


def frame_diff_ratio(prev_b64: str | None, curr_b64: str) -> float:
    """Return 0.0 (identical) .. 1.0 (completely changed) comparing RGB downscaled frames."""
    if not prev_b64:
        return 1.0
    try:
        a = compute_frame_thumb(prev_b64)
        b = compute_frame_thumb(curr_b64)
        diff = ImageChops.difference(a, b)
        means = ImageStat.Stat(diff).mean
        avg = sum(means) / max(1, len(means))
        return round(min(1.0, avg / 255.0), 4)
    except Exception:
        return 1.0


def parse_agent_decision(raw_text: str) -> dict[str, Any]:
    """Extract JSON decision robustly even if a local model wraps it in markdown fences."""
    cleaned = raw_text.strip()
    fence = re.search(r"```(?:json|action)?\s*(\{[\s\S]*?\})\s*```", cleaned, re.IGNORECASE)
    if fence:
        cleaned = fence.group(1)
    else:
        brace = re.search(r"(\{[\s\S]*\})", cleaned)
        if brace:
            cleaned = brace.group(1)
    try:
        data = json.loads(cleaned)
        if isinstance(data, dict):
            return {
                "thought": str(data.get("thought", "")).strip(),
                "status": str(data.get("status", "continue")).lower(),
                "action": data.get("action") if isinstance(data.get("action"), dict) else {"type": "none", "args": {}},
                "speak": str(data.get("speak", "")).strip(),
            }
    except Exception:
        pass
    return {
        "thought": raw_text[:200],
        "status": "ask_user",
        "action": {"type": "none", "args": {}},
        "speak": raw_text[:120],
    }


@dataclass
class AgentRunState:
    run_id: str
    goal: str
    running: bool = False
    status: str = "idle"  # idle | running | done | stopped | stalled | ask_user | error
    step: int = 0
    max_steps: int = 10
    steps_log: list[dict[str, Any]] = field(default_factory=list)
    steering_queue: list[str] = field(default_factory=list)
    started_at: float = 0.0
    ended_at: float = 0.0
    summary: str = ""

    def to_public(self) -> dict[str, Any]:
        lats = [s["latency_ms"] for s in self.steps_log if isinstance(s.get("latency_ms"), (int, float))]
        return {
            "run_id": self.run_id,
            "goal": self.goal,
            "running": self.running,
            "status": self.status,
            "step": self.step,
            "max_steps": self.max_steps,
            "steps_log": self.steps_log[-16:],
            "pending_steering": len(self.steering_queue),
            "avg_step_ms": round(sum(lats) / len(lats)) if lats else 0,
            "elapsed_s": round((self.ended_at or time.time()) - self.started_at, 1) if self.started_at else 0.0,
            "summary": self.summary,
        }


class SkydiveAgentLoop:
    """Runs multi-step Observe -> Plan -> Act -> Verify loops with live steering & stall detection."""

    def __init__(self) -> None:
        self.state = AgentRunState(run_id="", goal="")
        self._task: asyncio.Task[None] | None = None

    def is_running(self) -> bool:
        return bool(self.state.running and self._task and not self._task.done())

    def steer(self, instruction: str) -> dict[str, Any]:
        """Inject live mid-task guidance just like typing to OpenAI Skydive while it works."""
        txt = instruction.strip()
        if not txt:
            return {"ok": False, "reason": "Empty steering note"}
        self.state.steering_queue.append(txt)
        return {"ok": True, "queued": len(self.state.steering_queue), "text": txt}

    def cancel(self) -> None:
        self.state.running = False
        self.state.status = "stopped"
        self.state.ended_at = time.time()
        if self._task and not self._task.done():
            self._task.cancel()

    async def start(
        self,
        goal: str,
        max_steps: int,
        capture_fn: Callable[[], dict[str, Any]],
        plan_fn: Callable[[str, str, list[dict[str, Any]], list[str]], Awaitable[dict[str, Any]]],
        execute_fn: Callable[[str, dict[str, Any]], Awaitable[dict[str, Any]]],
        is_stopped_fn: Callable[[], bool],
        broadcast_fn: Callable[[dict[str, Any]], Awaitable[None]],
        check_privacy_fn: Callable[[], str | None] | None = None,
    ) -> AgentRunState:
        if self.is_running():
            self.cancel()
            await asyncio.sleep(0.05)

        run_id = f"run_{int(time.time() * 1000) % 1000000}"
        self.state = AgentRunState(
            run_id=run_id,
            goal=goal,
            running=True,
            status="running",
            max_steps=max(1, min(20, max_steps)),
            started_at=time.time(),
        )
        await broadcast_fn({"type": "agent_status", "agent": self.state.to_public()})

        self._task = asyncio.create_task(
            self._loop(capture_fn, plan_fn, execute_fn, is_stopped_fn, broadcast_fn, check_privacy_fn)
        )
        return self.state

    async def _loop(
        self,
        capture_fn: Callable[[], dict[str, Any]],
        plan_fn: Callable[[str, str, list[dict[str, Any]], list[str]], Awaitable[dict[str, Any]]],
        execute_fn: Callable[[str, dict[str, Any]], Awaitable[dict[str, Any]]],
        is_stopped_fn: Callable[[], bool],
        broadcast_fn: Callable[[dict[str, Any]], Awaitable[None]],
        check_privacy_fn: Callable[[], str | None] | None,
    ) -> None:
        prev_img: str | None = None
        last_action_sig = ""
        stall_count = 0

        try:
            for step_idx in range(1, self.state.max_steps + 1):
                if is_stopped_fn() or not self.state.running:
                    self.state.status = "stopped"
                    self.state.summary = "Stopped by user."
                    break

                if check_privacy_fn:
                    blocked_title = check_privacy_fn()
                    if blocked_title:
                        self.state.status = "ask_user"
                        self.state.summary = f"Paused for privacy — sensitive window `{blocked_title}` is focused."
                        break

                self.state.step = step_idx
                cap = capture_fn()
                curr_img = cap["image_b64"]
                diff_from_prev = frame_diff_ratio(prev_img, curr_img)
                await broadcast_fn({"type": "screen_updated", "capture": cap})

                # Drain any mid-task steering instructions sent by the user while previous step ran
                steering_notes = list(self.state.steering_queue)
                self.state.steering_queue.clear()

                t0 = time.perf_counter()
                el_list = [f"[{e['id']}] {e['label']}" for e in cap.get("elements", [])[:30]]
                el_summary = ", ".join(el_list) if el_list else "no labeled elements"

                prompt_lines = [
                    f"GOAL: {self.state.goal}",
                    f"STEP: {step_idx}/{self.state.max_steps}",
                    f"SCREEN: {cap['width']}x{cap['height']} (change vs prev: {diff_from_prev:.2%})",
                    f"CONTROLS: {el_summary}",
                ]
                if self.state.steps_log:
                    hist = "; ".join(
                        f"#{s['step']} {s['action_type']} -> {s['result'][:60]}" for s in self.state.steps_log[-5:]
                    )
                    prompt_lines.append(f"RECENT STEPS: {hist}")
                if steering_notes:
                    prompt_lines.append(f"USER STEERING (HIGHEST PRIORITY): {' | '.join(steering_notes)}")

                raw_plan = await plan_fn("\n".join(prompt_lines), curr_img, self.state.steps_log, steering_notes)
                if raw_plan.get("offline"):
                    self.state.status = "ask_user"
                    self.state.summary = (
                        "Autonomous multi-step vision mode needs a local vision model running in Ollama (`qwen3-vl:2b`). "
                        "Start Ollama or run `setup_all_in_one.ps1` — instant local commands still work right now."
                    )
                    break

                decision = parse_agent_decision(raw_plan.get("reply", ""))
                status = decision["status"]
                action = decision["action"]
                action_type = str(action.get("type", "none"))
                args = action.get("args") if isinstance(action.get("args"), dict) else {}

                if status == "done" or action_type == "none":
                    self.state.status = "done" if status == "done" else "ask_user"
                    self.state.summary = decision["speak"] or decision["thought"] or "Task complete."
                    self.state.steps_log.append({
                        "step": step_idx,
                        "thought": decision["thought"],
                        "action_type": action_type,
                        "args": args,
                        "result": self.state.summary,
                        "diff": diff_from_prev,
                        "latency_ms": round((time.perf_counter() - t0) * 1000),
                    })
                    break

                if status == "ask_user":
                    self.state.status = "ask_user"
                    self.state.summary = decision["speak"] or decision["thought"] or "Need your input to continue."
                    break

                if is_stopped_fn() or not self.state.running:
                    self.state.status = "stopped"
                    self.state.summary = "Stopped before executing next step."
                    break

                # Stall detection: identical action repeated with virtually no screen change
                sig = f"{action_type}:{json.dumps(args, sort_keys=True)}"
                if sig == last_action_sig and diff_from_prev < 0.004:
                    stall_count += 1
                    if stall_count >= 2:
                        self.state.status = "stalled"
                        self.state.summary = "Paused — screen did not change after repeating the same action. Please guide me or take over."
                        break
                else:
                    stall_count = 0
                last_action_sig = sig

                if action_type == "wait":
                    await asyncio.sleep(min(5.0, float(args.get("seconds", 1.0))))
                    exec_res = {"ok": True, "reply": "Waited for screen update."}
                elif action_type in {"pointer", "circle", "arrow", "note"}:
                    exec_res = await execute_fn("annotate", {"kind": action_type, **args})
                else:
                    exec_res = await execute_fn(action_type, args)

                latency_ms = round((time.perf_counter() - t0) * 1000)
                step_entry = {
                    "step": step_idx,
                    "thought": decision["thought"],
                    "speak": decision["speak"],
                    "action_type": action_type,
                    "args": args,
                    "result": exec_res.get("reply", ""),
                    "ok": exec_res.get("ok", False),
                    "diff": diff_from_prev,
                    "latency_ms": latency_ms,
                }
                self.state.steps_log.append(step_entry)
                await broadcast_fn({"type": "agent_step", "step": step_entry, "agent": self.state.to_public()})

                if exec_res.get("denied"):
                    self.state.status = "ask_user"
                    self.state.summary = f"Paused at step {step_idx}: {exec_res.get('reply', 'action denied')}"
                    break

                prev_img = curr_img
                await asyncio.sleep(0.14)
            else:
                self.state.status = "ask_user"
                self.state.summary = f"Reached {self.state.max_steps} steps — say 'continue' or steer me to keep going."
        except asyncio.CancelledError:
            self.state.status = "stopped"
            self.state.summary = "Stopped immediately."
        except Exception as exc:
            self.state.status = "error"
            self.state.summary = f"Agent error: {exc}"
        finally:
            self.state.running = False
            self.state.ended_at = time.time()
            await broadcast_fn({"type": "agent_status", "agent": self.state.to_public()})
