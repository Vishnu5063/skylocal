"""Safety guardrails, risk classification, approval queue, and emergency stop controller."""

from __future__ import annotations

import asyncio
import re
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

# Patterns that must always pause for explicit human approval (or be blocked outright).
BLOCKED_PATTERNS = [
    r"\brm\s+-rf\s+/\s*($|;|\&)",
    r"\bmkfs\b",
    r"\bdd\s+if=.*of=/dev/",
    r":\(\)\{\s*:\|:&\s*\};:",
    r"\bformat\s+[a-z]:",
]

HIGH_RISK_PATTERNS = [
    r"\brm\s+-",
    r"\bdel\s+/s",
    r"\bsudo\b",
    r"\bshutdown\b|\breboot\b|\bpoweroff\b",
    r"\bcurl\b.*\|\s*(sh|bash)",
    r"\bwget\b.*\|\s*(sh|bash)",
    r"\bgit\s+push\b.*--force",
    r"\bkillall\b|\btaskkill\b",
    r"\bchmod\s+777\b",
]

HIGH_RISK_ACTION_TYPES = {
    "delete_file",
    "send_message",
    "purchase",
    "submit_payment",
    "shell_destructive",
}

MEDIUM_RISK_ACTION_TYPES = {
    "click",
    "type",
    "hotkey",
    "shell",
    "write_file",
    "move_file",
    "android_tap",
    "android_type",
    "android_swipe",
}


PASSWORD_MANAGER_TITLES = (
    "1password",
    "bitwarden",
    "keepass",
    "lastpass",
    "dashlane",
    "samsung pass",
    "windows security",
    "credential",
    "authenticator",
    "authy",
)

SENSITIVE_FIELD_KEYWORDS = (
    "password",
    "passcode",
    "pin ",
    "otp",
    "verification code",
    "card number",
    "cvv",
    "cvc",
    "iban",
    "secret key",
    "api key",
    "signature",
)

HIGH_RISK_LABEL_KEYWORDS = (
    "pay ",
    "pay now",
    "buy ",
    "checkout",
    "place order",
    "delete",
    "remove permanently",
    "send email",
    "send message",
    "sign in",
    "sign document",
    "transfer money",
    "confirm order",
    "quit app",
    "close window",
    "uninstall",
    "factory reset",
)


def is_sensitive_window(title: str) -> bool:
    low = (title or "").lower()
    return any(pm in low for pm in PASSWORD_MANAGER_TITLES)


def sanitize_audit_details(action_type: str, details: dict[str, Any] | None) -> dict[str, Any]:
    """Keep typed text and secrets out of SQLite audit logs (Freefall v0.3.1 privacy rule)."""
    info = dict(details or {})
    if action_type in {"type", "android_type"} and "text" in info:
        raw = str(info.pop("text", ""))
        label = str(info.get("label", "")).lower()
        kind = "sensitive" if any(k in label for k in SENSITIVE_FIELD_KEYWORDS) else "plain"
        info["typed_summary"] = f"{len(raw)} chars ({kind} text redacted from logs)"
    return info


def classify_action_risk(
    action_type: str,
    details: dict[str, Any] | None = None,
    sends_in_session: int = 0,
) -> tuple[str, str]:
    """Return (risk_level, reason) where risk_level in safe|medium|high|blocked."""
    info = details or {}
    cmd = str(info.get("command", "") or info.get("text", "")).strip()

    if action_type == "shell" and cmd:
        for pat in BLOCKED_PATTERNS:
            if re.search(pat, cmd, re.IGNORECASE):
                return "blocked", f"Blocked catastrophic command pattern: {pat}"
        for pat in HIGH_RISK_PATTERNS:
            if re.search(pat, cmd, re.IGNORECASE):
                return "high", "System-level or destructive command requires confirmation"

    if action_type == "hotkey":
        keys_str = "+".join(info.get("keys", [])).lower() if isinstance(info.get("keys"), list) else str(info.get("keys", "")).lower()
        if any(combo in keys_str for combo in ("alt+f4", "ctrl+q", "cmd+q", "ctrl+w", "cmd+w", "ctrl+alt+del")):
            return "high", f"Window-closing or system shortcut ({keys_str}) always asks first"

    if action_type in HIGH_RISK_ACTION_TYPES:
        if action_type == "send_message" and sends_in_session >= 1:
            return "high", "Second message send in this task always requires explicit confirmation"
        return "high", f"High-impact action ({action_type}) always asks before executing"

    # Freefall-inspired: password, OTP, card, and signature fields always pause
    label = str(info.get("label", "")).lower()
    if any(w in label for w in SENSITIVE_FIELD_KEYWORDS):
        return "high", f"Sensitive input field ('{info.get('label')}') always requires confirmation"

    if any(w in label for w in HIGH_RISK_LABEL_KEYWORDS):
        return "high", f"Target control '{info.get('label')}' looks irreversible or sensitive"

    if sends_in_session >= 1 and "send" in label:
        return "high", "Second send action in the same task always requires confirmation"

    if action_type in MEDIUM_RISK_ACTION_TYPES:
        return "medium", f"Interactive action ({action_type})"

    return "safe", "Read-only or reversible guidance action"


def needs_approval(approval_mode: str, risk: str, action_type: str) -> bool:
    """Apply Skydive-style policy: guide | ask | smart."""
    if risk == "blocked":
        return True
    if approval_mode == "guide":
        # In guide mode, only annotations/observation run; real input waits for explicit override
        return action_type not in {"annotate", "pointer", "circle", "note", "clear_overlay", "screenshot", "som_scan", "search", "read", "scroll_preview"}
    if approval_mode == "ask":
        return risk != "safe"
    # smart mode: auto-execute safe actions, pause on high-risk actions, auto-allow simple clicks only if safe
    return risk in {"high", "blocked"}


@dataclass
class PendingApproval:
    id: str
    action_type: str
    summary: str
    risk: str
    reason: str
    details: dict[str, Any]
    preview_b64: str | None = None
    created_at: float = field(default_factory=time.time)
    decision: str | None = None
    event: asyncio.Event = field(default_factory=asyncio.Event)

    def to_public(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "action_type": self.action_type,
            "summary": self.summary,
            "risk": self.risk,
            "reason": self.reason,
            "details": self.details,
            "preview_b64": self.preview_b64,
            "created_at": self.created_at,
        }


class SafetyController:
    """Manages emergency stop state and human-in-the-loop approval promises."""

    def __init__(self) -> None:
        self.stop_requested = False
        self.last_stop_at = 0.0
        self.sends_in_session = 0
        self.pending: dict[str, PendingApproval] = {}
        self.always_allowed_types: set[str] = set()
        self._broadcaster: Callable[[dict[str, Any]], Awaitable[None]] | None = None

    def set_broadcaster(self, fn: Callable[[dict[str, Any]], Awaitable[None]]) -> None:
        self._broadcaster = fn

    def record_send(self) -> None:
        self.sends_in_session += 1

    def trigger_stop(self, reason: str = "User pressed Stop") -> dict[str, Any]:
        self.stop_requested = True
        self.last_stop_at = time.time()
        denied_ids = list(self.pending.keys())
        for pid in denied_ids:
            req = self.pending.pop(pid, None)
            if req:
                req.decision = "deny"
                req.event.set()
        return {"stopped": True, "reason": reason, "cancelled_approvals": len(denied_ids)}

    def clear_stop(self) -> None:
        self.stop_requested = False

    def list_pending(self) -> list[dict[str, Any]]:
        return [p.to_public() for p in self.pending.values()]

    async def request_approval(
        self,
        action_type: str,
        summary: str,
        details: dict[str, Any],
        approval_mode: str = "smart",
        preview_b64: str | None = None,
        timeout_s: float = 120.0,
    ) -> tuple[bool, str]:
        risk, reason = classify_action_risk(action_type, details, sends_in_session=self.sends_in_session)
        if risk == "blocked":
            return False, reason

        if self.stop_requested:
            return False, "Stopped by emergency stop"

        # Session "Always Allow" applies only to medium-risk actions, never high-risk or blocked
        if risk == "medium" and action_type in self.always_allowed_types and approval_mode != "guide":
            return True, "Allowed by session preference"

        if not needs_approval(approval_mode, risk, action_type):
            return True, "Auto-approved under current safety mode"

        pid = f"apr_{uuid.uuid4().hex[:10]}"
        req = PendingApproval(
            id=pid,
            action_type=action_type,
            summary=summary,
            risk=risk,
            reason=reason,
            details=details,
            preview_b64=preview_b64,
        )
        self.pending[pid] = req
        if self._broadcaster:
            await self._broadcaster({"type": "approval_required", "approval": req.to_public()})

        try:
            await asyncio.wait_for(req.event.wait(), timeout=timeout_s)
        except asyncio.TimeoutError:
            self.pending.pop(pid, None)
            if self._broadcaster:
                await self._broadcaster({"type": "approval_resolved", "id": pid, "decision": "timeout"})
            return False, "Approval timed out"

        decision = req.decision or "deny"
        if decision == "always" and risk == "medium":
            self.always_allowed_types.add(action_type)
            return True, "Approved (and always allowed for this session)"
        if decision == "allow":
            return True, "Approved by user"
        return False, "Denied by user"

    def resolve(self, approval_id: str, decision: str) -> bool:
        req = self.pending.pop(approval_id, None)
        if not req:
            return False
        req.decision = decision if decision in {"allow", "deny", "always"} else "deny"
        req.event.set()
        return True
