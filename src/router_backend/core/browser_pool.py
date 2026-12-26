"""Lazy singleton Playwright browser pool with semaphore gating and idle shutdown."""

from __future__ import annotations

import asyncio
import contextlib
import logging
import time
from collections.abc import AsyncIterator
from typing import Any

from router_backend.config import BrowserPoolConfig
from router_backend.logging_config import log_event

logger = logging.getLogger("router_backend.browser_pool")

BLOCKED_RESOURCE_TYPES: frozenset[str] = frozenset({"image", "font", "media"})


class BrowserPool:
    """Manages a single lazy-initialized Chromium process bounded by a semaphore."""

    def __init__(self, config: BrowserPoolConfig | None = None) -> None:
        self._config = config or BrowserPoolConfig()
        self._semaphore = asyncio.Semaphore(self._config.max_concurrent_pages)
        self._init_lock = asyncio.Lock()
        self._playwright: Any = None
        self._browser: Any = None
        self._active_pages: int = 0
        self._last_used: float = 0.0
        self._watchdog_task: asyncio.Task[None] | None = None
        self._closed: bool = False

    @property
    def is_running(self) -> bool:
        return self._browser is not None and bool(self._browser.is_connected())

    async def _ensure_browser_locked(self) -> Any:
        """Launch Playwright Chromium lazily when first needed."""
        if self._browser is not None and self._browser.is_connected():
            return self._browser

        # Clean up stale handle if a previous browser crashed
        if self._browser is not None:
            await self._teardown_browser_locked()

        try:
            from playwright.async_api import async_playwright
        except ImportError as exc:
            raise RuntimeError(
                "Playwright is not installed. Run `pip install playwright && playwright install chromium`."
            ) from exc

        if self._playwright is None:
            self._playwright = await async_playwright().start()

        self._browser = await self._playwright.chromium.launch(
            headless=self._config.headless,
            args=[
                "--disable-blink-features=AutomationControlled",
                "--no-sandbox",
                "--disable-dev-shm-usage",
            ],
        )
        self._last_used = time.monotonic()
        log_event(
            logger,
            "browser_launched",
            headless=self._config.headless,
            max_concurrent_pages=self._config.max_concurrent_pages,
        )

        if self._watchdog_task is None or self._watchdog_task.done():
            self._watchdog_task = asyncio.create_task(self._idle_watchdog())

        return self._browser

    async def _teardown_browser_locked(self) -> None:
        if self._browser is not None:
            with contextlib.suppress(Exception):
                await self._browser.close()
            self._browser = None
        if self._playwright is not None:
            with contextlib.suppress(Exception):
                await self._playwright.stop()
            self._playwright = None

    async def _idle_watchdog(self) -> None:
        """Shut down Chromium automatically after idle_shutdown_seconds of inactivity."""
        poll_interval = min(15.0, max(1.0, self._config.idle_shutdown_seconds / 4.0))
        while not self._closed:
            await asyncio.sleep(poll_interval)
            async with self._init_lock:
                if self._browser is None:
                    return
                idle_for = time.monotonic() - self._last_used
                if (
                    self._active_pages == 0
                    and idle_for >= self._config.idle_shutdown_seconds
                ):
                    log_event(
                        logger,
                        "browser_idle_shutdown",
                        idle_seconds=round(idle_for, 1),
                    )
                    await self._teardown_browser_locked()
                    return

    async def _apply_stealth_if_available(self, page: Any) -> None:
        """Optional playwright-stealth patch; degrades gracefully if not installed."""
        with contextlib.suppress(Exception):
            from playwright_stealth import stealth_async  # type: ignore[import-not-found]

            await stealth_async(page)

    @contextlib.asynccontextmanager
    async def acquire_page(self) -> AsyncIterator[Any]:
        """Acquire an isolated browser page under the concurrency semaphore."""
        await self._semaphore.acquire()
        context: Any = None
        try:
            async with self._init_lock:
                browser = await self._ensure_browser_locked()
                self._active_pages += 1
                self._last_used = time.monotonic()

            context = await browser.new_context(
                viewport={
                    "width": self._config.viewport_width,
                    "height": self._config.viewport_height,
                },
                locale=self._config.locale,
                user_agent=self._config.user_agent,
            )
            page = await context.new_page()
            page.set_default_navigation_timeout(self._config.navigation_timeout_ms)
            page.set_default_timeout(self._config.response_timeout_ms)

            async def _block_heavy_resources(route: Any) -> None:
                if route.request.resource_type in BLOCKED_RESOURCE_TYPES:
                    await route.abort()
                else:
                    await route.continue_()

            await page.route("**/*", _block_heavy_resources)
            await self._apply_stealth_if_available(page)
            yield page
        except Exception:
            # If the underlying browser crashed, reset it so the next request relaunches cleanly
            async with self._init_lock:
                if self._browser is not None and not self._browser.is_connected():
                    log_event(logger, "browser_crash_reset", level=logging.WARNING)
                    await self._teardown_browser_locked()
            raise
        finally:
            if context is not None:
                with contextlib.suppress(Exception):
                    await context.close()
            async with self._init_lock:
                self._active_pages = max(0, self._active_pages - 1)
                self._last_used = time.monotonic()
            self._semaphore.release()

    async def close(self) -> None:
        """Stop watchdog and close Chromium cleanly during server shutdown."""
        self._closed = True
        if self._watchdog_task is not None and not self._watchdog_task.done():
            self._watchdog_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._watchdog_task
        async with self._init_lock:
            await self._teardown_browser_locked()
