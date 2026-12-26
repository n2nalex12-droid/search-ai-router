"""Resilient JSON and OpenAI tool-call extractor for chatty Search-AI responses."""

from __future__ import annotations

import json
import logging
import re
from typing import Any
from uuid import uuid4

from router_backend.schemas.internal import ParsedCompletion, ParsedToolCall
from router_backend.schemas.openai import ToolDefinition

logger = logging.getLogger("router_backend.parser")

_CODE_FENCE_RE = re.compile(
    r"```(?:json|JSON)?\s*\n?(.*?)\n?```",
    re.DOTALL,
)
_TRAILING_COMMA_RE = re.compile(r",\s*([}\]])")


def _strip_markdown_fences(text: str) -> str:
    """Strip outer markdown code fences if present."""
    stripped = text.strip()
    match = _CODE_FENCE_RE.search(stripped)
    if match:
        return match.group(1).strip()
    return stripped


def _repair_json(candidate: str) -> str:
    """Repair common minor LLM JSON errors such as trailing commas."""
    return _TRAILING_COMMA_RE.sub(r"\1", candidate)


def _try_parse_object(text: str) -> dict[str, Any] | None:
    """Attempt direct json.loads and trailing-comma-repaired json.loads."""
    for attempt in (text, _repair_json(text)):
        try:
            loaded = json.loads(attempt)
            if isinstance(loaded, dict):
                return loaded
        except (json.JSONDecodeError, TypeError):
            continue
    return None


def _scan_balanced_objects(text: str) -> list[str]:
    """Scan text for balanced top-level {...} JSON object candidates respecting strings."""
    candidates: list[str] = []
    length = len(text)
    i = 0

    while i < length:
        if text[i] != "{":
            i += 1
            continue

        start = i
        depth = 0
        in_string = False
        escape = False
        j = i

        while j < length:
            ch = text[j]
            if escape:
                escape = False
            elif ch == "\\" and in_string:
                escape = True
            elif ch == '"':
                in_string = not in_string
            elif not in_string:
                if ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                    if depth == 0:
                        candidates.append(text[start : j + 1])
                        i = j + 1
                        break
            j += 1
        else:
            # Unclosed brace starting at `start`
            i = start + 1

    return candidates


def extract_json_object(raw_text: str) -> dict[str, Any] | None:
    """Extract a single JSON object from raw, fenced, or conversational AI output."""
    if not raw_text or not raw_text.strip():
        return None

    stripped = raw_text.strip()

    # 1. Try raw text directly
    parsed = _try_parse_object(stripped)
    if parsed is not None:
        return parsed

    # 2. Try content inside markdown code fence
    fenced = _strip_markdown_fences(stripped)
    if fenced != stripped:
        parsed = _try_parse_object(fenced)
        if parsed is not None:
            return parsed

    # 3. Scan for balanced {...} objects (try largest first)
    candidates = _scan_balanced_objects(fenced) + _scan_balanced_objects(stripped)
    seen: set[str] = set()
    unique_candidates = [
        c for c in candidates if not (c in seen or seen.add(c))
    ]
    unique_candidates.sort(key=len, reverse=True)

    for candidate in unique_candidates:
        parsed = _try_parse_object(candidate)
        if parsed is not None:
            return parsed

    return None


def parse_provider_response(
    raw_text: str,
    tools: list[ToolDefinition] | None = None,
) -> ParsedCompletion:
    """Parse raw provider text into message content or validated OpenAI tool calls."""
    cleaned = raw_text.strip()
    if not tools:
        return ParsedCompletion(
            content=cleaned,
            finish_reason="stop",
            used_json_extraction=False,
        )

    allowed_names = {t.function.name for t in tools}
    extracted = extract_json_object(cleaned)
    if extracted is None:
        logger.warning("Tool-enabled response did not contain valid JSON; falling back to text.")
        return ParsedCompletion(
            content=cleaned,
            finish_reason="stop",
            used_json_extraction=False,
            warning="Failed to extract JSON object; returned raw text fallback.",
        )

    # Standard {"type": "message", "content": "..."} envelope
    if extracted.get("type") == "message" and isinstance(extracted.get("content"), str):
        return ParsedCompletion(
            content=extracted["content"],
            finish_reason="stop",
            used_json_extraction=True,
        )

    # Standard {"type": "tool_calls", "tool_calls": [...]} envelope (or bare tool_calls list)
    raw_calls = extracted.get("tool_calls")
    if isinstance(raw_calls, list) and raw_calls:
        validated_calls: list[ParsedToolCall] = []
        unknown_names: list[str] = []

        for item in raw_calls:
            if not isinstance(item, dict):
                continue
            name = item.get("name")
            arguments = item.get("arguments", {})

            if not isinstance(name, str) or name not in allowed_names:
                unknown_names.append(str(name))
                continue

            if isinstance(arguments, str):
                args_str = arguments
            else:
                try:
                    args_str = json.dumps(arguments, ensure_ascii=False)
                except (TypeError, ValueError):
                    args_str = "{}"

            validated_calls.append(
                ParsedToolCall(
                    id=f"call_{uuid4().hex[:12]}",
                    name=name,
                    arguments_json=args_str,
                )
            )

        if validated_calls:
            return ParsedCompletion(
                content=None,
                tool_calls=validated_calls,
                finish_reason="tool_calls",
                used_json_extraction=True,
                warning=(
                    f"Ignored unknown tool names: {', '.join(unknown_names)}"
                    if unknown_names
                    else None
                ),
            )

        logger.warning(
            "Extracted tool_calls contained no allowed tools (unknown: %s); falling back to text.",
            unknown_names,
        )
        return ParsedCompletion(
            content=cleaned,
            finish_reason="stop",
            used_json_extraction=True,
            warning=f"Unknown tool name(s) returned: {', '.join(unknown_names)}",
        )

    # Single-object fallback if content key is present without type
    if isinstance(extracted.get("content"), str):
        return ParsedCompletion(
            content=extracted["content"],
            finish_reason="stop",
            used_json_extraction=True,
        )

    return ParsedCompletion(
        content=cleaned,
        finish_reason="stop",
        used_json_extraction=True,
        warning="JSON object did not match tool_calls or message schema.",
    )
