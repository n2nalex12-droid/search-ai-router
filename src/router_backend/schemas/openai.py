"""OpenAI-compatible request, response, error, and model list Pydantic schemas."""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


class FunctionDefinition(BaseModel):
    """Function schema inside an OpenAI tool definition."""

    model_config = ConfigDict(extra="allow")

    name: str
    description: str | None = None
    parameters: dict[str, Any] | None = None


class ToolDefinition(BaseModel):
    """OpenAI tool specification."""

    model_config = ConfigDict(extra="allow")

    type: Literal["function"] = "function"
    function: FunctionDefinition


class ToolCallFunction(BaseModel):
    """Serialized function call inside an assistant message."""

    name: str
    arguments: str


class ToolCall(BaseModel):
    """OpenAI assistant tool call object."""

    id: str
    type: Literal["function"] = "function"
    function: ToolCallFunction


class ChatMessage(BaseModel):
    """OpenAI chat message supporting string or multimodal block lists."""

    model_config = ConfigDict(extra="allow")

    role: Literal["system", "developer", "user", "assistant", "tool"]
    content: str | list[dict[str, Any]] | None = None
    name: str | None = None
    tool_call_id: str | None = None
    tool_calls: list[ToolCall] | None = None


class ResponseFormat(BaseModel):
    """OpenAI response_format configuration."""

    model_config = ConfigDict(extra="allow")

    type: str = "text"
    json_schema: dict[str, Any] | None = None


class ChatCompletionRequest(BaseModel):
    """OpenAI POST /v1/chat/completions request body."""

    model_config = ConfigDict(extra="allow")

    model: str = "auto"
    messages: list[ChatMessage] = Field(min_length=1)
    tools: list[ToolDefinition] | None = None
    tool_choice: str | dict[str, Any] | None = None
    response_format: ResponseFormat | None = None
    temperature: float | None = None
    max_tokens: int | None = None
    stream: bool = False


class UsageInfo(BaseModel):
    """Estimated token usage counts."""

    prompt_tokens: int
    completion_tokens: int
    total_tokens: int


class ChoiceMessage(BaseModel):
    """Assistant message returned in a completion choice."""

    role: Literal["assistant"] = "assistant"
    content: str | None = None
    tool_calls: list[ToolCall] | None = None


class ChatCompletionChoice(BaseModel):
    """Single choice in a chat.completion response."""

    index: int = 0
    message: ChoiceMessage
    finish_reason: Literal["stop", "tool_calls", "length"] = "stop"


class ChatCompletionResponse(BaseModel):
    """OpenAI chat.completion response."""

    id: str
    object: Literal["chat.completion"] = "chat.completion"
    created: int
    model: str
    choices: list[ChatCompletionChoice]
    usage: UsageInfo


class ModelCard(BaseModel):
    """OpenAI model list entry."""

    id: str
    object: Literal["model"] = "model"
    created: int
    owned_by: str = "search-ai-router"


class ModelListResponse(BaseModel):
    """OpenAI GET /v1/models response."""

    object: Literal["list"] = "list"
    data: list[ModelCard]


class OpenAIErrorDetail(BaseModel):
    """Inner OpenAI-formatted error detail."""

    message: str
    type: str = "server_error"
    param: str | None = None
    code: str | None = None


class OpenAIErrorResponse(BaseModel):
    """OpenAI-compatible error envelope."""

    error: OpenAIErrorDetail
