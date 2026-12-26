"""Abstract base provider contract with shared CAPTCHA/block detection."""

from __future__ import annotations

from abc import ABC, abstractmethod

from router_backend.config import ProviderConfig
from router_backend.exceptions import (
    CaptchaDetectedError,
    ProviderUnavailableError,
    RateLimitError,
)
from router_backend.schemas.internal import ProviderResult


class BaseProvider(ABC):
    """Base interface implemented by all Tier 1 (HTTP) and Tier 2 (Browser) adapters."""

    def __init__(self, config: ProviderConfig) -> None:
        self.config = config
        self.name: str = config.name
        self.tier: int = config.tier
        self._indicators: tuple[str, ...] = tuple(config.all_captcha_indicators())

    @abstractmethod
    async def generate(
        self,
        prompt: str,
        timeout: float | None = None,
    ) -> ProviderResult:
        """Execute a single-shot prompt and return normalized text output."""

    async def close(self) -> None:
        """Release any adapter-specific resources."""
        return None

    def check_response_status(self, status_code: int, body_preview: str = "") -> None:
        """Raise typed ProviderError immediately for block/rate-limit/server HTTP statuses."""
        if status_code == 429:
            raise RateLimitError(
                self.name,
                f"HTTP 429 rate limited: {body_preview[:160]}".strip(),
            )
        if status_code == 403:
            if self.contains_captcha_indicator(body_preview):
                raise CaptchaDetectedError(
                    self.name,
                    f"HTTP 403 CAPTCHA/challenge detected: {body_preview[:160]}".strip(),
                )
            raise ProviderUnavailableError(
                self.name,
                f"HTTP 403 forbidden/blocked: {body_preview[:160]}".strip(),
            )
        if status_code == 503:
            if self.contains_captcha_indicator(body_preview):
                raise CaptchaDetectedError(
                    self.name,
                    f"HTTP 503 challenge detected: {body_preview[:160]}".strip(),
                )
            raise ProviderUnavailableError(
                self.name,
                f"HTTP 503 service unavailable: {body_preview[:160]}".strip(),
            )
        if status_code >= 500:
            raise ProviderUnavailableError(
                self.name,
                f"HTTP {status_code} upstream error",
            )
        if status_code >= 400:
            raise ProviderUnavailableError(
                self.name,
                f"HTTP {status_code} unexpected client error: {body_preview[:160]}".strip(),
            )

    def contains_captcha_indicator(self, text: str) -> bool:
        """Return True if text/HTML matches any configured block/CAPTCHA indicator."""
        if not text:
            return False
        lowered = text.lower()
        return any(indicator in lowered for indicator in self._indicators)

    def assert_no_captcha(self, text: str, context: str = "response") -> None:
        """Raise CaptchaDetectedError immediately if a block or CAPTCHA indicator is present."""
        if self.contains_captcha_indicator(text):
            raise CaptchaDetectedError(
                self.name,
                f"CAPTCHA or anti-bot block detected in {context}",
            )
