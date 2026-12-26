"""Internal runtime models for provider results, states, and parsed outputs."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Literal

from pydantic import BaseModel, Field


@dataclass
class ProviderResult:
    """Normalized result returned by a Search-AI provider adapter."""

    provider_name: str
    tier: int
    raw_text: str
    latency_ms: float
    metadata: dict[str, Any] = field(default_factory=dict)


@dataclass
class ProviderState:
    """Mutable circuit-breaker and round-robin telemetry state for a provider."""

    name: str
    tier: int
    status: Literal["HEALTHY", "COOLDOWN"] = "HEALTHY"
    cooldown_until: float = 0.0
    consecutive_failures: int = 0
    total_requests: int = 0
    total_failures: int = 0
    last_error: str | None = None


class ParsedToolCall(BaseModel):
    """Validated tool call extracted from a Search-AI response."""

    id: str
    name: str
    arguments_json: str


class ParsedCompletion(BaseModel):
    """Parsed assistant output ready to map into an OpenAI response."""

    content: str | None = None
    tool_calls: list[ParsedToolCall] = Field(default_factory=list)
    finish_reason: Literal["stop", "tool_calls", "length"] = "stop"
    used_json_extraction: bool = False
    warning: str | None = None


class ProviderHealthItem(BaseModel):
    """Public health snapshot for a single provider."""

    name: str
    tier: int
    status: Literal["HEALTHY", "COOLDOWN"]
    cooldown_remaining_seconds: int
    consecutive_failures: int
    total_requests: int
    total_failures: int
    last_error: str | None = None


class HealthSnapshot(BaseModel):
    """Public payload for GET /health."""

    status: Literal["ok", "degraded", "exhausted"]
    healthy_providers: int
    total_providers: int
    providers: list[ProviderHealthItem]
