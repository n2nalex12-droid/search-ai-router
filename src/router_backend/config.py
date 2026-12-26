"""Pydantic configuration models and YAML loader."""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any, Literal

import yaml
from pydantic import BaseModel, Field, field_validator

DEFAULT_CAPTCHA_INDICATORS: tuple[str, ...] = (
    "captcha",
    "verify you are human",
    "unusual traffic",
    "cf-challenge",
    "challenge-platform",
    "recaptcha",
    "hcaptcha",
)


class ServerConfig(BaseModel):
    """FastAPI server settings."""

    host: str = "127.0.0.1"
    port: int = Field(default=8000, ge=1, le=65535)
    log_level: str = "INFO"


class CompilerConfig(BaseModel):
    """Single-shot prompt compiler budgets."""

    max_prompt_chars: int = Field(default=12000, ge=256)
    max_history_messages: int = Field(default=12, ge=1)
    max_tool_output_chars: int = Field(default=2000, ge=64)


class RouterConfig(BaseModel):
    """Multi-provider routing and cooldown settings."""

    max_attempts_per_request: int = Field(default=6, ge=1)
    default_cooldown_seconds: int = Field(default=300, ge=1)
    captcha_cooldown_seconds: int = Field(default=600, ge=1)


class BrowserPoolConfig(BaseModel):
    """Lazy Playwright Chromium pool configuration."""

    headless: bool = True
    max_concurrent_pages: int = Field(default=2, ge=1, le=16)
    idle_shutdown_seconds: int = Field(default=180, ge=5)
    navigation_timeout_ms: int = Field(default=20000, ge=1000)
    response_timeout_ms: int = Field(default=30000, ge=1000)
    user_agent: str = (
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    )
    locale: str = "en-US"
    viewport_width: int = Field(default=1280, ge=320)
    viewport_height: int = Field(default=800, ge=240)
    poll_interval_ms: int = Field(default=400, ge=50)
    stable_checks_required: int = Field(default=2, ge=1)


class ProviderSelectors(BaseModel):
    """Externalized DOM selectors and block indicators for Tier 2 browser adapters."""

    input_box: str
    submit_button: str
    response_container: str
    captcha_indicators: list[str] = Field(
        default_factory=lambda: list(DEFAULT_CAPTCHA_INDICATORS)
    )


class ProviderConfig(BaseModel):
    """Configuration for a single Search-AI provider adapter."""

    name: str
    type: Literal["duckduckgo", "brave", "bing_copilot", "google_ai", "pollinations_ai", "llm7_ai"]
    tier: Literal[1, 2]
    enabled: bool = True
    timeout_seconds: float = Field(default=20.0, gt=0.0)
    cooldown_seconds: int = Field(default=300, ge=1)
    endpoint_url: str
    status_url: str | None = None
    model_hint: str | None = None
    headers: dict[str, str] = Field(default_factory=dict)
    captcha_indicators: list[str] = Field(
        default_factory=lambda: list(DEFAULT_CAPTCHA_INDICATORS)
    )
    selectors: ProviderSelectors | None = None

    @field_validator("name")
    @classmethod
    def validate_name(cls, value: str) -> str:
        cleaned = value.strip()
        if not cleaned:
            raise ValueError("Provider name must not be empty")
        return cleaned

    def all_captcha_indicators(self) -> list[str]:
        """Return deduplicated lowercase block/CAPTCHA indicators."""
        combined: list[str] = []
        seen: set[str] = set()
        sources: list[str] = list(self.captcha_indicators)
        if self.selectors is not None:
            sources.extend(self.selectors.captcha_indicators)
        for item in sources:
            lowered = item.strip().lower()
            if lowered and lowered not in seen:
                seen.add(lowered)
                combined.append(lowered)
        return combined


class AppConfig(BaseModel):
    """Root application configuration validated from config.yaml."""

    server: ServerConfig = Field(default_factory=ServerConfig)
    compiler: CompilerConfig = Field(default_factory=CompilerConfig)
    router: RouterConfig = Field(default_factory=RouterConfig)
    browser_pool: BrowserPoolConfig = Field(default_factory=BrowserPoolConfig)
    providers: list[ProviderConfig] = Field(default_factory=list)

    @field_validator("providers")
    @classmethod
    def validate_unique_names(cls, providers: list[ProviderConfig]) -> list[ProviderConfig]:
        seen: set[str] = set()
        for p in providers:
            if p.name in seen:
                raise ValueError(f"Duplicate provider name in config: {p.name}")
            seen.add(p.name)
        return providers


def resolve_config_path(config_path: str | Path | None = None) -> Path:
    """Resolve configuration file path from explicit arg, CONFIG_PATH env, or default."""
    if config_path is not None:
        return Path(config_path).expanduser().resolve()
    env_path = os.getenv("CONFIG_PATH")
    if env_path:
        return Path(env_path).expanduser().resolve()
    return Path(__file__).resolve().parents[2] / "config.yaml"


def load_config(config_path: str | Path | None = None) -> AppConfig:
    """Load and validate config.yaml into an AppConfig instance."""
    path = resolve_config_path(config_path)
    if not path.exists():
        raise FileNotFoundError(f"Configuration file not found: {path}")
    raw_text = path.read_text(encoding="utf-8")
    data: Any = yaml.safe_load(raw_text) or {}
    if not isinstance(data, dict):
        raise ValueError(f"Configuration root must be a YAML mapping: {path}")
    return AppConfig.model_validate(data)
