"""Tier 1 zero-key OpenAI-compatible HTTP AI adapter (Pollinations / LLM7)."""

from __future__ import annotations

import json
import re
import time

import httpx

from router_backend.config import ProviderConfig
from router_backend.exceptions import (
    EmptyResponseError,
    ProviderTimeoutError,
    ProviderUnavailableError,
    RateLimitError,
)
from router_backend.providers.base import BaseProvider
from router_backend.schemas.internal import ProviderResult

_RETRY_AFTER_RE = re.compile(r"retry\s+(?:after|in)\s+(\d+)\s*s", re.IGNORECASE)


def _parse_retry_seconds(body: str, fallback: int) -> int:
    match = _RETRY_AFTER_RE.search(body or "")
    if match:
        val = int(match.group(1))
        if 0 < val <= 3600:
            return val
    return fallback


class OpenAIWebAIProvider(BaseProvider):
    """Lightweight async adapter for zero-key OpenAI-compatible AI web endpoints."""

    def __init__(self, config: ProviderConfig, client: httpx.AsyncClient) -> None:
        super().__init__(config)
        self._client = client

    async def generate(
        self,
        prompt: str,
        timeout: float | None = None,
    ) -> ProviderResult:
        effective_timeout = timeout or self.config.timeout_seconds
        headers = {
            "Accept": "application/json",
            "Content-Type": "application/json",
            "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/128.0.0.0 Mobile Safari/537.36",
            **self.config.headers,
        }
        payload = {
            "model": self.config.model_hint or "openai-fast",
            "messages": [{"role": "user", "content": prompt}],
        }

        started = time.monotonic()
        try:
            resp = await self._client.post(
                self.config.endpoint_url,
                headers=headers,
                json=payload,
                timeout=effective_timeout,
            )
        except httpx.TimeoutException as exc:
            raise ProviderTimeoutError(
                self.name, f"AI request timed out after {effective_timeout}s"
            ) from exc
        except httpx.HTTPError as exc:
            raise ProviderUnavailableError(
                self.name, f"HTTP transport error: {exc}"
            ) from exc

        body_text = resp.text
        if resp.status_code in (402, 429):
            retry_s = _parse_retry_seconds(body_text, self.config.cooldown_seconds)
            raise RateLimitError(
                self.name,
                f"Free AI cooldown (retry in {retry_s}s)",
                cooldown_override=retry_s,
            )

        self.check_response_status(resp.status_code, body_text)
        self.assert_no_captcha(body_text, context="AI HTTP response")

        content = ""
        try:
            data = json.loads(body_text)
            choices = data.get("choices")
            if isinstance(choices, list) and choices:
                msg = choices[0].get("message") or {}
                if isinstance(msg.get("content"), str):
                    content = msg["content"].strip()
        except json.JSONDecodeError:
            content = body_text.strip()

        if not content:
            raise EmptyResponseError(self.name, "Empty AI completion response")

        latency_ms = round((time.monotonic() - started) * 1000.0, 2)
        return ProviderResult(
            provider_name=self.name,
            tier=self.tier,
            raw_text=content,
            latency_ms=latency_ms,
            metadata={"status_code": resp.status_code},
        )
