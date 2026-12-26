"""Tier 1 fast async HTTP adapter for DuckDuckGo AI Chat."""

from __future__ import annotations

import json
import time
from typing import Any

import httpx

from router_backend.config import ProviderConfig
from router_backend.exceptions import (
    EmptyResponseError,
    ProviderTimeoutError,
    ProviderUnavailableError,
)
from router_backend.providers.base import BaseProvider
from router_backend.schemas.internal import ProviderResult


def _parse_ddg_stream_body(body: str) -> str:
    """Extract concatenated assistant text from DuckDuckGo SSE or JSON responses."""
    stripped = body.strip()
    if not stripped:
        return ""

    # Handle plain JSON response format if returned by mock or updated endpoint
    if stripped.startswith("{"):
        try:
            data = json.loads(stripped)
            if isinstance(data, dict):
                for key in ("message", "content", "answer", "text"):
                    val = data.get(key)
                    if isinstance(val, str) and val.strip():
                        return val.strip()
                choices = data.get("choices")
                if isinstance(choices, list) and choices:
                    msg = choices[0].get("message") or {}
                    if isinstance(msg.get("content"), str):
                        return msg["content"].strip()
        except json.JSONDecodeError:
            pass

    # Handle SSE `data: {"message": "..."}` lines
    chunks: list[str] = []
    for raw_line in body.splitlines():
        line = raw_line.strip()
        if not line.startswith("data:"):
            continue
        payload = line[5:].strip()
        if not payload or payload == "[DONE]":
            continue
        try:
            obj: Any = json.loads(payload)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict):
            msg = obj.get("message")
            if isinstance(msg, str):
                chunks.append(msg)
            elif isinstance(obj.get("content"), str):
                chunks.append(obj["content"])
    return "".join(chunks).strip()


class DuckDuckGoProvider(BaseProvider):
    """Lightweight httpx.AsyncClient adapter for DuckDuckGo AI."""

    def __init__(self, config: ProviderConfig, client: httpx.AsyncClient) -> None:
        super().__init__(config)
        self._client = client

    async def _fetch_vqd_token(
        self,
        headers: dict[str, str],
        timeout: float,
    ) -> str | None:
        """Fetch optional x-vqd-4 session token from configured status_url."""
        if not self.config.status_url:
            return None
        token_headers = {**headers, "x-vqd-accept": "1"}
        try:
            resp = await self._client.get(
                self.config.status_url,
                headers=token_headers,
                timeout=timeout,
            )
            self.check_response_status(resp.status_code, resp.text)
            return resp.headers.get("x-vqd-4") or resp.headers.get("X-Vqd-4")
        except (httpx.TimeoutException,) as exc:
            raise ProviderTimeoutError(self.name, f"VQD token timeout: {exc}") from exc
        except httpx.HTTPError as exc:
            raise ProviderUnavailableError(
                self.name, f"VQD token request failed: {exc}"
            ) from exc

    async def generate(
        self,
        prompt: str,
        timeout: float | None = None,
    ) -> ProviderResult:
        effective_timeout = timeout or self.config.timeout_seconds
        headers = {
            "Accept": "text/event-stream, application/json",
            "Content-Type": "application/json",
            **self.config.headers,
        }

        started = time.monotonic()
        vqd = await self._fetch_vqd_token(headers, effective_timeout)
        if vqd:
            headers["x-vqd-4"] = vqd

        payload = {
            "model": self.config.model_hint or "gpt-4o-mini",
            "messages": [{"role": "user", "content": prompt}],
        }

        try:
            resp = await self._client.post(
                self.config.endpoint_url,
                headers=headers,
                json=payload,
                timeout=effective_timeout,
            )
        except httpx.TimeoutException as exc:
            raise ProviderTimeoutError(
                self.name, f"Request timed out after {effective_timeout}s"
            ) from exc
        except httpx.HTTPError as exc:
            raise ProviderUnavailableError(
                self.name, f"HTTP transport error: {exc}"
            ) from exc

        body_text = resp.text
        self.check_response_status(resp.status_code, body_text)
        self.assert_no_captcha(body_text, context="HTTP response body")

        parsed_text = _parse_ddg_stream_body(body_text)
        if not parsed_text:
            raise EmptyResponseError(
                self.name, "No assistant content found in DuckDuckGo response"
            )
        self.assert_no_captcha(parsed_text, context="parsed answer")

        latency_ms = round((time.monotonic() - started) * 1000.0, 2)
        return ProviderResult(
            provider_name=self.name,
            tier=self.tier,
            raw_text=parsed_text,
            latency_ms=latency_ms,
            metadata={"status_code": resp.status_code},
        )
