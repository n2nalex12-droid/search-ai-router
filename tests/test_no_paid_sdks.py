"""Static AST scan asserting zero imports of paid/keyed LLM SDKs."""

from __future__ import annotations

import ast
from pathlib import Path

FORBIDDEN_ROOTS = frozenset(
    {
        "openai",
        "anthropic",
        "groq",
        "litellm",
    }
)
FORBIDDEN_PREFIXES = (
    "google.generativeai",
    "google.genai",
)


def _is_forbidden(module_name: str) -> bool:
    if not module_name:
        return False
    root = module_name.split(".", 1)[0]
    if root in FORBIDDEN_ROOTS:
        return True
    return any(
        module_name == prefix or module_name.startswith(f"{prefix}.")
        for prefix in FORBIDDEN_PREFIXES
    )


def test_no_paid_llm_sdks_imported() -> None:
    src_root = Path(__file__).resolve().parents[1] / "src"
    py_files = sorted(src_root.rglob("*.py"))
    assert py_files, f"Expected Python source files under {src_root}"

    violations: list[str] = []
    for path in py_files:
        tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                for alias in node.names:
                    if _is_forbidden(alias.name):
                        violations.append(f"{path}:{node.lineno} import {alias.name}")
            elif isinstance(node, ast.ImportFrom):
                mod = node.module or ""
                if _is_forbidden(mod):
                    violations.append(f"{path}:{node.lineno} from {mod} import ...")
                for alias in node.names:
                    full = f"{mod}.{alias.name}".strip(".")
                    if _is_forbidden(full):
                        violations.append(f"{path}:{node.lineno} from {mod} import {alias.name}")

    assert not violations, "Forbidden paid LLM SDK imports detected:\n" + "\n".join(violations)
