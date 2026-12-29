"""A small coding agent: one model, three tools, and a container without network to work in."""

from __future__ import annotations

import io
import json
import subprocess
import tarfile
import time
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from . import proxy, sandbox

INSTRUCTIONS = """You are an expert software engineer working alone in the repository at /work.
Complete the task in the first message. Read the relevant code before you change it, and check your work by
running tests; write extra tests of your own where the specification has edge cases. The container has no
network. Nobody can answer questions. When the work is complete, reply with a short summary and no tool call."""

COMMAND_TIMEOUT = 300
MAX_TOOL_OUTPUT = 16_000


def _tool(name: str, description: str, **properties: str) -> dict:
    return {"type": "function", "name": name, "description": description, "strict": True, "parameters": {
        "type": "object", "additionalProperties": False, "required": list(properties),
        "properties": {key: {"type": "string", "description": text} for key, text in properties.items()}}}


TOOLS = [
    _tool("shell", f"Run a bash command in /work. It is stopped after {COMMAND_TIMEOUT} seconds.",
          command="The command line"),
    _tool("write_file", "Create or overwrite a file.", path="Path relative to /work", content="The whole new content"),
    _tool("replace_in_file", "Replace a text that occurs exactly once in a file.",
          path="Path relative to /work", old="Exact existing text", new="Replacement"),
]


class Container:
    """The agent's machine. The workspace is copied in and out; nothing on the host is mounted."""

    def __init__(self, workspace: Path):
        self.name = f"frierenbench-agent-{uuid.uuid4().hex[:12]}"
        self.workspace = workspace

    def __enter__(self) -> "Container":
        subprocess.run(["docker", "run", "-d", "--rm", "--init", "--name", self.name, "--network", "none", "--memory",
                        "3g", "--cpus", "2", "--pids-limit", "1024", sandbox.IMAGE, "sleep", "infinity"],
                       check=True, capture_output=True)
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w") as tar:
            tar.add(self.workspace, arcname=".", filter=_as_root)
        self._docker("tar", "xf", "-", "-C", "/work", stdin=buffer.getvalue()).check_returncode()
        return self

    def __exit__(self, *arguments) -> None:
        subprocess.run(["docker", "kill", self.name], capture_output=True)

    def _docker(self, *command: str, stdin: bytes = b"") -> subprocess.CompletedProcess:
        return subprocess.run(["docker", "exec", "-i", "-w", "/work", self.name, *command], input=stdin,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT)

    def shell(self, command: str) -> str:
        result = self._docker("timeout", "-k", "5", str(COMMAND_TIMEOUT), "bash", "-c", command)
        note = f"\n[stopped after {COMMAND_TIMEOUT} s]" if result.returncode == 124 else ""
        return f"{result.stdout.decode(errors='replace')}{note}\n[exit code {result.returncode}]"

    def write_file(self, path: str, content: str) -> str:
        script = 'mkdir -p "$(dirname "$1")" && cat > "$1"'
        result = self._docker("bash", "-c", script, "-", path, stdin=content.encode())
        return "written" if result.returncode == 0 else f"ERROR: {result.stdout.decode(errors='replace')}"

    def replace_in_file(self, path: str, old: str, new: str) -> str:
        result = self._docker("cat", "--", path)
        if result.returncode != 0:
            return f"ERROR: {result.stdout.decode(errors='replace')}"
        text = result.stdout.decode()
        if not old or text.count(old) != 1:
            return f"ERROR: the old text occurs {text.count(old) if old else 0} times; it must occur exactly once"
        return self.write_file(path, text.replace(old, new))

    def copy_sources_back(self) -> None:
        """Brings the engine and agent sources back, without build output."""
        archive = subprocess.run(["docker", "exec", self.name, "tar", "cf", "-", "-C", "/work", "--exclude=target",
                                  "--exclude=.git", "."], check=True, capture_output=True).stdout
        for child in ("engine", "agent"):
            subprocess.run(["rm", "-rf", str(self.workspace / child)], check=True)
        with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
            tar.extractall(self.workspace, filter="data")


def _as_root(info: tarfile.TarInfo) -> tarfile.TarInfo:
    info.uid = info.gid = 0
    info.uname = info.gname = "root"
    return info


@dataclass(frozen=True)
class Limits:
    dollars: float
    steps: int = 200
    seconds: int = 7200


def clip(text: str) -> str:
    if len(text) <= MAX_TOOL_OUTPUT:
        return text
    half = MAX_TOOL_OUTPUT // 2
    return f"{text[:half]}\n[... {len(text) - 2 * half} characters left out ...]\n{text[-half:]}"


def run_tool(machine, name: str, arguments: str) -> str:
    if name not in {tool["name"] for tool in TOOLS}:
        return f"ERROR: unknown tool {name}"
    try:
        return clip(getattr(machine, name)(**json.loads(arguments)))
    except (ValueError, TypeError) as error:
        return f"ERROR: bad arguments: {error}"


def solve(machine, send: Callable[[dict], dict], prompt: str, model: str, effort: str, limits: Limits,
          log: Callable[[dict], None]) -> dict:
    """Runs the agent until it stops calling tools or reaches a limit. Every turn goes to ``log``."""
    history: list[dict] = [{"role": "user", "content": prompt}]
    log({"role": "user", "content": prompt})
    started, spent, tokens = time.monotonic(), 0.0, [0, 0, 0]

    def result(outcome: str, steps: int) -> dict:
        return {"outcome": outcome, "steps": steps, "cost_usd": round(spent, 4), "input_tokens": tokens[0],
                "cached_tokens": tokens[1], "output_tokens": tokens[2]}

    for step in range(1, limits.steps + 1):
        if spent >= limits.dollars:
            return result("cost limit", step - 1)
        if time.monotonic() - started > limits.seconds:
            return result("time limit", step - 1)
        try:
            response = send({"model": model, "store": False, "instructions": INSTRUCTIONS, "input": history,
                             "tools": TOOLS, "reasoning": {"effort": effort, "summary": "auto"},
                             "include": ["reasoning.encrypted_content"], "max_output_tokens": 32_000})
        except ApiError as error:
            log({"error": str(error)})
            return result(f"api error: {error}", step - 1)
        used = proxy.usage_of(response)
        spent += proxy.cost(model, *used)
        tokens = [a + b for a, b in zip(tokens, used)]
        output = response["output"]
        history += output
        log({"step": step, "status": response.get("status"), "tokens": used, "output": [
            {k: v for k, v in item.items() if k != "encrypted_content"} for item in output]})
        calls = [item for item in output if item["type"] == "function_call"]
        if not calls:
            return result("finished" if response.get("status") == "completed" else "output limit", step)
        for call in calls:
            text = run_tool(machine, call["name"], call["arguments"])
            history.append({"type": "function_call_output", "call_id": call["call_id"], "output": text})
            log({"step": step, "tool": call["name"], "result": text})
    return result("step limit", limits.steps)


class ApiError(Exception):
    pass


def client(base_url: str, label: str, attempts: int = 6) -> Callable[[dict], dict]:
    """Sends requests to the proxy, waiting out rate limits and server errors."""
    def send(body: dict) -> dict:
        for attempt in range(attempts):
            request = urllib.request.Request(f"{base_url}/v1/responses", json.dumps(body).encode(),
                                             {"Content-Type": "application/json", "X-Label": label})
            try:
                with urllib.request.urlopen(request, timeout=1000) as response:
                    return json.load(response)
            except urllib.error.HTTPError as error:
                message = f"HTTP {error.code}: {json.load(error).get('error', {}).get('message', '')[:300]}"
                if error.code != 429 and error.code < 500:
                    raise ApiError(message) from error
            except OSError as error:
                message = type(error).__name__
            if attempt < attempts - 1:
                time.sleep(min(60, 5 * 2 ** attempt))
        raise ApiError(message)
    return send
