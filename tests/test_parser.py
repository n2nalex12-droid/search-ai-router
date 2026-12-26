"""Tests for resilient JSON extraction and OpenAI tool-call mapping."""

from __future__ import annotations

import json

from router_backend.core.parser import extract_json_object, parse_provider_response
from router_backend.schemas.openai import FunctionDefinition, ToolDefinition


def _sample_tools() -> list[ToolDefinition]:
    return [
        ToolDefinition(
            type="function",
            function=FunctionDefinition(
                name="search_docs",
                description="Search documentation",
                parameters={"type": "object", "properties": {"query": {"type": "string"}}},
            ),
        )
    ]


def test_extracts_raw_json() -> None:
    raw = '{"type": "message", "content": "Hello world"}'
    assert extract_json_object(raw) == {"type": "message", "content": "Hello world"}


def test_extracts_markdown_fenced_json_with_chatter() -> None:
    raw = (
        "Here is the JSON you requested:\n"
        "```json\n"
        '{"type": "tool_calls", "tool_calls": [{"name": "search_docs", "arguments": {"query": "httpx"}}]}\n'
        "```\n"
        "Hope that helps!"
    )
    extracted = extract_json_object(raw)
    assert extracted is not None
    assert extracted["type"] == "tool_calls"


def test_handles_nested_braces_inside_string_values() -> None:
    raw = (
        "Result follows: "
        '{"type": "message", "content": "Use dict like {\\"a\\": {\\"b\\": 1}} here."} '
        "Done."
    )
    extracted = extract_json_object(raw)
    assert extracted == {
        "type": "message",
        "content": 'Use dict like {"a": {"b": 1}} here.',
    }


def test_repairs_trailing_commas() -> None:
    raw = (
        '{"type": "tool_calls", "tool_calls": ['
        '{"name": "search_docs", "arguments": {"query": "fastapi",},},'
        "],}"
    )
    extracted = extract_json_object(raw)
    assert extracted is not None
    assert extracted["tool_calls"][0]["name"] == "search_docs"


def test_maps_valid_tool_call_to_openai_format() -> None:
    raw = (
        "```json\n"
        '{"type": "tool_calls", "tool_calls": [{"name": "search_docs", "arguments": {"query": "asyncio"}}]}\n'
        "```"
    )
    parsed = parse_provider_response(raw, tools=_sample_tools())
    assert parsed.finish_reason == "tool_calls"
    assert parsed.content is None
    assert len(parsed.tool_calls) == 1
    tc = parsed.tool_calls[0]
    assert tc.id.startswith("call_")
    assert tc.name == "search_docs"
    assert json.loads(tc.arguments_json) == {"query": "asyncio"}


def test_unknown_tool_name_falls_back_gracefully() -> None:
    raw = '{"type": "tool_calls", "tool_calls": [{"name": "evil_unknown_tool", "arguments": {}}]}'
    parsed = parse_provider_response(raw, tools=_sample_tools())
    assert parsed.finish_reason == "stop"
    assert parsed.tool_calls == []
    assert parsed.warning is not None


def test_plain_text_fallback_when_no_json_present() -> None:
    raw = "Sorry, I cannot produce JSON right now. The answer is 42."
    parsed = parse_provider_response(raw, tools=_sample_tools())
    assert parsed.finish_reason == "stop"
    assert parsed.content == raw
    assert parsed.used_json_extraction is False
    assert parsed.warning is not None
