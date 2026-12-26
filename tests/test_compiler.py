"""Tests for the Single-Shot Prompt Compiler."""

from __future__ import annotations

from router_backend.config import CompilerConfig
from router_backend.core.compiler import TRUNCATION_MARKER, PromptCompiler
from router_backend.schemas.openai import (
    ChatCompletionRequest,
    ChatMessage,
    FunctionDefinition,
    ToolDefinition,
)


def test_preserves_system_and_latest_message_under_tight_budget() -> None:
    compiler = PromptCompiler(
        CompilerConfig(
            max_prompt_chars=420,
            max_history_messages=10,
            max_tool_output_chars=200,
        )
    )
    messages = [
        ChatMessage(role="system", content="You are a concise Linux systems assistant."),
        ChatMessage(role="user", content="OLD_TURN_1 " + "x" * 150),
        ChatMessage(role="assistant", content="OLD_REPLY_1 " + "y" * 150),
        ChatMessage(role="user", content="OLD_TURN_2 " + "z" * 150),
        ChatMessage(role="user", content="LATEST_IMPORTANT_QUESTION"),
    ]
    req = ChatCompletionRequest(model="auto", messages=messages)
    compiled = compiler.compile(req)

    assert len(compiled) <= 420
    assert "<SYSTEM>" in compiled
    assert "You are a concise Linux systems assistant." in compiled
    assert "<USER_QUERY>" in compiled
    assert "LATEST_IMPORTANT_QUESTION" in compiled
    assert "OLD_TURN_1" not in compiled


def test_truncates_large_tool_outputs() -> None:
    compiler = PromptCompiler(
        CompilerConfig(
            max_prompt_chars=6000,
            max_history_messages=12,
            max_tool_output_chars=120,
        )
    )
    huge_output = "A" * 5000
    req = ChatCompletionRequest(
        model="auto",
        messages=[
            ChatMessage(role="user", content="Read log file."),
            ChatMessage(role="tool", name="read_file", tool_call_id="call_1", content=huge_output),
            ChatMessage(role="user", content="Summarize the error."),
        ],
    )
    compiled = compiler.compile(req)

    assert TRUNCATION_MARKER in compiled
    assert "A" * 300 not in compiled
    assert "Summarize the error." in compiled


def test_injects_strict_json_rules_when_tools_present() -> None:
    compiler = PromptCompiler()
    req = ChatCompletionRequest(
        model="auto",
        messages=[ChatMessage(role="user", content="What is the weather in Tokyo?")],
        tools=[
            ToolDefinition(
                type="function",
                function=FunctionDefinition(
                    name="get_weather",
                    description="Fetch current weather",
                    parameters={
                        "type": "object",
                        "properties": {"city": {"type": "string"}},
                        "required": ["city"],
                    },
                ),
            )
        ],
    )
    compiled = compiler.compile(req)

    assert "<TOOLS>" in compiled
    assert "get_weather" in compiled
    assert "<OUTPUT_RULES>" in compiled
    assert '"type": "tool_calls"' in compiled
    assert '"type": "message"' in compiled
