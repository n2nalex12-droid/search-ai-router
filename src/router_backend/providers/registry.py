"""Factory registry instantiating enabled Search-AI provider adapters from config."""

from __future__ import annotations

import httpx

from router_backend.config import AppConfig, ProviderConfig
from router_backend.core.browser_pool import BrowserPool
from router_backend.providers.base import BaseProvider
from router_backend.providers.browser.bing_copilot import BingCopilotProvider
from router_backend.providers.browser.google_ai import GoogleAIProvider
from router_backend.providers.http.brave import BraveProvider
from router_backend.providers.http.duckduckgo import DuckDuckGoProvider
from router_backend.providers.http.pollinations import OpenAIWebAIProvider


def build_provider(
    provider_config: ProviderConfig,
    http_client: httpx.AsyncClient,
    browser_pool: BrowserPool,
    app_config: AppConfig,
) -> BaseProvider:
    """Instantiate a single provider adapter based on its configured type."""
    if provider_config.type in ("pollinations_ai", "llm7_ai"):
        return OpenAIWebAIProvider(provider_config, client=http_client)
    if provider_config.type == "duckduckgo":
        return DuckDuckGoProvider(provider_config, client=http_client)
    if provider_config.type == "brave":
        return BraveProvider(provider_config, client=http_client)
    if provider_config.type == "bing_copilot":
        return BingCopilotProvider(
            provider_config,
            browser_pool=browser_pool,
            pool_config=app_config.browser_pool,
        )
    if provider_config.type == "google_ai":
        return GoogleAIProvider(
            provider_config,
            browser_pool=browser_pool,
            pool_config=app_config.browser_pool,
        )
    raise ValueError(f"Unsupported provider type: {provider_config.type}")


def load_enabled_providers(
    app_config: AppConfig,
    http_client: httpx.AsyncClient,
    browser_pool: BrowserPool,
) -> list[BaseProvider]:
    """Load all enabled providers from AppConfig in declaration order."""
    providers: list[BaseProvider] = []
    for p_cfg in app_config.providers:
        if not p_cfg.enabled:
            continue
        providers.append(
            build_provider(p_cfg, http_client, browser_pool, app_config)
        )
    return providers
