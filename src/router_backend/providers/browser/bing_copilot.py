"""Shared Playwright interaction helpers for Tier 2 browser Search-AI adapters."""

from __future__ import annotations

import asyncio
import contextlib
import time
from typing import Any

from router_backend.config import BrowserPoolConfig, ProviderConfig
from router_backend.core.browser_pool import BrowserPool
from router_backend.exceptions import (
    EmptyResponseError,
    ProviderTimeoutError,
    ProviderUnavailableError,
)
from router_backend.providers.base import BaseProvider
from router_backend.schemas.internal import ProviderResult


class BaseBrowserProvider(BaseProvider):
    """Common navigation, CAPTCHA checking, and response stabilization logic."""

    def __init__(
        self,
        config: ProviderConfig,
        browser_pool: BrowserPool,
        pool_config: BrowserPoolConfig | None = None,
    ) -> None:
        super().__init__(config)
        self._browser_pool = browser_pool
        self._pool_config = pool_config or BrowserPoolConfig()

    async def _check_page_for_captcha(self, page: Any, context: str) -> None:
        url = getattr(page, "url", "") or ""
        self.assert_no_captcha(url, context=f"{context} URL")
        with contextlib.suppress(Exception):
            html_content = await page.content()
            self.assert_no_captcha(html_content, context=f"{context} DOM")

    async def _wait_for_stable_text(
        self,
        page: Any,
        selector: str,
        timeout_seconds: float,
    ) -> str:
        """Poll response container until text length stabilizes across consecutive checks."""
        poll_interval = self._pool_config.poll_interval_ms / 1000.0
        required_stable = self._pool_config.stable_checks_required
        deadline = time.monotonic() + timeout_seconds

        last_text = ""
        stable_count = 0

        while time.monotonic() < deadline:
            await self._check_page_for_captcha(page, context="response polling")
            locator = page.locator(selector)
            count = await locator.count()
            if count > 0:
                current = (await locator.last.inner_text()).strip()
                if current:
                    if len(current) == len(last_text) and current == last_text:
                        stable_count += 1
                        if stable_count >= required_stable:
                            return current
                    else:
                        last_text = current
                        stable_count = 0
            await asyncio.sleep(poll_interval)

        if last_text.strip():
            return last_text.strip()
        raise ProviderTimeoutError(
            self.name,
            f"Timed out waiting for response selector '{selector}' after {timeout_seconds:.1f}s",
        )

    async def generate(
        self,
        prompt: str,
        timeout: float | None = None,
    ) -> ProviderResult:
        if self.config.selectors is None:
            raise ProviderUnavailableError(
                self.name, "Missing DOM selectors in config.yaml for browser provider"
            )

        selectors = self.config.selectors
        effective_timeout = timeout or (self._pool_config.response_timeout_ms / 1000.0)
        started = time.monotonic()

        try:
            async with self._browser_pool.acquire_page() as page:
                await page.goto(
                    self.config.endpoint_url,
                    wait_until="domcontentloaded",
                )
                # Fail fast on CAPTCHA/block right after navigation
                await self._check_page_for_captcha(page, context="navigation")

                input_box = page.locator(selectors.input_box).first
                await input_box.wait_for(state="visible")
                await input_box.fill(prompt)

                submit_btn = page.locator(selectors.submit_button).first
                if await submit_btn.count() > 0:
                    await submit_btn.click()
                else:
                    await input_box.press("Enter")

                await self._check_page_for_captcha(page, context="post-submit")
                text = await self._wait_for_stable_text(
                    page,
                    selectors.response_container,
                    timeout_seconds=effective_timeout,
                )
                self.assert_no_captcha(text, context="extracted response")
                if not text.strip():
                    raise EmptyResponseError(
                        self.name, "Extracted response container text was empty"
                    )

                latency_ms = round((time.monotonic() - started) * 1000.0, 2)
                return ProviderResult(
                    provider_name=self.name,
                    tier=self.tier,
                    raw_text=text.strip(),
                    latency_ms=latency_ms,
                    metadata={"url": getattr(page, "url", self.config.endpoint_url)},
                )
        except asyncio.CancelledError:
            raise
        except (ProviderTimeoutError, EmptyResponseError, ProviderUnavailableError):
            raise
        except Exception as exc:
            msg = str(exc)
            if self.contains_captcha_indicator(msg):
                self.assert_no_captcha(msg, context="browser error")
            if "timeout" in msg.lower():
                raise ProviderTimeoutError(self.name, f"Browser timeout: {msg}") from exc
            raise ProviderUnavailableError(
                self.name, f"Browser automation error: {msg}"
            ) from exc


class BingCopilotProvider(BaseBrowserProvider):
    """Tier 2 headless Chromium adapter for Bing / Microsoft Copilot."""
