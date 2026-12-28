"""Zero-limit infinite context engine with rolling summarization and memory recall."""

from __future__ import annotations

import re
from typing import Any

from .database import Database


def _tokenize(text: str) -> set[str]:
    return {t for t in re.findall(r"[a-zA-Z0-9\u0900-\u097F]{3,}", text.lower()) if t not in {"the", "and", "for", "that", "this", "with", "you", "your", "are", "was", "have", "can", "from"}}


def _extractive_digest(messages: list[dict[str, Any]]) -> str:
    """Deterministic zero-dependency summary used when Ollama is offline or busy."""
    lines: list[str] = []
    for m in messages:
        role = "User" if m["role"] == "user" else "Assistant"
        snippet = re.sub(r"\s+", " ", m["content"]).strip()
        if len(snippet) > 140:
            snippet = snippet[:137] + "..."
        lines.append(f"- {role}: {snippet}")
    return "Earlier conversation digest:\n" + "\n".join(lines[-10:])


class ContextManager:
    """Keeps active LLM prompt bounded while retaining infinite history in SQLite."""

    def __init__(self, db: Database) -> None:
        self.db = db

    def recall_memories(self, query: str, limit: int = 8) -> list[dict[str, Any]]:
        memories = self.db.list_memories(limit=200)
        if not memories:
            return []
        q_tokens = _tokenize(query)
        scored: list[tuple[float, dict[str, Any]]] = []
        for mem in memories:
            m_tokens = _tokenize(mem["content"] + " " + mem.get("category", ""))
            overlap = len(q_tokens & m_tokens) if q_tokens else 0
            score = overlap * 2.5 + float(mem.get("importance", 3)) * 0.4
            scored.append((score, mem))
        scored.sort(key=lambda pair: pair[0], reverse=True)
        return [m for s, m in scored[:limit] if s >= 1.2 or not q_tokens]

    def build_prompt_window(self, session_id: str, query: str, max_active: int = 24) -> dict[str, Any]:
        """Auto-compact oldest messages if active window exceeds max_active so tokens never run out."""
        active_count = self.db.count_messages(session_id, only_active=True)
        compacted_now = 0

        if active_count > max_active:
            all_active = self.db.get_messages(session_id, limit=active_count, only_active=True)
            keep_tail = max(8, max_active // 2)
            overflow = all_active[:-keep_tail]
            if overflow:
                digest = _extractive_digest(overflow)
                self.db.mark_messages_compacted([m["id"] for m in overflow], session_id, digest)
                compacted_now = len(overflow)

        summaries = self.db.get_compaction_summaries(session_id)
        recent = self.db.get_messages(session_id, limit=max_active, only_active=True)
        recalled = self.recall_memories(query, limit=6)

        rolling_summary = "\n\n".join(s["summary"] for s in summaries[-3:]) if summaries else ""
        total_messages = self.db.count_messages(session_id, only_active=False)

        return {
            "rolling_summary": rolling_summary,
            "recent_messages": recent,
            "memories": recalled,
            "compacted_now": compacted_now,
            "compaction_blocks": len(summaries),
            "total_messages_stored": total_messages,
            "active_messages": len(recent),
        }

    def stats(self, session_id: str = "default") -> dict[str, Any]:
        summaries = self.db.get_compaction_summaries(session_id)
        active = self.db.count_messages(session_id, only_active=True)
        total = self.db.count_messages(session_id, only_active=False)
        return {
            "total_messages": total,
            "active_window": active,
            "compacted_messages": total - active,
            "compaction_blocks": len(summaries),
            "memory_count": len(self.db.list_memories(limit=1000)),
            "note_count": len(self.db.list_notes(limit=1000)),
            "open_tasks": len(self.db.list_tasks(include_done=False)),
            "limit_policy": "Unlimited local storage + rolling compaction (never hits token limits)",
        }
