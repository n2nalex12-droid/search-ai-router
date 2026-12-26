"""Custom exception hierarchy for provider errors and routing exhaustion."""

from __future__ import annotations


class ProviderError(Exception):
    """Base error raised by a Search-AI provider adapter on recoverable failure."""

    def __init__(
        self,
        provider_name: str,
        reason: str,
        cooldown_override: int | None = None,
    ) -> None:
        self.provider_name = provider_name
        self.reason = reason
        self.cooldown_override = cooldown_override
        super().__init__(f"[{provider_name}] {reason}")


class CaptchaDetectedError(ProviderError):
    """Raised when a CAPTCHA, anti-bot challenge, or soft block is detected."""


class RateLimitError(ProviderError):
    """Raised when a provider returns HTTP 429 or rate-limit messaging."""


class ProviderTimeoutError(ProviderError):
    """Raised when a provider request or browser wait times out."""


class EmptyResponseError(ProviderError):
    """Raised when a provider succeeds transport-wise but yields empty output."""


class ProviderUnavailableError(ProviderError):
    """Raised when a provider cannot be reached, crashes, or returns 5xx/403."""


class AllProvidersExhaustedError(Exception):
    """Raised when every enabled provider is currently in cooldown or failed."""

    def __init__(
        self,
        retry_after_seconds: int,
        message: str = "All search-AI providers are temporarily unavailable or on cooldown.",
    ) -> None:
        self.retry_after_seconds = max(1, int(retry_after_seconds))
        self.message = message
        super().__init__(f"{message} Retry after {self.retry_after_seconds}s.")
