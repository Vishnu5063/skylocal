"""Persistent SQLite storage for SkyLocal — infinite memory, sessions, tasks, workflows, audit log."""

from __future__ import annotations

import json
import sqlite3
import threading
import time
import uuid
from pathlib import Path
from typing import Any

from .config import DB_PATH, DEFAULT_SETTINGS


def _now() -> float:
    return time.time()


def _uid(prefix: str = "id") -> str:
    return f"{prefix}_{uuid.uuid4().hex[:12]}"


class Database:
    """Thread-safe SQLite wrapper using WAL mode for concurrent PC + Mobile access."""

    def __init__(self, db_path: Path = DB_PATH) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL;")
        self._conn.execute("PRAGMA foreign_keys=ON;")
        self._init_schema()
        self._seed_defaults()

    def _init_schema(self) -> None:
        with self._lock, self._conn:
            self._conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value_json TEXT NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS messages (
                    id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    source TEXT DEFAULT 'text',
                    device TEXT DEFAULT 'pc',
                    metadata_json TEXT DEFAULT '{}',
                    compacted INTEGER DEFAULT 0,
                    created_at REAL NOT NULL,
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS compaction_summaries (
                    id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    message_count INTEGER NOT NULL,
                    created_at REAL NOT NULL,
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS memories (
                    id TEXT PRIMARY KEY,
                    category TEXT DEFAULT 'fact',
                    content TEXT NOT NULL,
                    importance INTEGER DEFAULT 3,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS notes (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    body TEXT NOT NULL,
                    pinned INTEGER DEFAULT 0,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    due_text TEXT DEFAULT '',
                    priority TEXT DEFAULT 'normal',
                    done INTEGER DEFAULT 0,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS workflows (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    trigger_phrase TEXT NOT NULL,
                    description TEXT DEFAULT '',
                    steps_json TEXT NOT NULL,
                    variables_json TEXT DEFAULT '[]',
                    run_count INTEGER DEFAULT 0,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS audit_log (
                    id TEXT PRIMARY KEY,
                    action_type TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    risk TEXT NOT NULL,
                    status TEXT NOT NULL,
                    device TEXT DEFAULT 'pc',
                    details_json TEXT DEFAULT '{}',
                    created_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS paired_devices (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    platform TEXT NOT NULL,
                    transport TEXT NOT NULL,
                    last_seen REAL NOT NULL,
                    meta_json TEXT DEFAULT '{}'
                );
                """
            )

    def _seed_defaults(self) -> None:
        with self._lock, self._conn:
            row = self._conn.execute("SELECT COUNT(*) FROM sessions").fetchone()
            if row[0] == 0:
                now = _now()
                self._conn.execute(
                    "INSERT INTO sessions (id, title, created_at, updated_at) VALUES (?, ?, ?, ?)",
                    ("default", "Personal Assistant", now, now),
                )
            row = self._conn.execute("SELECT COUNT(*) FROM workflows").fetchone()
            if row[0] == 0:
                now = _now()
                starters = [
                    (
                        "wf_morning_brief",
                        "Morning Brief",
                        "morning brief",
                        "Summarizes pending tasks, recent notes, system health, and checks latest headlines.",
                        json.dumps([
                            {"cmd": "system status", "desc": "Check PC RAM, CPU, and disk health"},
                            {"cmd": "list tasks", "desc": "Show open personal tasks"},
                            {"cmd": "list notes", "desc": "Read recent quick notes"},
                        ]),
                        json.dumps([]),
                    ),
                    (
                        "wf_research_topic",
                        "Quick Web Research",
                        "research {{topic}}",
                        "Searches the web with zero API keys and saves a concise note with the findings.",
                        json.dumps([
                            {"cmd": "search {{topic}}", "desc": "Search DuckDuckGo for {{topic}}"},
                            {"cmd": "note Research: {{topic}} — review results above", "desc": "Save research bookmark"},
                        ]),
                        json.dumps(["topic"]),
                    ),
                    (
                        "wf_screen_guide",
                        "Inspect & Number Screen",
                        "inspect screen",
                        "Captures the active display and stamps Set-of-Mark numbered badges on controls for 90%+ click accuracy.",
                        json.dumps([
                            {"cmd": "show numbers", "desc": "Detect and number clickable controls"},
                        ]),
                        json.dumps([]),
                    ),
                ]
                for wid, name, trigger, desc, steps, vars_json in starters:
                    self._conn.execute(
                        """INSERT INTO workflows
                           (id, name, trigger_phrase, description, steps_json, variables_json, run_count, created_at, updated_at)
                           VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)""",
                        (wid, name, trigger, desc, steps, vars_json, now, now),
                    )

    # --- Settings ---
    def get_settings(self) -> dict[str, Any]:
        merged = dict(DEFAULT_SETTINGS)
        with self._lock:
            rows = self._conn.execute("SELECT key, value_json FROM settings").fetchall()
            for r in rows:
                try:
                    merged[r["key"]] = json.loads(r["value_json"])
                except Exception:
                    pass
        return merged

    def update_settings(self, patch: dict[str, Any]) -> dict[str, Any]:
        now = _now()
        with self._lock, self._conn:
            for k, v in patch.items():
                if k in DEFAULT_SETTINGS:
                    self._conn.execute(
                        """INSERT INTO settings (key, value_json, updated_at)
                           VALUES (?, ?, ?)
                           ON CONFLICT(key) DO UPDATE SET value_json=excluded.value_json, updated_at=excluded.updated_at""",
                        (k, json.dumps(v), now),
                    )
        return self.get_settings()

    # --- Sessions & Messages ---
    def list_sessions(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                """SELECT s.*, (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS message_count
                   FROM sessions s ORDER BY s.updated_at DESC"""
            ).fetchall()
            return [dict(r) for r in rows]

    def create_session(self, title: str = "New Chat") -> dict[str, Any]:
        sid = _uid("sess")
        now = _now()
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO sessions (id, title, created_at, updated_at) VALUES (?, ?, ?, ?)",
                (sid, title, now, now),
            )
        return {"id": sid, "title": title, "created_at": now, "updated_at": now, "message_count": 0}

    def add_message(
        self,
        session_id: str,
        role: str,
        content: str,
        source: str = "text",
        device: str = "pc",
        metadata: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        mid = _uid("msg")
        now = _now()
        meta = metadata or {}
        with self._lock, self._conn:
            exists = self._conn.execute("SELECT 1 FROM sessions WHERE id = ?", (session_id,)).fetchone()
            if not exists:
                self._conn.execute(
                    "INSERT INTO sessions (id, title, created_at, updated_at) VALUES (?, ?, ?, ?)",
                    (session_id, "Personal Assistant", now, now),
                )
            self._conn.execute(
                """INSERT INTO messages (id, session_id, role, content, source, device, metadata_json, compacted, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?)""",
                (mid, session_id, role, content, source, device, json.dumps(meta), now),
            )
            self._conn.execute("UPDATE sessions SET updated_at = ? WHERE id = ?", (now, session_id))
        return {
            "id": mid,
            "session_id": session_id,
            "role": role,
            "content": content,
            "source": source,
            "device": device,
            "metadata": meta,
            "compacted": 0,
            "created_at": now,
        }

    def get_messages(self, session_id: str = "default", limit: int = 200, only_active: bool = False) -> list[dict[str, Any]]:
        with self._lock:
            sql = "SELECT * FROM messages WHERE session_id = ?"
            params: list[Any] = [session_id]
            if only_active:
                sql += " AND compacted = 0"
            sql += " ORDER BY created_at DESC LIMIT ?"
            params.append(limit)
            rows = self._conn.execute(sql, params).fetchall()
            out = []
            for r in reversed(rows):
                item = dict(r)
                item["metadata"] = json.loads(item.pop("metadata_json") or "{}")
                out.append(item)
            return out

    def count_messages(self, session_id: str = "default", only_active: bool = False) -> int:
        with self._lock:
            if only_active:
                return int(
                    self._conn.execute(
                        "SELECT COUNT(*) FROM messages WHERE session_id = ? AND compacted = 0",
                        (session_id,),
                    ).fetchone()[0]
                )
            return int(
                self._conn.execute("SELECT COUNT(*) FROM messages WHERE session_id = ?", (session_id,)).fetchone()[0]
            )

    def mark_messages_compacted(self, message_ids: list[str], session_id: str, summary: str) -> None:
        if not message_ids:
            return
        with self._lock, self._conn:
            placeholders = ",".join("?" for _ in message_ids)
            self._conn.execute(
                f"UPDATE messages SET compacted = 1 WHERE id IN ({placeholders})",
                message_ids,
            )
            self._conn.execute(
                "INSERT INTO compaction_summaries (id, session_id, summary, message_count, created_at) VALUES (?, ?, ?, ?, ?)",
                (_uid("cmp"), session_id, summary, len(message_ids), _now()),
            )

    def get_compaction_summaries(self, session_id: str = "default") -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM compaction_summaries WHERE session_id = ? ORDER BY created_at ASC",
                (session_id,),
            ).fetchall()
            return [dict(r) for r in rows]

    def clear_session_messages(self, session_id: str = "default") -> None:
        with self._lock, self._conn:
            self._conn.execute("DELETE FROM messages WHERE session_id = ?", (session_id,))
            self._conn.execute("DELETE FROM compaction_summaries WHERE session_id = ?", (session_id,))

    # --- Memories ---
    def add_memory(self, content: str, category: str = "fact", importance: int = 3) -> dict[str, Any]:
        mid = _uid("mem")
        now = _now()
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO memories (id, category, content, importance, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                (mid, category, content.strip(), max(1, min(5, importance)), now, now),
            )
        return {"id": mid, "category": category, "content": content.strip(), "importance": importance, "created_at": now, "updated_at": now}

    def list_memories(self, query: str = "", limit: int = 100) -> list[dict[str, Any]]:
        with self._lock:
            if query.strip():
                like = f"%{query.strip()}%"
                rows = self._conn.execute(
                    "SELECT * FROM memories WHERE content LIKE ? OR category LIKE ? ORDER BY importance DESC, updated_at DESC LIMIT ?",
                    (like, like, limit),
                ).fetchall()
            else:
                rows = self._conn.execute(
                    "SELECT * FROM memories ORDER BY importance DESC, updated_at DESC LIMIT ?",
                    (limit,),
                ).fetchall()
            return [dict(r) for r in rows]

    def delete_memory(self, memory_id: str) -> bool:
        with self._lock, self._conn:
            cur = self._conn.execute("DELETE FROM memories WHERE id = ?", (memory_id,))
            return cur.rowcount > 0

    # --- Notes ---
    def add_note(self, title: str, body: str, pinned: bool = False) -> dict[str, Any]:
        nid = _uid("note")
        now = _now()
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO notes (id, title, body, pinned, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                (nid, title.strip() or "Quick Note", body.strip(), 1 if pinned else 0, now, now),
            )
        return {"id": nid, "title": title.strip() or "Quick Note", "body": body.strip(), "pinned": int(pinned), "created_at": now, "updated_at": now}

    def list_notes(self, limit: int = 100) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM notes ORDER BY pinned DESC, updated_at DESC LIMIT ?", (limit,)
            ).fetchall()
            return [dict(r) for r in rows]

    def delete_note(self, note_id: str) -> bool:
        with self._lock, self._conn:
            cur = self._conn.execute("DELETE FROM notes WHERE id = ?", (note_id,))
            return cur.rowcount > 0

    # --- Tasks ---
    def add_task(self, title: str, due_text: str = "", priority: str = "normal") -> dict[str, Any]:
        tid = _uid("task")
        now = _now()
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO tasks (id, title, due_text, priority, done, created_at, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                (tid, title.strip(), due_text.strip(), priority, now, now),
            )
        return {"id": tid, "title": title.strip(), "due_text": due_text.strip(), "priority": priority, "done": 0, "created_at": now, "updated_at": now}

    def list_tasks(self, include_done: bool = True) -> list[dict[str, Any]]:
        with self._lock:
            sql = "SELECT * FROM tasks" if include_done else "SELECT * FROM tasks WHERE done = 0"
            sql += " ORDER BY done ASC, updated_at DESC"
            return [dict(r) for r in self._conn.execute(sql).fetchall()]

    def toggle_task(self, task_id: str, done: bool | None = None) -> dict[str, Any] | None:
        with self._lock, self._conn:
            row = self._conn.execute("SELECT * FROM tasks WHERE id = ?", (task_id,)).fetchone()
            if not row:
                return None
            new_done = (0 if row["done"] else 1) if done is None else (1 if done else 0)
            self._conn.execute(
                "UPDATE tasks SET done = ?, updated_at = ? WHERE id = ?",
                (new_done, _now(), task_id),
            )
            return dict(self._conn.execute("SELECT * FROM tasks WHERE id = ?", (task_id,)).fetchone())

    def delete_task(self, task_id: str) -> bool:
        with self._lock, self._conn:
            cur = self._conn.execute("DELETE FROM tasks WHERE id = ?", (task_id,))
            return cur.rowcount > 0

    # --- Workflows ---
    def list_workflows(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute("SELECT * FROM workflows ORDER BY updated_at DESC").fetchall()
            out = []
            for r in rows:
                item = dict(r)
                item["steps"] = json.loads(item.pop("steps_json") or "[]")
                item["variables"] = json.loads(item.pop("variables_json") or "[]")
                out.append(item)
            return out

    def save_workflow(
        self,
        name: str,
        trigger_phrase: str,
        steps: list[dict[str, Any]],
        description: str = "",
        variables: list[str] | None = None,
        workflow_id: str | None = None,
    ) -> dict[str, Any]:
        wid = workflow_id or _uid("wf")
        now = _now()
        vars_list = variables or []
        with self._lock, self._conn:
            self._conn.execute(
                """INSERT INTO workflows (id, name, trigger_phrase, description, steps_json, variables_json, run_count, created_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET
                     name=excluded.name,
                     trigger_phrase=excluded.trigger_phrase,
                     description=excluded.description,
                     steps_json=excluded.steps_json,
                     variables_json=excluded.variables_json,
                     updated_at=excluded.updated_at""",
                (wid, name.strip(), trigger_phrase.strip().lower(), description.strip(), json.dumps(steps), json.dumps(vars_list), now, now),
            )
        return {
            "id": wid,
            "name": name.strip(),
            "trigger_phrase": trigger_phrase.strip().lower(),
            "description": description.strip(),
            "steps": steps,
            "variables": vars_list,
            "updated_at": now,
        }

    def bump_workflow_run(self, workflow_id: str) -> None:
        with self._lock, self._conn:
            self._conn.execute(
                "UPDATE workflows SET run_count = run_count + 1, updated_at = ? WHERE id = ?",
                (_now(), workflow_id),
            )

    def delete_workflow(self, workflow_id: str) -> bool:
        with self._lock, self._conn:
            cur = self._conn.execute("DELETE FROM workflows WHERE id = ?", (workflow_id,))
            return cur.rowcount > 0

    # --- Audit Log ---
    def log_action(
        self,
        action_type: str,
        summary: str,
        risk: str = "safe",
        status: str = "executed",
        device: str = "pc",
        details: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        aid = _uid("act")
        now = _now()
        with self._lock, self._conn:
            self._conn.execute(
                """INSERT INTO audit_log (id, action_type, summary, risk, status, device, details_json, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (aid, action_type, summary, risk, status, device, json.dumps(details or {}), now),
            )
        return {
            "id": aid,
            "action_type": action_type,
            "summary": summary,
            "risk": risk,
            "status": status,
            "device": device,
            "details": details or {},
            "created_at": now,
        }

    def list_audit(self, limit: int = 80) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM audit_log ORDER BY created_at DESC LIMIT ?", (limit,)
            ).fetchall()
            out = []
            for r in rows:
                item = dict(r)
                item["details"] = json.loads(item.pop("details_json") or "{}")
                out.append(item)
            return out

    # --- Devices ---
    def register_device(self, device_id: str, name: str, platform: str, transport: str, meta: dict[str, Any] | None = None) -> dict[str, Any]:
        now = _now()
        with self._lock, self._conn:
            self._conn.execute(
                """INSERT INTO paired_devices (id, name, platform, transport, last_seen, meta_json)
                   VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET name=excluded.name, platform=excluded.platform,
                     transport=excluded.transport, last_seen=excluded.last_seen, meta_json=excluded.meta_json""",
                (device_id, name, platform, transport, now, json.dumps(meta or {})),
            )
        return {"id": device_id, "name": name, "platform": platform, "transport": transport, "last_seen": now, "meta": meta or {}}

    def list_devices(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute("SELECT * FROM paired_devices ORDER BY last_seen DESC").fetchall()
            out = []
            for r in rows:
                item = dict(r)
                item["meta"] = json.loads(item.pop("meta_json") or "{}")
                out.append(item)
            return out
