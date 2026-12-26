"""Tests for tiered round-robin rotation, failover, cooldown, recovery, and exhaustion."""

from __future__ import annotations

import asyncio

import pytest

from router_backend.config import RouterConfig
from router_backend.core.router import SearchAIRouter
from router_backend.exceptions import (
    AllProvidersExhaustedError,
    CaptchaDetectedError,
    EmptyResponseError,
    ProviderTimeoutError,
)
from tests.conftest import FakeClock, FakeProvider


@pytest.mark.asyncio
async def test_round_robin_across_tier1_providers(fake_clock: FakeClock) -> None:
    p1 = FakeProvider("ddg", tier=1, response_text="from ddg")
    p2 = FakeProvider("brave", tier=1, response_text="from brave")
    p3 = FakeProvider("bing", tier=2, response_text="from bing")

    router = SearchAIRouter([p1, p2, p3], clock=fake_clock)

    r1 = await router.route_request("q1")
    r2 = await router.route_request("q2")
    r3 = await router.route_request("q3")

    assert [r1.provider_name, r2.provider_name, r3.provider_name] == [
        "ddg",
        "brave",
        "ddg",
    ]
    assert len(p3.calls) == 0


@pytest.mark.asyncio
async def test_failover_tier1_then_escalate_to_tier2(fake_clock: FakeClock) -> None:
    p1 = FakeProvider(
        "ddg",
        tier=1,
        cooldown_seconds=300,
        handler=lambda _: CaptchaDetectedError("ddg", "captcha challenge"),
    )
    p2 = FakeProvider(
        "brave",
        tier=1,
        cooldown_seconds=120,
        handler=lambda _: ProviderTimeoutError("brave", "timed out"),
    )
    p3 = FakeProvider("google_ai", tier=2, response_text="browser fallback ok")

    router = SearchAIRouter(
        [p1, p2, p3],
        config=RouterConfig(
            max_attempts_per_request=6,
            default_cooldown_seconds=300,
            captcha_cooldown_seconds=600,
        ),
        clock=fake_clock,
    )

    result = await router.route_request("hello")
    assert result.provider_name == "google_ai"
    assert result.raw_text == "browser fallback ok"

    snap = router.get_health_snapshot()
    by_name = {item.name: item for item in snap.providers}
    assert by_name["ddg"].status == "COOLDOWN"
    assert by_name["ddg"].cooldown_remaining_seconds == 600
    assert by_name["brave"].status == "COOLDOWN"
    assert by_name["brave"].cooldown_remaining_seconds == 120
    assert by_name["google_ai"].status == "HEALTHY"


@pytest.mark.asyncio
async def test_empty_response_triggers_cooldown_and_failover(fake_clock: FakeClock) -> None:
    p1 = FakeProvider("ddg", tier=1, cooldown_seconds=100, response_text="   ")
    p2 = FakeProvider("brave", tier=1, cooldown_seconds=100, response_text="good text")

    router = SearchAIRouter([p1, p2], clock=fake_clock)
    result = await router.route_request("test")

    assert result.provider_name == "brave"
    assert result.raw_text == "good text"
    snap = router.get_health_snapshot()
    by_name = {item.name: item for item in snap.providers}
    assert by_name["ddg"].status == "COOLDOWN"
    assert "EmptyResponseError" in (by_name["ddg"].last_error or "")


@pytest.mark.asyncio
async def test_recovery_after_cooldown_expiry_and_exhaustion(fake_clock: FakeClock) -> None:
    fail_mode = {"ddg": True, "brave": True}

    def _ddg_handler(_: str) -> str:
        if fail_mode["ddg"]:
            raise EmptyResponseError("ddg", "empty")
        return "ddg recovered"

    def _brave_handler(_: str) -> str:
        if fail_mode["brave"]:
            raise ProviderTimeoutError("brave", "timeout")
        return "brave recovered"

    p1 = FakeProvider("ddg", tier=1, cooldown_seconds=50, handler=_ddg_handler)
    p2 = FakeProvider("brave", tier=1, cooldown_seconds=100, handler=_brave_handler)

    router = SearchAIRouter([p1, p2], clock=fake_clock)

    with pytest.raises(AllProvidersExhaustedError) as exc_info:
        await router.route_request("first")
    assert exc_info.value.retry_after_seconds == 50

    # Immediate retry while all are on cooldown reports remaining seconds
    fake_clock.advance(20)
    with pytest.raises(AllProvidersExhaustedError) as exc_info2:
        await router.route_request("second")
    assert exc_info2.value.retry_after_seconds == 30

    # Advance past ddg cooldown (total 55s); ddg recovers automatically
    fake_clock.advance(35)
    fail_mode["ddg"] = False
    result = await router.route_request("third")
    assert result.provider_name == "ddg"
    assert result.raw_text == "ddg recovered"


@pytest.mark.asyncio
async def test_cancellation_does_not_cooldown_provider(fake_clock: FakeClock) -> None:
    p1 = FakeProvider(
        "ddg",
        tier=1,
        handler=lambda _: asyncio.CancelledError(),
    )
    router = SearchAIRouter([p1], clock=fake_clock)

    with pytest.raises(asyncio.CancelledError):
        await router.route_request("cancelled")

    snap = router.get_health_snapshot()
    assert snap.providers[0].status == "HEALTHY"
    assert snap.providers[0].total_failures == 0
