"""Single-Shot Prompt Compiler turning OpenAI messages/tools into a bounded prompt."""

from __future__ import annotations

import json
from typing import Any

from router_backend.config import CompilerConfig
from router_backend.schemas.openai import ChatCompletionRequest, ChatMessage, ToolDefinition

TRUNCATION_MARKER = "...[truncated]"


def _extract_text_content(content: str | list[dict[str, Any]] | None) -> str:
    """Flatten string or multimodal OpenAI message content into plain text."""
    if content is None:
        return ""
    if isinstance(content, str):
        return content
    parts: list[str] = []
    for block in content:
        if isinstance(block, dict):
            text = block.get("text")
            if isinstance(text, str):
                parts.append(text)
    return "\n".join(parts)


def _truncate(text: str, max_chars: int) -> str:
    """Truncate text cleanly to max_chars with a marker."""
    if len(text) <= max_chars:
        return text
    if max_chars <= len(TRUNCATION_MARKER) + 4:
        return text[:max_chars]
    keep = max_chars - len(TRUNCATION_MARKER)
    return f"{text[:keep]}{TRUNCATION_MARKER}"


def _format_tool_definition(tool: ToolDefinition) -> str:
    fn = tool.function
    spec: dict[str, Any] = {
        "name": fn.name,
        "description": fn.description or "",
        "parameters": fn.parameters or {"type": "object", "properties": {}},
    }
    return json.dumps(spec, ensure_ascii=False)


def _format_message_line(msg: ChatMessage, max_tool_output_chars: int) -> str:
    text = _extract_text_content(msg.content)
    if msg.role == "tool":
        label = f"TOOL({msg.name or msg.tool_call_id or 'result'})"
        text = _truncate(text, max_tool_output_chars)
        return f"[{label}]: {text}"
    if msg.role == "assistant" and msg.tool_calls:
        calls = [
            {"id": tc.id, "name": tc.function.name, "arguments": tc.function.arguments}
            for tc in msg.tool_calls
        ]
        call_blob = json.dumps(calls, ensure_ascii=False)
        prefix = f"{text}\n" if text else ""
        return f"[ASSISTANT_TOOL_CALLS]: {prefix}{call_blob}"
    return f"[{msg.role.upper()}]: {text}"


def _build_output_rules(request: ChatCompletionRequest) -> str:
    has_tools = bool(request.tools)
    wants_json = (
        request.response_format is not None
        and request.response_format.type in {"json_object", "json_schema"}
    )

    if has_tools:
        choice_note = ""
        if isinstance(request.tool_choice, str):
            if request.tool_choice == "none":
                choice_note = "Do NOT call any tools; respond with a final message.\n"
            elif request.tool_choice == "required":
                choice_note = "You MUST call at least one tool from <TOOLS>.\n"
        elif isinstance(request.tool_choice, dict):
            fn = request.tool_choice.get("function")
            if isinstance(fn, dict) and fn.get("name"):
                choice_note = f"You MUST call the tool named \"{fn['name']}\".\n"

        return (
            "Respond EXCLUSIVELY with a single valid raw JSON object (no markdown fences, "
            "no extra prose before or after).\n"
            f"{choice_note}"
            "To call one or more tools, return:\n"
            '{"type": "tool_calls", "tool_calls": [{"name": "<fn_name>", "arguments": {...}}]}\n'
            "To give a final answer without calling tools, return:\n"
            '{"type": "message", "content": "<response>"}'
        )

    if wants_json:
        return (
            "Respond EXCLUSIVELY with a single valid raw JSON object matching the requested "
            "structure. Do not wrap in markdown fences or add conversational filler."
        )

    return "Provide a clear, direct, accurate answer to <USER_QUERY>."


def _assemble_prompt(
    system_text: str,
    history_lines: list[str],
    tools_text: str,
    latest_text: str,
    output_rules: str,
) -> str:
    sections: list[str] = []
    if system_text:
        sections.append(f"<SYSTEM>\n{system_text}\n</SYSTEM>")
    if history_lines:
        sections.append("<HISTORY>\n" + "\n".join(history_lines) + "\n</HISTORY>")
    if tools_text:
        sections.append(f"<TOOLS>\n{tools_text}\n</TOOLS>")
    sections.append(f"<USER_QUERY>\n{latest_text}\n</USER_QUERY>")
    sections.append(f"<OUTPUT_RULES>\n{output_rules}\n</OUTPUT_RULES>")
    return "\n\n".join(sections)


class PromptCompiler:
    """Compiles stateless OpenAI chat requests into bounded single-shot prompts."""

    def __init__(self, config: CompilerConfig | None = None) -> None:
        self._config = config or CompilerConfig()

    def compile(self, request: ChatCompletionRequest) -> str:
        """Compile request messages, tools, and response_format into XML-delimited text."""
        system_parts: list[str] = []
        convo_messages: list[ChatMessage] = []

        for msg in request.messages:
            if msg.role in {"system", "developer"}:
                text = _extract_text_content(msg.content).strip()
                if text:
                    system_parts.append(text)
            else:
                convo_messages.append(msg)

        system_text = "\n\n".join(system_parts)
        tools_text = ""
        if request.tools:
            tools_text = "\n".join(_format_tool_definition(t) for t in request.tools)
        output_rules = _build_output_rules(request)

        if not convo_messages:
            latest_text = ""
            history_msgs: list[ChatMessage] = []
        else:
            latest_msg = convo_messages[-1]
            latest_text = _format_message_line(
                latest_msg, self._config.max_tool_output_chars
            )
            history_msgs = convo_messages[:-1]

        # Cap history message count first, keeping the most recent turns.
        if len(history_msgs) > self._config.max_history_messages:
            history_msgs = history_msgs[-self._config.max_history_messages :]

        history_lines = [
            _format_message_line(msg, self._config.max_tool_output_chars)
            for msg in history_msgs
        ]

        compiled = _assemble_prompt(
            system_text=system_text,
            history_lines=history_lines,
            tools_text=tools_text,
            latest_text=latest_text,
            output_rules=output_rules,
        )

        # Drop oldest middle history turns until we fit within max_prompt_chars.
        while len(compiled) > self._config.max_prompt_chars and history_lines:
            history_lines.pop(0)
            compiled = _assemble_prompt(
                system_text=system_text,
                history_lines=history_lines,
                tools_text=tools_text,
                latest_text=latest_text,
                output_rules=output_rules,
            )

        # If still over budget with no history left, preserve system + output rules + latest
        # by trimming oversized latest_text and then tools/system only if strictly necessary.
        if len(compiled) > self._config.max_prompt_chars:
            base_overhead = len(
                _assemble_prompt(
                    system_text=system_text,
                    history_lines=[],
                    tools_text=tools_text,
                    latest_text="",
                    output_rules=output_rules,
                )
            )
            remaining_for_latest = self._config.max_prompt_chars - base_overhead
            if remaining_for_latest > len(TRUNCATION_MARKER) + 8:
                latest_text = _truncate(latest_text, remaining_for_latest)
                compiled = _assemble_prompt(
                    system_text=system_text,
                    history_lines=[],
                    tools_text=tools_text,
                    latest_text=latest_text,
                    output_rules=output_rules,
                )
            else:
                # Extreme tiny-budget safety valve: keep latest & output rules priority
                minimal_overhead = len(
                    _assemble_prompt(
                        system_text="",
                        history_lines=[],
                        tools_text="",
                        latest_text="",
                        output_rules=output_rules,
                    )
                )
                sys_budget = max(0, (self._config.max_prompt_chars - minimal_overhead) // 2)
                latest_budget = max(
                    len(TRUNCATION_MARKER) + 4,
                    self._config.max_prompt_chars - minimal_overhead - sys_budget,
                )
                trimmed_system = _truncate(system_text, sys_budget) if sys_budget > 0 else ""
                trimmed_latest = _truncate(latest_text, latest_budget)
                compiled = _assemble_prompt(
                    system_text=trimmed_system,
                    history_lines=[],
                    tools_text="",
                    latest_text=trimmed_latest,
                    output_rules=output_rules,
                )

        return compiled
