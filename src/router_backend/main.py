"""OpenAI-compatible FastAPI server for the local Search-AI Router."""

from __future__ import annotations

import json
import time
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from typing import Any
from uuid import uuid4

import httpx
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse

from router_backend.config import AppConfig, load_config
from router_backend.core.browser_pool import BrowserPool
from router_backend.core.compiler import PromptCompiler
from router_backend.core.parser import parse_provider_response
from router_backend.core.router import SearchAIRouter
from router_backend.exceptions import AllProvidersExhaustedError
from router_backend.logging_config import configure_logging
from router_backend.providers.registry import load_enabled_providers
from router_backend.schemas.internal import HealthSnapshot, ParsedCompletion
from router_backend.schemas.openai import (
    ChatCompletionChoice,
    ChatCompletionRequest,
    ChatCompletionResponse,
    ChoiceMessage,
    ModelCard,
    ModelListResponse,
    OpenAIErrorDetail,
    OpenAIErrorResponse,
    ToolCall,
    ToolCallFunction,
    UsageInfo,
)

VIRTUAL_MODEL_IDS: tuple[str, ...] = ("auto", "search-ai-auto")


def _estimate_tokens(text: str) -> int:
    """Lightweight deterministic token estimate (~4 chars/token)."""
    if not text:
        return 0
    return max(1, (len(text) + 3) // 4)


def _map_tool_calls(parsed: ParsedCompletion) -> list[ToolCall] | None:
    if not parsed.tool_calls:
        return None
    return [
        ToolCall(
            id=tc.id,
            type="function",
            function=ToolCallFunction(
                name=tc.name,
                arguments=tc.arguments_json,
            ),
        )
        for tc in parsed.tool_calls
    ]


def _resolve_preferred_provider(model: str, known_names: set[str]) -> str | None:
    normalized = (model or "").strip()
    if normalized in {"", *VIRTUAL_MODEL_IDS}:
        return None
    if normalized.startswith("search-ai/"):
        normalized = normalized.split("/", 1)[1]
    if normalized in known_names:
        return normalized
    return None


def _build_sse_stream(
    completion_id: str,
    created: int,
    model_name: str,
    parsed: ParsedCompletion,
) -> AsyncIterator[str]:
    async def _gen() -> AsyncIterator[str]:
        def _chunk(delta: dict[str, Any], finish_reason: str | None = None) -> str:
            payload = {
                "id": completion_id,
                "object": "chat.completion.chunk",
                "created": created,
                "model": model_name,
                "choices": [
                    {
                        "index": 0,
                        "delta": delta,
                        "finish_reason": finish_reason,
                    }
                ],
            }
            return f"data: {json.dumps(payload, ensure_ascii=False)}\n\n"

        # 1. Role delta
        yield _chunk({"role": "assistant"})

        # 2. Content or tool_calls deltas
        if parsed.tool_calls:
            tool_deltas = [
                {
                    "index": idx,
                    "id": tc.id,
                    "type": "function",
                    "function": {
                        "name": tc.name,
                        "arguments": tc.arguments_json,
                    },
                }
                for idx, tc in enumerate(parsed.tool_calls)
            ]
            yield _chunk({"tool_calls": tool_deltas})
        elif parsed.content:
            # Emit in modest chunks for realistic SSE streaming compatibility
            text = parsed.content
            chunk_size = 64
            for offset in range(0, len(text), chunk_size):
                yield _chunk({"content": text[offset : offset + chunk_size]})

        # 3. Terminal stop chunk + [DONE]
        yield _chunk({}, finish_reason=parsed.finish_reason)
        yield "data: [DONE]\n\n"

    return _gen()


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    """Initialize config, pooled httpx client, lazy BrowserPool, and router."""
    config: AppConfig = load_config()
    configure_logging(config.server.log_level)

    http_client = httpx.AsyncClient(
        http2=False,
        follow_redirects=True,
        limits=httpx.Limits(max_keepalive_connections=20, max_connections=40),
        timeout=httpx.Timeout(connect=10.0, read=30.0, write=10.0, pool=5.0),
    )
    browser_pool = BrowserPool(config=config.browser_pool)
    providers = load_enabled_providers(config, http_client, browser_pool)
    router = SearchAIRouter(providers=providers, config=config.router)
    compiler = PromptCompiler(config=config.compiler)

    app.state.config = config
    app.state.http_client = http_client
    app.state.browser_pool = browser_pool
    app.state.router = router
    app.state.compiler = compiler

    try:
        yield
    finally:
        await router.close()
        await browser_pool.close()
        await http_client.aclose()


def create_app() -> FastAPI:
    """Create and configure the FastAPI application."""
    application = FastAPI(
        title="Local Multi-Provider Search-AI Router",
        version="1.0.0",
        description="OpenAI-compatible local agent backend backed by web Search-AI adapters (zero paid LLM keys).",
        lifespan=lifespan,
    )

    @application.get("/health", response_model=HealthSnapshot)
    async def health(request: Request) -> HealthSnapshot:
        router: SearchAIRouter = request.app.state.router
        return router.get_health_snapshot()

    @application.get("/v1/models", response_model=ModelListResponse)
    async def list_models(request: Request) -> ModelListResponse:
        router: SearchAIRouter = request.app.state.router
        created = int(time.time())
        cards: list[ModelCard] = [
            ModelCard(id=vid, created=created, owned_by="search-ai-router")
            for vid in VIRTUAL_MODEL_IDS
        ]
        for provider in router.providers:
            cards.append(
                ModelCard(
                    id=f"search-ai/{provider.name}",
                    created=created,
                    owned_by=provider.name,
                )
            )
        return ModelListResponse(data=cards)

    @application.post("/v1/chat/completions")
    async def chat_completions(
        payload: ChatCompletionRequest,
        request: Request,
    ) -> Any:
        # Accept any or no Authorization: Bearer <token> header without rejecting.
        _ = request.headers.get("authorization")

        compiler: PromptCompiler = request.app.state.compiler
        router: SearchAIRouter = request.app.state.router

        compiled_prompt = compiler.compile(payload)
        known_names = {p.name for p in router.providers}
        preferred = _resolve_preferred_provider(payload.model, known_names)

        try:
            result = await router.route_request(
                compiled_prompt=compiled_prompt,
                preferred_provider=preferred,
            )
        except AllProvidersExhaustedError as exc:
            error_body = OpenAIErrorResponse(
                error=OpenAIErrorDetail(
                    message=exc.message,
                    type="service_unavailable",
                    code="providers_exhausted",
                )
            )
            return JSONResponse(
                status_code=503,
                headers={"Retry-After": str(exc.retry_after_seconds)},
                content=error_body.model_dump(),
            )
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

        parsed = parse_provider_response(result.raw_text, tools=payload.tools)
        completion_id = f"chatcmpl-{uuid4().hex[:16]}"
        created = int(time.time())
        model_label = f"search-ai/{result.provider_name}"

        if payload.stream:
            return StreamingResponse(
                _build_sse_stream(
                    completion_id=completion_id,
                    created=created,
                    model_name=model_label,
                    parsed=parsed,
                ),
                media_type="text/event-stream",
                headers={
                    "Cache-Control": "no-cache",
                    "Connection": "keep-alive",
                    "X-Accel-Buffering": "no",
                },
            )

        tool_calls = _map_tool_calls(parsed)
        prompt_tokens = _estimate_tokens(compiled_prompt)
        completion_text = parsed.content or (
            json.dumps([tc.model_dump() for tc in tool_calls]) if tool_calls else ""
        )
        completion_tokens = _estimate_tokens(completion_text)

        return ChatCompletionResponse(
            id=completion_id,
            created=created,
            model=model_label,
            choices=[
                ChatCompletionChoice(
                    index=0,
                    message=ChoiceMessage(
                        content=parsed.content,
                        tool_calls=tool_calls,
                    ),
                    finish_reason=parsed.finish_reason,
                )
            ],
            usage=UsageInfo(
                prompt_tokens=prompt_tokens,
                completion_tokens=completion_tokens,
                total_tokens=prompt_tokens + completion_tokens,
            ),
        )

    return application


app = create_app()
