"""A local proxy in front of the OpenAI API that holds the key, records usage and enforces a budget."""

from __future__ import annotations

import json
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

UPSTREAM = "https://api.openai.com"
ENDPOINTS = ("/v1/responses", "/v1/chat/completions")
DEFAULT_MAX_OUTPUT = 8_000
LONG_CONTEXT = 272_000

# USD per million tokens: input, cached input, output. Standard tier, read from
# https://developers.openai.com/api/docs/pricing on 2026-12-29. Uncached input is charged here at the
# listed 30-minute cache-write price, which is higher than the plain one, so totals err upwards.
PRICES = {
    "gpt-6.3-astra": (10.00, 0.40, 40.00),
    "gpt-6.2-sol": (2.50, 0.10, 10.00),
}


def cost(model: str, input_tokens: int, cached_tokens: int, output_tokens: int) -> float:
    fresh_price, cached_price, output_price = PRICES[model]
    if input_tokens > LONG_CONTEXT:
        fresh_price, cached_price, output_price = fresh_price * 2, cached_price * 2, output_price * 1.5
    fresh = input_tokens - cached_tokens
    return (fresh * fresh_price + cached_tokens * cached_price + output_tokens * output_price) / 1e6


def usage_of(response: dict) -> tuple[int, int, int]:
    """Input, cached input and output tokens, from either API's response."""
    usage = response["usage"]
    if "prompt_tokens" in usage:
        cached = (usage.get("prompt_tokens_details") or {}).get("cached_tokens", 0)
        return usage["prompt_tokens"], cached, usage["completion_tokens"]
    cached = (usage.get("input_tokens_details") or {}).get("cached_tokens", 0)
    return usage["input_tokens"], cached, usage["output_tokens"]


class Ledger:
    """What has been spent, kept in a file so that the budget holds across restarts."""

    def __init__(self, path: Path, budget: float):
        self.path, self.budget = path, budget
        self.lock = threading.Lock()
        self.reserved = 0.0
        lines = path.read_text().splitlines() if path.exists() else []
        self.spent = sum(json.loads(line)["cost"] for line in lines)

    def reserve(self, amount: float) -> bool:
        with self.lock:
            if self.spent + self.reserved + amount > self.budget:
                return False
            self.reserved += amount
            return True

    def settle(self, reserved: float, entry: dict | None) -> None:
        with self.lock:
            self.reserved -= reserved
            if entry is not None:
                self.spent += entry["cost"]
                self.path.parent.mkdir(parents=True, exist_ok=True)
                with open(self.path, "a") as file:
                    file.write(json.dumps(entry) + "\n")


def prepare(path: str, body: dict) -> tuple[dict, float]:
    """Caps the output length and returns the most the request can cost."""
    field = "max_output_tokens" if path == "/v1/responses" else "max_completion_tokens"
    body.setdefault(field, DEFAULT_MAX_OUTPUT)
    # Two bytes per token is far below the usual four, so this overestimates.
    input_bound = len(json.dumps(body, ensure_ascii=False).encode()) // 2
    return body, cost(body["model"], input_bound, 0, body[field])


class Pacer:
    """Spaces requests out so that a low rate limit is waited for instead of hit."""

    def __init__(self, requests_per_minute: float):
        self.interval = 60 / requests_per_minute
        self.next_start = 0.0
        self.lock = threading.Lock()

    def wait(self) -> None:
        with self.lock:
            start = max(time.monotonic(), self.next_start)
            self.next_start = start + self.interval
        time.sleep(max(0.0, start - time.monotonic()))


def serve(ledger: Ledger, key: str, port: int, pacer: Pacer) -> ThreadingHTTPServer:
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            self.reply(200, {"spent": round(ledger.spent, 4), "budget": ledger.budget})

        def do_POST(self) -> None:
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            if self.path not in ENDPOINTS or body.get("model") not in PRICES or body.get("stream"):
                return self.reply(400, {"error": {"message": "endpoint, model or streaming not supported here"}})
            body, bound = prepare(self.path, body)
            if not ledger.reserve(bound):
                return self.reply(402, {"error": {"message": f"budget reached: ${ledger.spent:.2f} spent"}})
            entry = None
            pacer.wait()
            try:
                status, response = forward(self.path, body, key)
                if status == 200:
                    tokens = usage_of(response)
                    entry = {"time": round(time.time()), "model": body["model"], "tokens": tokens,
                             "label": self.headers.get("X-Label", ""), "cost": cost(body["model"], *tokens)}
            except (OSError, ValueError) as error:
                # The request may have been billed although its answer was lost, so count the bound.
                status, response = 502, {"error": {"message": f"upstream failed: {type(error).__name__}"}}
                entry = {"time": round(time.time()), "model": body["model"], "tokens": None,
                         "label": self.headers.get("X-Label", ""), "cost": bound}
            finally:
                ledger.settle(bound, entry)
            self.reply(status, response)

        def reply(self, status: int, body: dict) -> None:
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *arguments) -> None:
            pass

    return ThreadingHTTPServer(("127.0.0.1", port), Handler)


def forward(path: str, body: dict, key: str) -> tuple[int, dict]:
    request = urllib.request.Request(UPSTREAM + path, json.dumps(body).encode(),
                                     {"Authorization": f"Bearer {key}", "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=900) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)
