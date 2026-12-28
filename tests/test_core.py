"""Automated unit & API tests for SkyLocal core engines."""

from __future__ import annotations

import base64
import tempfile
from pathlib import Path

from fastapi.testclient import TestClient

from backend.android_bridge import parse_bounds, parse_ui_hierarchy_xml
from backend.computer_agent import ComputerAgent
from backend.context_manager import ContextManager
from backend.database import Database
from backend.intent_router import route_intent
from backend.llm_engine import extract_action_block
from backend.main import app
from backend.safety import classify_action_risk, needs_approval
from backend.tools import safe_calculate


def test_intent_router_multilingual_and_workflows():
    assert route_intent("scroll down").kind == "scroll"
    assert route_intent("ruko").kind == "stop"
    assert route_intent("show numbers").kind == "som_scan"
    assert route_intent("click 8").args["element_id"] == 8
    assert route_intent("circle top right").args["region"] == "top right"
    assert route_intent("calc 18% of 2450").kind == "calc"
    assert route_intent("phone screen").kind == "android_screen"
    assert route_intent("phone tap Settings").args["label"] == "Settings"

    wfs = [{"id": "wf1", "trigger_phrase": "research {{topic}}"}]
    matched = route_intent("research local vlm models", workflows=wfs)
    assert matched is not None
    assert matched.kind == "workflow"
    assert matched.args["variables"]["topic"] == "local vlm models"


def test_safety_classifier_and_modes():
    assert classify_action_risk("shell", {"command": "rm -rf /"})[0] == "blocked"
    assert classify_action_risk("shell", {"command": "sudo apt upgrade"})[0] == "high"
    assert classify_action_risk("click", {"label": "Delete permanently"})[0] == "high"
    assert classify_action_risk("click", {"label": "Save Draft"})[0] == "medium"
    assert classify_action_risk("annotate", {"text": "Look here"})[0] == "safe"

    assert needs_approval("guide", "medium", "click") is True
    assert needs_approval("guide", "safe", "annotate") is False
    assert needs_approval("ask", "medium", "click") is True
    assert needs_approval("smart", "medium", "click") is False
    assert needs_approval("smart", "high", "click") is True


def test_safe_calculate():
    assert safe_calculate("18% of 2450") == "441"
    assert safe_calculate("(45 * 8) + 27") == "387"
    assert safe_calculate("2^10") == "1024"


def test_extract_action_block():
    raw = 'Clicking Save Draft now.\n```action\n{"type": "click_element", "args": {"element_id": 8}}\n```'
    reply, action = extract_action_block(raw)
    assert reply == "Clicking Save Draft now."
    assert action == {"type": "click_element", "args": {"element_id": 8}}


def test_infinite_context_compaction():
    with tempfile.TemporaryDirectory() as tmp:
        db = Database(Path(tmp) / "test.db")
        cm = ContextManager(db)
        db.add_memory("User prefers concise voice responses", "preference", 5)
        for i in range(30):
            db.add_message("default", "user" if i % 2 == 0 else "assistant", f"Turn number {i} discussing voice responses")

        win = cm.build_prompt_window("default", "voice responses", max_active=14)
        assert win["compacted_now"] > 0
        assert win["total_messages_stored"] == 30
        assert win["active_messages"] <= 14
        assert "Earlier conversation digest" in win["rolling_summary"]
        assert len(win["memories"]) >= 1


def test_computer_agent_som_and_zoom():
    ag = ComputerAgent()
    cap = ag.capture_screen(with_som=True)
    assert cap["width"] >= 640 and cap["height"] >= 480
    assert len(cap["elements"]) >= 8
    zoom = ag.make_zoom_crop(cap["image_b64"], cap["elements"][0]["center"][0], cap["elements"][0]["center"][1])
    assert len(base64.b64decode(zoom)) > 500
    ann = ag.add_annotation("circle", region="top right", text="Check")
    assert ann["x"] > 0.8 and ann["y"] < 0.3


def test_android_xml_parser():
    sample_xml = """
    <hierarchy rotation="0">
      <node index="0" text="Settings" resource-id="com.android:id/title" class="android.widget.TextView" clickable="true" bounds="[100,200][500,320]" />
      <node index="1" text="" content-desc="Search" class="android.widget.ImageButton" clickable="true" bounds="[800,100][920,220]" />
    </hierarchy>
    """
    assert parse_bounds("[100,200][500,320]") == (100, 200, 500, 320)
    els = parse_ui_hierarchy_xml(sample_xml)
    assert len(els) == 2
    assert els[0]["label"] == "Settings"
    assert els[0]["center"] == [300, 260]
    assert els[1]["label"] == "Search"


def test_api_smoke_endpoints():
    client = TestClient(app)
    r = client.get("/api/health")
    assert r.status_code == 200
    assert r.json()["token_limit"] == "unlimited"

    hw = client.get("/api/hardware")
    assert hw.status_code == 200
    assert len(hw.json()["catalog"]) >= 5

    pair = client.get("/api/pairing")
    assert pair.status_code == 200
    assert "<svg" in pair.json()["qr_svg"]

    chat = client.post("/api/chat", json={"text": "calc (45*8)+27", "source": "text", "device": "pc"})
    assert chat.status_code == 200
    assert "387" in chat.json()["assistant_message"]["content"]

    cap = client.get("/api/screen/capture?som=true")
    assert cap.status_code == 200
    assert len(cap.json()["elements"]) >= 8

    # Note & task CRUD roundtrip
    n = client.post("/api/notes", json={"title": "Test Note", "body": "Hello from test"}).json()
    assert n["id"].startswith("note_")
    client.delete(f"/api/notes/{n['id']}")

    t = client.post("/api/tasks", json={"title": "Test Task"}).json()
    toggled = client.post(f"/api/tasks/{t['id']}/toggle").json()
    assert toggled["done"] == 1
    client.delete(f"/api/tasks/{t['id']}")

    idx = client.get("/")
    assert idx.status_code == 200
    assert "SkyLocal" in idx.text


def test_freefall_safety_and_log_redaction():
    from backend.safety import is_sensitive_window, sanitize_audit_details

    # Sensitive fields & closing hotkeys always pause
    assert classify_action_risk("click", {"label": "Password input"})[0] == "high"
    assert classify_action_risk("click", {"label": "Sign in"})[0] == "high"
    assert classify_action_risk("hotkey", {"keys": ["alt", "f4"]})[0] == "high"
    # Second send always asks even in Smart mode
    assert classify_action_risk("click", {"label": "Send"}, sends_in_session=1)[0] == "high"
    # Password managers auto-blackout check
    assert is_sensitive_window("Bitwarden - Vault") is True
    assert is_sensitive_window("Samsung Pass") is True
    assert is_sensitive_window("Notepad") is False
    # Secret redaction from audit logs
    redacted = sanitize_audit_details("type", {"text": "MySuperSecret123!", "label": "Password"})
    assert "MySuperSecret123!" not in str(redacted)
    assert "sensitive" in redacted["typed_summary"]


def test_s24_tab_s9_fe_and_repeat_routing():
    from backend.android_bridge import infer_friendly_alias

    assert infer_friendly_alias("SM-S921B") == "s24"
    assert infer_friendly_alias("SM-X510") == "tab"
    assert infer_friendly_alias("SM-X516B") == "tab"

    assert route_intent("again").kind == "repeat_last"
    assert route_intent("next tab").kind == "hotkey"
    assert route_intent("s24 screen").args["device"] == "s24"
    assert route_intent("tab s9 fe screen").args["device"] == "tab"
    assert route_intent("open youtube on tab").args == {"app": "youtube", "device": "tab"}
    assert route_intent("tap Settings on s24").args == {"label": "Settings", "device": "s24"}
    assert route_intent("swipe down on tab").args == {"direction": "down", "device": "tab"}
    assert route_intent("tab back").args["device"] == "tab"


def test_skydive_agent_loop_steering_and_stall():
    import asyncio
    from PIL import Image
    from backend.agent_loop import SkydiveAgentLoop, frame_diff_ratio, parse_agent_decision
    from backend.computer_agent import _img_to_b64

    red = _img_to_b64(Image.new("RGB", (64, 64), (220, 40, 40)))
    blue = _img_to_b64(Image.new("RGB", (64, 64), (40, 80, 220)))
    assert frame_diff_ratio(red, red) == 0.0
    assert frame_diff_ratio(red, blue) > 0.1

    dec = parse_agent_decision('```json\n{"thought":"click ok","status":"continue","action":{"type":"click_element","args":{"element_id":2}},"speak":"Clicking OK"}\n```')
    assert dec["status"] == "continue"
    assert dec["action"]["args"]["element_id"] == 2

    async def _run_scenarios():
        loop = SkydiveAgentLoop()
        seen_prompts: list[str] = []
        frames = [red, blue, blue]
        plans = [
            '{"thought":"click Cedar","status":"continue","action":{"type":"click_element","args":{"element_id":3}},"speak":"Clicking Cedar"}',
            '{"thought":"saw steering","status":"done","action":{"type":"none","args":{}},"speak":"Picked Pine instead!"}',
        ]
        idx = {"n": 0}

        def _cap():
            i = min(idx["n"], len(frames) - 1)
            return {"width": 1280, "height": 720, "image_b64": frames[i], "elements": [{"id": 3, "label": "Cedar"}]}

        async def _plan(prompt_text, _img, _hist, _steer):
            seen_prompts.append(prompt_text)
            reply = plans[min(idx["n"], len(plans) - 1)]
            idx["n"] += 1
            return {"reply": reply, "offline": False}

        async def _exec(act_type, act_args):
            loop.steer("actually pick Pine")
            return {"ok": True, "reply": f"did {act_type}"}

        events: list[dict] = []

        async def _bc(ev):
            events.append(ev)

        await loop.start("Pick supplier", 5, _cap, _plan, _exec, lambda: False, _bc)
        await loop._task
        assert loop.state.status == "done"
        assert any("actually pick Pine" in p for p in seen_prompts)

        # Stall detection: identical frame + identical action twice -> stalled
        stall_loop = SkydiveAgentLoop()

        async def _same_plan(*_args):
            return {"reply": '{"thought":"retry","status":"continue","action":{"type":"scroll","args":{"direction":"down"}},"speak":"scroll"}', "offline": False}

        async def _noop_exec(*_args):
            return {"ok": True, "reply": "ok"}

        await stall_loop.start("Scroll forever", 6, lambda: {"width": 64, "height": 64, "image_b64": red, "elements": []}, _same_plan, _noop_exec, lambda: False, _bc)
        await stall_loop._task
        assert stall_loop.state.status == "stalled"

    asyncio.run(_run_scenarios())

    # Arrow annotation + agent status API check
    client = TestClient(app)
    ar = client.post("/api/screen/annotations", json={"kind": "arrow", "x": 0.2, "y": 0.2, "x2": 0.7, "y2": 0.6, "color": "#2ea075"})
    assert ar.status_code == 200
    assert ar.json()["x2"] == 0.7
    client.delete("/api/screen/annotations")
    st = client.get("/api/agent/status")
    assert st.status_code == 200
    assert "agent" in st.json()


def test_skydive_speculative_mute_and_annotations():
    from backend.intent_router import evaluate_partial_intent

    # Safe speculative partials fire immediately
    assert evaluate_partial_intent("stop").kind == "stop"
    assert evaluate_partial_intent("scroll down").kind == "scroll"
    assert evaluate_partial_intent("arrow to top right").args["kind"] == "arrow"
    assert evaluate_partial_intent("mute mic").args["muted"] is True
    assert evaluate_partial_intent("unmute mic").args["muted"] is False
    assert evaluate_partial_intent("open youtube").kind == "open_url"

    # Unsafe / incomplete / compound partials NEVER fire early
    assert evaluate_partial_intent("run rm -rf") is None
    assert evaluate_partial_intent("note buy milk") is None
    assert evaluate_partial_intent("click 4") is None
    assert evaluate_partial_intent("open youtube and search lofi") is None
    assert evaluate_partial_intent("open youtube and") is None

    # End-to-end FastAPI test for /api/intent/partial
    client = TestClient(app)
    r_unsafe = client.post("/api/intent/partial", json={"text": "note secret"})
    assert r_unsafe.status_code == 200 and r_unsafe.json()["fired"] is False

    r_mute = client.post("/api/intent/partial", json={"text": "mute mic"})
    assert r_mute.status_code == 200 and r_mute.json()["fired"] is True and r_mute.json()["kind"] == "mute_mic"
    assert r_mute.json()["latency_ms"] < 200

    r_arrow = client.post("/api/intent/partial", json={"text": "arrow to top right"})
    assert r_arrow.status_code == 200 and r_arrow.json()["fired"] is True
    client.delete("/api/screen/annotations")
    client.post("/api/intent/partial", json={"text": "unmute mic"})
    # Verify agent state exposes avg_step_ms
    st = client.get("/api/agent/status").json()
    assert "avg_step_ms" in st["agent"]
