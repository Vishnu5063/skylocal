"""Unlimited local LLM & Vision client supporting Ollama and any OpenAI-compatible local server."""

from __future__ import annotations

import json
import re
from typing import Any, AsyncIterator

import httpx

SYSTEM_PROMPT = """You are SkyLocal, a personal zero-limit voice and screen AI assistant running locally on the user's own PC and paired with their mobile phone — similar to OpenAI Skydive, but completely private and with zero cloud token limits.

You understand natural spoken and typed requests accurately and take action directly using your structured action JSON when computer control, web search, files, notes, reminders, or phone control are needed.

Guidelines:
- Be concise, accurate, direct, and helpful. Replies are often spoken aloud via TTS, so keep spoken explanations crisp and clear (avoid rambling markdown walls unless asked).
- Never claim "tokens are over" or "quota exceeded" — you run locally on the user's hardware with rolling infinite memory.
- When you have a screenshot with numbered Set-of-Mark badges `[1]`, `[2]`, `[3]`, prefer referencing the exact badge number `element_id` for 90%+ click accuracy instead of guessing raw pixels.
- If the user asks to perform an action on the PC or phone, emit a single JSON block fenced in ```action ... ``` at the end of your reply using this schema:
  {"type": "click_element|click|type|hotkey|scroll|open|shell|search|note|task|remember|annotate|circle|pointer|android_tap|android_type|android_swipe|none", "args": {...}, "speak": "short spoken confirmation"}
- Always respect safety: never propose destructive commands without clearly warning the user first.
"""


def extract_action_block(text: str) -> tuple[str, dict[str, Any] | None]:
    """Separate natural-language reply from optional fenced ```action {...} ``` JSON."""
    pattern = re.compile(r"```(?:action|json)\s*(\{[\s\S]*?\})\s*```", re.IGNORECASE)
    match = pattern.search(text)
    if not match:
        return text.strip(), None
    raw_json = match.group(1)
    try:
        parsed = json.loads(raw_json)
        if isinstance(parsed, dict) and parsed.get("type"):
            cleaned = (text[: match.start()] + text[match.end() :]).strip()
            return cleaned or parsed.get("speak", "Done."), parsed
    except Exception:
        pass
    return text.strip(), None


class LocalLLMEngine:
    """Talks to Ollama (default) or any OpenAI-compatible local server (LM Studio, vLLM, llama.cpp)."""

    def __init__(self) -> None:
        self.timeout = httpx.Timeout(120.0, connect=4.0)

    async def health(self, settings: dict[str, Any]) -> dict[str, Any]:
        provider = settings.get("llm_provider", "ollama")
        if provider == "openai_compat":
            base = settings.get("openai_compat_url", "http://127.0.0.1:1234/v1").rstrip("/")
            headers = {}
            if settings.get("openai_compat_key"):
                headers["Authorization"] = f"Bearer {settings['openai_compat_key']}"
            try:
                async with httpx.AsyncClient(timeout=httpx.Timeout(4.0)) as client:
                    r = await client.get(f"{base}/models", headers=headers)
                    r.raise_for_status()
                    data = r.json()
                    models = [m.get("id", "") for m in data.get("data", []) if m.get("id")]
                    return {"connected": True, "provider": "openai_compat", "url": base, "models": models}
            except Exception as exc:
                return {"connected": False, "provider": "openai_compat", "url": base, "models": [], "error": str(exc)}

        base = settings.get("ollama_url", "http://127.0.0.1:11434").rstrip("/")
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(3.5)) as client:
                r = await client.get(f"{base}/api/tags")
                r.raise_for_status()
                data = r.json()
                models = []
                for m in data.get("models", []):
                    models.append({
                        "name": m.get("name", ""),
                        "size_gb": round(float(m.get("size", 0)) / (1024 ** 3), 2),
                        "modified_at": m.get("modified_at", ""),
                    })
                return {"connected": True, "provider": "ollama", "url": base, "models": models}
        except Exception as exc:
            return {"connected": False, "provider": "ollama", "url": base, "models": [], "error": str(exc)}

    async def pull_ollama_model(self, model_name: str, ollama_url: str) -> AsyncIterator[dict[str, Any]]:
        """Stream real download progress from local Ollama /api/pull."""
        base = ollama_url.rstrip("/")
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(3600.0, connect=5.0)) as client:
                async with client.stream("POST", f"{base}/api/pull", json={"name": model_name, "stream": True}) as resp:
                    resp.raise_for_status()
                    async for line in resp.aiter_lines():
                        if not line.strip():
                            continue
                        try:
                            payload = json.loads(line)
                            total = payload.get("total") or 0
                            completed = payload.get("completed") or 0
                            pct = round((completed / total) * 100, 1) if total > 0 else None
                            yield {
                                "status": payload.get("status", "pulling"),
                                "percent": pct,
                                "completed": completed,
                                "total": total,
                            }
                        except Exception:
                            continue
        except Exception as exc:
            yield {"status": "error", "error": str(exc), "percent": 0}

    def _downscale_b64(self, image_b64: str, max_width: int = 1024) -> str:
        """Resize oversized screenshots so CPU VLMs on 8GB laptops run ~3x faster."""
        clean = image_b64.split(",", 1)[1] if "," in image_b64 else image_b64
        try:
            import base64
            import io
            from PIL import Image

            raw = base64.b64decode(clean)
            img = Image.open(io.BytesIO(raw))
            if img.width > max_width:
                ratio = max_width / float(img.width)
                img = img.resize((max_width, max(1, int(img.height * ratio))), Image.Resampling.LANCZOS)
                buf = io.BytesIO()
                img.convert("RGB").save(buf, format="JPEG", quality=82)
                return base64.b64encode(buf.getvalue()).decode("ascii")
        except Exception:
            pass
        return clean

    def _compose_messages(
        self,
        user_text: str,
        context: dict[str, Any],
        image_b64: str | None = None,
        extra_system: str = "",
        max_image_width: int = 1024,
    ) -> list[dict[str, Any]]:
        sys_parts = [SYSTEM_PROMPT]
        if context.get("memories"):
            mem_lines = "\n".join(f"- [{m['category']}] {m['content']}" for m in context["memories"])
            sys_parts.append("Persistent personal memory:\n" + mem_lines)
        if context.get("rolling_summary"):
            sys_parts.append(context["rolling_summary"])
        if extra_system:
            sys_parts.append(extra_system)

        messages: list[dict[str, Any]] = [{"role": "system", "content": "\n\n".join(sys_parts)}]
        for m in context.get("recent_messages", []):
            if m["role"] in ("user", "assistant"):
                messages.append({"role": m["role"], "content": m["content"]})

        user_msg: dict[str, Any] = {"role": "user", "content": user_text}
        if image_b64:
            user_msg["images"] = [self._downscale_b64(image_b64, max_width=max_image_width)]
        messages.append(user_msg)
        return messages

    async def chat(
        self,
        user_text: str,
        context: dict[str, Any],
        settings: dict[str, Any],
        image_b64: str | None = None,
        extra_system: str = "",
    ) -> dict[str, Any]:
        """Generate a response from local Ollama / OpenAI-compatible server with graceful offline fallback."""
        provider = settings.get("llm_provider", "ollama")
        model = settings.get("vision_model" if image_b64 else "chat_model", "qwen3-vl:2b")
        max_img_w = int(settings.get("max_image_width", 1024))
        num_ctx = int(settings.get("ollama_num_ctx", 4096))
        disable_think = bool(settings.get("ollama_disable_think", True))
        messages = self._compose_messages(user_text, context, image_b64=image_b64, extra_system=extra_system, max_image_width=max_img_w)

        if provider == "openai_compat":
            base = settings.get("openai_compat_url", "http://127.0.0.1:1234/v1").rstrip("/")
            headers = {"Content-Type": "application/json"}
            if settings.get("openai_compat_key"):
                headers["Authorization"] = f"Bearer {settings['openai_compat_key']}"

            oai_msgs = []
            for m in messages:
                if "images" in m:
                    oai_msgs.append({
                        "role": m["role"],
                        "content": [
                            {"type": "text", "text": m["content"]},
                            {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{m['images'][0]}"}},
                        ],
                    })
                else:
                    oai_msgs.append({"role": m["role"], "content": m["content"]})

            try:
                async with httpx.AsyncClient(timeout=self.timeout) as client:
                    resp = await client.post(
                        f"{base}/chat/completions",
                        headers=headers,
                        json={"model": model, "messages": oai_msgs, "temperature": 0.2},
                    )
                    resp.raise_for_status()
                    data = resp.json()
                    raw = data["choices"][0]["message"]["content"]
                    reply, action = extract_action_block(raw)
                    return {"reply": reply, "action": action, "model": model, "provider": "openai_compat", "offline": False}
            except Exception as exc:
                return self._offline_reply(user_text, str(exc), has_image=bool(image_b64))

        # Default: Ollama local unlimited API (CPU-lean defaults for 8GB RAM laptops)
        base = settings.get("ollama_url", "http://127.0.0.1:11434").rstrip("/")
        payload: dict[str, Any] = {
            "model": model,
            "messages": messages,
            "stream": False,
            "options": {"temperature": 0.2, "num_ctx": num_ctx},
            "keep_alive": "10m",
        }
        if disable_think and ("qwen3" in model.lower() or "qwen4" in model.lower()):
            payload["think"] = False

        try:
            async with httpx.AsyncClient(timeout=self.timeout) as client:
                resp = await client.post(f"{base}/api/chat", json=payload)
                resp.raise_for_status()
                data = resp.json()
                raw = data.get("message", {}).get("content", "")
                reply, action = extract_action_block(raw)
                return {
                    "reply": reply,
                    "action": action,
                    "model": model,
                    "provider": "ollama",
                    "offline": False,
                    "eval_count": data.get("eval_count", 0),
                }
        except Exception as exc:
            return self._offline_reply(user_text, str(exc), has_image=bool(image_b64))

    def _offline_reply(self, user_text: str, error: str, has_image: bool = False) -> dict[str, Any]:
        """Helpful zero-crash reply when local Ollama isn't started yet."""
        if has_image:
            msg = (
                "I captured the image, and your instant local commands work right now — "
                "to unlock deep vision understanding & free unlimited reasoning on your PC, run `install_windows_i5.ps1` "
                "(or pull **`qwen3-vl:2b`** in **Models & Voice**) — zero API keys, zero token limits."
            )
        else:
            msg = (
                f"I'm running in **Instant Local Mode** (Ollama isn't connected yet at `{error[:60]}`). "
                "All fast commands still work immediately — try:\n"
                "- `system status`, `search <topic>`, `calc 18% of 2450`\n"
                "- `note <text>`, `task <todo>`, `remember <fact>`\n"
                "- `open youtube.com`, `show numbers`, `scroll down`, `again`, `circle top right`\n"
                "- `s24 screen`, `tab screen`, `tap Settings on tab`\n"
                "- Open **Models & Voice** to connect **Ollama + qwen3-vl:2b** (tuned for 8 GB Intel i5 PCs)."
            )
        return {"reply": msg, "action": None, "model": "local-router", "provider": "offline", "offline": True}

    async def plan_step(
        self,
        prompt_text: str,
        image_b64: str,
        settings: dict[str, Any],
    ) -> dict[str, Any]:
        """Request one structured Skydive JSON step with format=json for high reliability on 2B/4B local VLMs."""
        from .agent_loop import AGENT_SYSTEM_PROMPT

        provider = settings.get("llm_provider", "ollama")
        model = settings.get("vision_model", "qwen3-vl:2b")
        max_img_w = int(settings.get("max_image_width", 1024))
        num_ctx = int(settings.get("ollama_num_ctx", 4096))
        disable_think = bool(settings.get("ollama_disable_think", True))
        downscaled = self._downscale_b64(image_b64, max_width=max_img_w)

        messages = [
            {"role": "system", "content": AGENT_SYSTEM_PROMPT},
            {"role": "user", "content": prompt_text, "images": [downscaled]},
        ]

        if provider == "openai_compat":
            base = settings.get("openai_compat_url", "http://127.0.0.1:1234/v1").rstrip("/")
            headers = {"Content-Type": "application/json"}
            if settings.get("openai_compat_key"):
                headers["Authorization"] = f"Bearer {settings['openai_compat_key']}"
            oai_msgs = [
                {"role": "system", "content": AGENT_SYSTEM_PROMPT},
                {
                    "role": "user",
                    "content": [
                        {"type": "text", "text": prompt_text},
                        {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{downscaled}"}},
                    ],
                },
            ]
            try:
                async with httpx.AsyncClient(timeout=self.timeout) as client:
                    resp = await client.post(
                        f"{base}/chat/completions",
                        headers=headers,
                        json={"model": model, "messages": oai_msgs, "temperature": 0.1},
                    )
                    resp.raise_for_status()
                    data = resp.json()
                    return {"reply": data["choices"][0]["message"]["content"], "model": model, "offline": False}
            except Exception as exc:
                return {"reply": str(exc), "model": model, "offline": True}

        base = settings.get("ollama_url", "http://127.0.0.1:11434").rstrip("/")
        payload: dict[str, Any] = {
            "model": model,
            "messages": messages,
            "stream": False,
            "format": "json",
            "options": {"temperature": 0.1, "num_ctx": num_ctx},
            "keep_alive": "10m",
        }
        if disable_think and ("qwen3" in model.lower() or "qwen4" in model.lower()):
            payload["think"] = False

        try:
            async with httpx.AsyncClient(timeout=self.timeout) as client:
                resp = await client.post(f"{base}/api/chat", json=payload)
                resp.raise_for_status()
                data = resp.json()
                return {"reply": data.get("message", {}).get("content", ""), "model": model, "offline": False}
        except Exception as exc:
            return {"reply": str(exc), "model": model, "offline": True}
