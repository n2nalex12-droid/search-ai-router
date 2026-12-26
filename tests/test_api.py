"""End-to-end FastAPI tests using httpx ASGITransport and mocked providers."""

from __future__ import annotations

import json

import httpx
import pytest
from httpx import ASGITransport

from router_backend.config import CompilerConfig, RouterConfig
from router_backend.core.compiler import PromptCompiler
from router_backend.core.router import SearchAIRouter
from router_backend.exceptions import CaptchaDetectedError
from router_backend.main import create_app
from tests.conftest import FakeClock, FakeProvider


def _make_test_app(providers: list[FakeProvider], clock: FakeClock):
    app = create_app()
    app.state.compiler = PromptCompiler(CompilerConfig())
    app.state.router = SearchAIRouter(
        providers=providers,
        config=RouterConfig(
            max_attempts_per_request=4,
            default_cooldown_seconds=120,
            captcha_cooldown_seconds=240,
        ),
        clock=clock,
    )
    return app


@pytest.mark.asyncio
async def test_health_and_models_endpoints(fake_clock: FakeClock) -> None:
    app = _make_test_app(
        [
            FakeProvider("duckduckgo", tier=1),
            FakeProvider("brave", tier=1),
        ],
        clock=fake_clock,
    )
    transport = ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        h_resp = await client.get("/health")
        assert h_resp.status_code == 200
        h_data = h_resp.json()
        assert h_data["status"] == "ok"
        assert h_data["healthy_providers"] == 2
        assert h_data["total_providers"] == 2

        m_resp = await client.get("/v1/models")
        assert m_resp.status_code == 200
        ids = [item["id"] for item in m_resp.json()["data"]]
        assert "auto" in ids
        assert "search-ai-auto" in ids
        assert "search-ai/duckduckgo" in ids
        assert "search-ai/brave" in ids


@pytest.mark.asyncio
async def test_chat_completions_non_streaming_text(fake_clock: FakeClock) -> None:
    app = _make_test_app(
        [FakeProvider("duckduckgo", tier=1, response_text="FastAPI is async.")],
        clock=fake_clock,
    )
    transport = ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        # Works without Authorization header as well as with arbitrary Bearer token
        resp = await client.post(
            "/v1/chat/completions",
            headers={"Authorization": "Bearer local-none"},
            json={
                "model": "auto",
                "messages": [{"role": "user", "content": "What is FastAPI?"}],
            },
        )
        assert resp.status_code == 200
        data = resp.json()
        assert data["object"] == "chat.completion"
        assert data["model"] == "search-ai/duckduckgo"
        assert data["choices"][0]["finish_reason"] == "stop"
        assert data["choices"][0]["message"]["content"] == "FastAPI is async."
        assert data["usage"]["total_tokens"] > 0


@pytest.mark.asyncio
async def test_chat_completions_tool_call_response(fake_clock: FakeClock) -> None:
    tool_reply = (
        "Here you go:\n```json\n"
        '{"type": "tool_calls", "tool_calls": [{"name": "get_time", "arguments": {"tz": "UTC"}}]}\n'
        "```"
    )
    app = _make_test_app(
        [FakeProvider("brave", tier=1, response_text=tool_reply)],
        clock=fake_clock,
    )
    transport = ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        resp = await client.post(
            "/v1/chat/completions",
            json={
                "model": "auto",
                "messages": [{"role": "user", "content": "What time is it in UTC?"}],
                "tools": [
                    {
                        "type": "function",
                        "function": {
                            "name": "get_time",
                            "description": "Get time",
                            "parameters": {
                                "type": "object",
                                "properties": {"tz": {"type": "string"}},
                            },
                        },
                    }
                ],
            },
        )
        assert resp.status_code == 200
        data = resp.json()
        choice = data["choices"][0]
        assert choice["finish_reason"] == "tool_calls"
        tool_calls = choice["message"]["tool_calls"]
        assert len(tool_calls) == 1
        assert tool_calls[0]["id"].startswith("call_")
        assert tool_calls[0]["function"]["name"] == "get_time"
        assert json.loads(tool_calls[0]["function"]["arguments"]) == {"tz": "UTC"}


@pytest.mark.asyncio
async def test_chat_completions_sse_streaming(fake_clock: FakeClock) -> None:
    app = _make_test_app(
        [FakeProvider("duckduckgo", tier=1, response_text="Streamed hello world!")],
        clock=fake_clock,
    )
    transport = ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        resp = await client.post(
            "/v1/chat/completions",
            json={
                "model": "auto",
                "stream": True,
                "messages": [{"role": "user", "content": "Say hi"}],
            },
        )
        assert resp.status_code == 200
        assert "text/event-stream" in resp.headers.get("content-type", "")
        body = resp.text
        assert "data: [DONE]\n\n" in body
        assert '"object": "chat.completion.chunk"' in body
        assert "Streamed hello world!" in body


@pytest.mark.asyncio
async def test_chat_completions_returns_503_with_retry_after_on_exhaustion(
    fake_clock: FakeClock,
) -> None:
    p1 = FakeProvider(
        "duckduckgo",
        tier=1,
        cooldown_seconds=90,
        handler=lambda _: CaptchaDetectedError("duckduckgo", "blocked"),
    )
    app = _make_test_app([p1], clock=fake_clock)
    transport = ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        resp = await client.post(
            "/v1/chat/completions",
            json={
                "model": "auto",
                "messages": [{"role": "user", "content": "hello"}],
            },
        )
        assert resp.status_code == 503
        assert int(resp.headers["Retry-After"]) == 240
        err = resp.json()["error"]
        assert err["code"] == "providers_exhausted"
