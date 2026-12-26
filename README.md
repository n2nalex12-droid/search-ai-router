# Search-AI Router (Local OpenAI-Compatible Agent Backend)

A lightweight, async-first, local OpenAI-compatible AI router backend powered exclusively by pluggable web-based Search-AI adapters (**zero paid LLM APIs or keys**).

## Features

- **OpenAI-Compatible Ingress**: `POST /v1/chat/completions` (`stream: false` and `stream: true` SSE), `GET /v1/models`, and `GET /health`. Accepts any or no `Authorization: Bearer <token>` header.
- **Single-Shot Prompt Compiler**: Converts stateless `messages[]`, `tools[]`, `tool_choice`, and `response_format` into an XML-delimited prompt (`<SYSTEM>`, `<HISTORY>`, `<TOOLS>`, `<USER_QUERY>`, `<OUTPUT_RULES>`) while enforcing character/history/tool-output budgets.
- **Tiered Round-Robin Router + Cooldown State Machine**: Rotates across healthy **Tier 1 (Fast HTTP)** providers first, automatically fails over on CAPTCHA/429/403/timeout/empty errors, escalates to **Tier 2 (Headless Browser)** only when Tier 1 is exhausted, and auto-recovers providers once cooldown expires.
- **Lazy Playwright Browser Pool**: Chromium starts only on the first Tier 2 call, bounded by `asyncio.Semaphore(max_concurrent_pages)`, blocks images/fonts/media, supports optional `playwright-stealth`, and shuts down automatically when idle.
- **Resilient JSON & Tool-Call Parser**: Strips markdown fences, ignores conversational filler, scans balanced `{...}` blocks, repairs trailing commas, and maps valid calls to OpenAI `tool_calls` with `call_<hex>` IDs.
- **Externalized `config.yaml`**: All priorities, timeouts, cooldowns, endpoints, headers, and DOM selectors live in YAML validated by Pydantic (override path with `CONFIG_PATH`).

## Quick Start

### 1. Install Dependencies

```bash
cd search-ai-router
python3 -m venv .venv
source .venv/bin/activate
pip install -e ".[dev]"
```

Optional stealth plugin for Tier 2 browser fallback:

```bash
pip install -e ".[stealth]"
```

### 2. Install Playwright Browser (for Tier 2 Fallback)

```bash
playwright install chromium
```

### 3. Configure Providers (Optional)

Edit `config.yaml` to adjust:
- `server.host` / `server.port`
- `compiler.max_prompt_chars`, `max_history_messages`, `max_tool_output_chars`
- `router.max_attempts_per_request`, `default_cooldown_seconds`, `captcha_cooldown_seconds`
- `browser_pool.headless`, `max_concurrent_pages`, `idle_shutdown_seconds`
- `providers[]` endpoints, cooldowns, headers, and DOM `selectors`

Or point to a custom file with:

```bash
export CONFIG_PATH=/path/to/custom-config.yaml
```

### 4. Start the Server

```bash
uvicorn router_backend.main:app --host 127.0.0.1 --port 8000
```

### 5. Connect Any OpenAI-Compatible Client

Use:
- `base_url`: `http://127.0.0.1:8000/v1`
- `api_key`: `local-none`
- `model`: `auto` (or `search-ai-auto`, or a specific provider such as `search-ai/duckduckgo`)

```bash
curl http://127.0.0.1:8000/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local-none" \
  -d '{
    "model": "auto",
    "messages": [{"role": "user", "content": "Summarize how HTTP/2 multiplexing works."}]
  }'
```

### 6. Run Verification Tests

```bash
pytest -v
```
