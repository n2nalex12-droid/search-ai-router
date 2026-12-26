"""Tiered round-robin multi-provider router with circuit-breaker cooldowns."""

from __future__ import annotations

import asyncio
import logging
import time
from collections.abc import Callable, Sequence
from typing import Literal

from router_backend.config import RouterConfig
from router_backend.exceptions import (
    AllProvidersExhaustedError,
    CaptchaDetectedError,
    EmptyResponseError,
    ProviderError,
)
from router_backend.logging_config import log_event
from router_backend.providers.base import BaseProvider
from router_backend.schemas.internal import (
    HealthSnapshot,
    ProviderHealthItem,
    ProviderResult,
    ProviderState,
)

logger = logging.getLogger("router_backend.router")


class SearchAIRouter:
    """Async-safe Tier 1 (HTTP) -> Tier 2 (Browser) round-robin rotation engine."""

    def __init__(
        self,
        providers: Sequence[BaseProvider],
        config: RouterConfig | None = None,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._config = config or RouterConfig()
        self._clock = clock
        self._lock = asyncio.Lock()

        self._providers: dict[str, BaseProvider] = {p.name: p for p in providers}
        self._tier_lists: dict[int, list[str]] = {
            1: [p.name for p in providers if p.tier == 1],
            2: [p.name for p in providers if p.tier == 2],
        }
        self._cursors: dict[int, int] = {1: 0, 2: 0}
        self._states: dict[str, ProviderState] = {
            p.name: ProviderState(name=p.name, tier=p.tier) for p in providers
        }

    @property
    def providers(self) -> list[BaseProvider]:
        return list(self._providers.values())

    def _refresh_cooldowns_locked(self, now: float) -> None:
        """Restore any provider whose cooldown timestamp has expired back to HEALTHY."""
        for state in self._states.values():
            if state.status == "COOLDOWN" and now >= state.cooldown_until:
                state.status = "HEALTHY"
                state.cooldown_until = 0.0
                log_event(
                    logger,
                    "provider_recovered",
                    provider=state.name,
                    tier=state.tier,
                )

    def _build_candidates_locked(
        self,
        now: float,
        preferred_provider: str | None = None,
    ) -> list[str]:
        """Build ordered candidate list: healthy Tier 1 RR, then healthy Tier 2 RR."""
        self._refresh_cooldowns_locked(now)

        ordered: list[str] = []
        for tier in (1, 2):
            names = self._tier_lists.get(tier, [])
            if not names:
                continue
            start_idx = self._cursors[tier] % len(names)
            healthy_in_tier: list[str] = []
            for offset in range(len(names)):
                idx = (start_idx + offset) % len(names)
                name = names[idx]
                if self._states[name].status == "HEALTHY":
                    healthy_in_tier.append(name)
            if healthy_in_tier:
                first_name = healthy_in_tier[0]
                first_idx = names.index(first_name)
                self._cursors[tier] = (first_idx + 1) % len(names)
                ordered.extend(healthy_in_tier)

        if preferred_provider and preferred_provider in self._states:
            if self._states[preferred_provider].status == "HEALTHY":
                if preferred_provider in ordered:
                    ordered.remove(preferred_provider)
                ordered.insert(0, preferred_provider)

        return ordered

    def _retry_after_locked(self, now: float) -> int:
        """Compute seconds until the earliest provider leaves cooldown."""
        if not self._states:
            return max(1, self._config.default_cooldown_seconds)
        cooldowns = [
            state.cooldown_until
            for state in self._states.values()
            if state.status == "COOLDOWN"
        ]
        if not cooldowns:
            return max(1, self._config.default_cooldown_seconds)
        earliest = min(cooldowns)
        return max(1, int(round(earliest - now)))

    def _cooldown_duration_for(
        self,
        provider: BaseProvider,
        error: ProviderError,
    ) -> int:
        if error.cooldown_override is not None and error.cooldown_override > 0:
            return error.cooldown_override
        if isinstance(error, CaptchaDetectedError):
            return max(
                self._config.captcha_cooldown_seconds,
                provider.config.cooldown_seconds,
            )
        return provider.config.cooldown_seconds or self._config.default_cooldown_seconds

    async def route_request(
        self,
        compiled_prompt: str,
        preferred_provider: str | None = None,
    ) -> ProviderResult:
        """Route a compiled prompt across healthy providers with automatic failover."""
        async with self._lock:
            now = self._clock()
            candidates = self._build_candidates_locked(now, preferred_provider)
            if not candidates:
                retry_after = self._retry_after_locked(now)
                raise AllProvidersExhaustedError(retry_after_seconds=retry_after)

        max_attempts = min(self._config.max_attempts_per_request, len(candidates))
        attempted = 0

        for idx, provider_name in enumerate(candidates):
            if attempted >= max_attempts:
                break
            attempted += 1
            provider = self._providers[provider_name]

            async with self._lock:
                state = self._states[provider_name]
                state.total_requests += 1

            log_event(
                logger,
                "provider_selected",
                provider=provider_name,
                tier=provider.tier,
                attempt=attempted,
                max_attempts=max_attempts,
            )

            started = self._clock()
            try:
                result = await provider.generate(
                    compiled_prompt,
                    timeout=provider.config.timeout_seconds,
                )
                if not result.raw_text or not result.raw_text.strip():
                    raise EmptyResponseError(
                        provider_name,
                        "Provider returned empty or whitespace-only text",
                    )

                elapsed_ms = (self._clock() - started) * 1000.0
                if result.latency_ms <= 0:
                    result.latency_ms = round(elapsed_ms, 2)

                async with self._lock:
                    state = self._states[provider_name]
                    state.consecutive_failures = 0
                    state.last_error = None

                log_event(
                    logger,
                    "provider_success",
                    provider=provider_name,
                    tier=provider.tier,
                    latency_ms=round(result.latency_ms, 2),
                )
                return result

            except asyncio.CancelledError:
                # Never penalize a healthy provider when the client disconnects.
                log_event(
                    logger,
                    "provider_request_cancelled",
                    provider=provider_name,
                    tier=provider.tier,
                )
                raise

            except ProviderError as exc:
                cooldown_s = self._cooldown_duration_for(provider, exc)
                async with self._lock:
                    fail_now = self._clock()
                    state = self._states[provider_name]
                    state.status = "COOLDOWN"
                    state.cooldown_until = fail_now + cooldown_s
                    state.consecutive_failures += 1
                    state.total_failures += 1
                    state.last_error = f"{type(exc).__name__}: {exc.reason}"

                log_event(
                    logger,
                    "provider_failed",
                    level=logging.WARNING,
                    provider=provider_name,
                    tier=provider.tier,
                    error_type=type(exc).__name__,
                    reason=exc.reason,
                )
                log_event(
                    logger,
                    "provider_cooldown_entered",
                    level=logging.WARNING,
                    provider=provider_name,
                    tier=provider.tier,
                    cooldown_seconds=cooldown_s,
                )
                if idx + 1 < len(candidates) and attempted < max_attempts:
                    log_event(
                        logger,
                        "failover_retry",
                        from_provider=provider_name,
                        to_provider=candidates[idx + 1],
                        attempt=attempted + 1,
                    )

            except Exception as exc:  # Defensive catch for unexpected adapter bugs
                cooldown_s = provider.config.cooldown_seconds or self._config.default_cooldown_seconds
                async with self._lock:
                    fail_now = self._clock()
                    state = self._states[provider_name]
                    state.status = "COOLDOWN"
                    state.cooldown_until = fail_now + cooldown_s
                    state.consecutive_failures += 1
                    state.total_failures += 1
                    state.last_error = f"{type(exc).__name__}: {exc}"

                log_event(
                    logger,
                    "provider_failed",
                    level=logging.ERROR,
                    provider=provider_name,
                    tier=provider.tier,
                    error_type=type(exc).__name__,
                    reason=str(exc),
                )
                log_event(
                    logger,
                    "provider_cooldown_entered",
                    level=logging.WARNING,
                    provider=provider_name,
                    tier=provider.tier,
                    cooldown_seconds=cooldown_s,
                )

        async with self._lock:
            now = self._clock()
            retry_after = self._retry_after_locked(now)
        raise AllProvidersExhaustedError(retry_after_seconds=retry_after)

    def get_health_snapshot(self) -> HealthSnapshot:
        """Return current provider health telemetry for GET /health."""
        now = self._clock()
        self._refresh_cooldowns_locked(now)

        items: list[ProviderHealthItem] = []
        healthy_count = 0
        for name, state in self._states.items():
            remaining = 0
            if state.status == "COOLDOWN":
                remaining = max(0, int(round(state.cooldown_until - now)))
            else:
                healthy_count += 1
            items.append(
                ProviderHealthItem(
                    name=name,
                    tier=state.tier,
                    status=state.status,
                    cooldown_remaining_seconds=remaining,
                    consecutive_failures=state.consecutive_failures,
                    total_requests=state.total_requests,
                    total_failures=state.total_failures,
                    last_error=state.last_error,
                )
            )

        total = len(items)
        overall: Literal["ok", "degraded", "exhausted"]
        if total == 0 or healthy_count == 0:
            overall = "exhausted"
        elif healthy_count < total:
            overall = "degraded"
        else:
            overall = "ok"

        return HealthSnapshot(
            status=overall,
            healthy_providers=healthy_count,
            total_providers=total,
            providers=items,
        )

    async def close(self) -> None:
        """Close all registered provider adapters cleanly."""
        for provider in self._providers.values():
            try:
                await provider.close()
            except Exception as exc:
                logger.warning("Error closing provider %s: %s", provider.name, exc)
