"""Shared fixtures and fake providers for offline unit/integration tests."""

from __future__ import annotations

from collections.abc import Callable
from typing import Any

import pytest

from router_backend.config import ProviderConfig
from router_backend.providers.base import BaseProvider
from router_backend.schemas.internal import ProviderResult


class FakeClock:
    """Deterministic monotonic clock for cooldown and recovery tests."""

    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


class FakeProvider(BaseProvider):
    """Scriptable in-memory provider adapter for router and API tests."""

    def __init__(
        self,
        name: str,
        tier: int = 1,
        cooldown_seconds: int = 300,
        handler: Callable[[str], Any] | None = None,
        response_text: str = "fake answer",
    ) -> None:
        cfg = ProviderConfig(
            name=name,
            type="duckduckgo" if tier == 1 else "bing_copilot",
            tier=tier,  # type: ignore[arg-type]
            enabled=True,
            timeout_seconds=5.0,
            cooldown_seconds=cooldown_seconds,
            endpoint_url="https://example.invalid/chat",
        )
        super().__init__(cfg)
        self._handler = handler
        self.response_text = response_text
        self.calls: list[str] = []

    async def generate(
        self,
        prompt: str,
        timeout: float | None = None,
    ) -> ProviderResult:
        self.calls.append(prompt)
        if self._handler is not None:
            outcome = self._handler(prompt)
            if isinstance(outcome, BaseException):
                raise outcome
            text = outcome
        else:
            text = self.response_text
        return ProviderResult(
            provider_name=self.name,
            tier=self.tier,
            raw_text=text,
            latency_ms=12.5,
        )


@pytest.fixture
def fake_clock() -> FakeClock:
    return FakeClock()
