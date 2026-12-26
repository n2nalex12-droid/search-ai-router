"""Tier 1 fast async HTTP adapter for Brave Search AI."""

from __future__ import annotations

import html
import json
import re
import time

import httpx

from router_backend.config import ProviderConfig
from router_backend.exceptions import (
    EmptyResponseError,
    ProviderTimeoutError,
    ProviderUnavailableError,
)
from router_backend.providers.base import BaseProvider
from router_backend.schemas.internal import ProviderResult

_SCRIPT_STYLE_RE = re.compile(r"<(script|style)[^>]*>.*?</\1>", re.DOTALL | re.IGNORECASE)
_AI_BLOCK_RE = re.compile(
    r'<(?:div|section|article)[^>]*(?:id|class|data-testid)=["\'][^"\']*'
    r'(?:summarizer|answer|ai-answer|llm)[^"\']*["\'][^>]*>(.*?)</(?:div|section|article)>',
    re.DOTALL | re.IGNORECASE,
)
_TAG_RE = re.compile(r"<[^>]+>")


def _strip_html(fragment: str) -> str:
    no_scripts = _SCRIPT_STYLE_RE.sub(" ", fragment)
    no_tags = _TAG_RE.sub(" ", no_scripts)
    unescaped = html.unescape(no_tags)
    return re.sub(r"\s+", " ", unescaped).strip()


def _parse_brave_response(body: str, content_type: str) -> str:
    stripped = body.strip()
    if not stripped:
        return ""

    if "json" in content_type.lower() or stripped.startswith("{"):
        try:
            data = json.loads(stripped)
            if isinstance(data, dict):
                for key in ("answer", "summary", "content", "message", "text"):
                    val = data.get(key)
                    if isinstance(val, str) and val.strip():
                        return val.strip()
                # Check nested summarizer payloads
                summarizer = data.get("summarizer")
                if isinstance(summarizer, dict):
                    for key in ("answer", "text", "summary"):
                        val = summarizer.get(key)
                        if isinstance(val, str) and val.strip():
                            return val.strip()
        except json.JSONDecodeError:
            pass

    match = _AI_BLOCK_RE.search(body)
    if match:
        extracted = _strip_html(match.group(1))
        if extracted:
            return extracted

    # If the response looks like plain text rather than full HTML page
    if "<html" not in stripped.lower() and "<!doctype" not in stripped.lower():
        return stripped

    return ""


class BraveProvider(BaseProvider):
    """Lightweight httpx.AsyncClient adapter for Brave Search AI."""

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
            "Accept": "application/json, text/html;q=0.9, */*;q=0.8",
            "Content-Type": "application/json",
            **self.config.headers,
        }

        started = time.monotonic()
        try:
            resp = await self._client.post(
                self.config.endpoint_url,
                headers=headers,
                json={"q": prompt, "query": prompt},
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

        content_type = resp.headers.get("content-type", "")
        parsed_text = _parse_brave_response(body_text, content_type)
        if not parsed_text:
            raise EmptyResponseError(
                self.name, "No AI answer extracted from Brave response"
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
