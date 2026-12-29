"""Tests of the built-in agent and the budget proxy, with a scripted model."""

import json
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

from frierenbench import agent, proxy

MODEL = "gpt-6.2-sol"
USAGE = {"input_tokens": 1000, "input_tokens_details": {"cached_tokens": 400}, "output_tokens": 100}
DONE = {"status": "completed", "usage": USAGE, "output": [{"type": "message", "content": []}]}


def call(name, **arguments):
    return {"status": "completed", "usage": USAGE, "output": [
        {"type": "reasoning", "encrypted_content": "secret"},
        {"type": "function_call", "call_id": "c", "name": name, "arguments": json.dumps(arguments)}]}


class Machine:
    def shell(self, command):
        return "x" * 50_000 if command == "long" else f"ran {command}"


class Loop(unittest.TestCase):
    def solve(self, responses, **limits):
        self.requests, self.log = [], []
        replies = iter(responses)

        def send(body):
            self.requests.append(json.loads(json.dumps(body)))
            reply = next(replies)
            if isinstance(reply, Exception):
                raise reply
            return reply
        return agent.solve(Machine(), send, "task", MODEL, "high", agent.Limits(**{"dollars": 1.0} | limits),
                           self.log.append)

    def test_tool_results_and_reasoning_go_back_to_the_model(self):
        result = self.solve([call("shell", command="ls"), DONE])
        self.assertEqual(("finished", 2, 2000), (result["outcome"], result["steps"], result["input_tokens"]))
        sent = self.requests[1]["input"]
        self.assertEqual("secret", sent[1]["encrypted_content"])
        self.assertEqual("ran ls", sent[3]["output"])
        self.assertNotIn("secret", json.dumps(self.log))

    def test_bad_calls_are_reported_to_the_model(self):
        self.solve([call("format_disk"), call("shell", nope=1), DONE])
        self.assertIn("unknown tool", self.requests[1]["input"][-1]["output"])
        self.assertIn("bad arguments", self.requests[2]["input"][-1]["output"])

    def test_long_output_is_clipped(self):
        self.solve([call("shell", command="long"), DONE])
        self.assertLess(len(self.requests[1]["input"][-1]["output"]), 17_000)

    def test_limits_stop_the_run(self):
        endless = [call("shell", command="ls")] * 10
        self.assertEqual("step limit", self.solve(endless, steps=3)["outcome"])
        self.assertEqual(("cost limit", 1), tuple(self.solve(endless, dollars=0.0001)[k] for k in ("outcome", "steps")))
        self.assertIn("api error", self.solve([agent.ApiError("HTTP 402")])["outcome"])


class Budget(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "ledger.jsonl"

    def post(self, budget, forward, body):
        server = proxy.serve(proxy.Ledger(self.path, budget), "sk-key", 0, proxy.Pacer(60_000))
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        request = urllib.request.Request(f"http://127.0.0.1:{server.server_port}/v1/responses", json.dumps(body).encode())
        with mock.patch.object(proxy, "forward", forward):
            try:
                with urllib.request.urlopen(request) as response:
                    return response.status, json.load(response)
            except urllib.error.HTTPError as error:
                with error:
                    return error.code, json.load(error)

    def test_cost_uses_cached_and_long_context_prices(self):
        self.assertAlmostEqual((600 * 2.5 + 400 * 0.1 + 100 * 10) / 1e6, proxy.cost(MODEL, 1000, 400, 100))
        self.assertAlmostEqual((300_000 * 5 + 100 * 15) / 1e6, proxy.cost(MODEL, 300_000, 0, 100))

    def test_spending_is_recorded_and_survives_a_restart(self):
        status, _ = self.post(1.0, lambda *a: (200, DONE), {"model": MODEL, "input": "hi"})
        self.assertEqual(200, status)
        self.assertAlmostEqual(proxy.cost(MODEL, 1000, 400, 100), proxy.Ledger(self.path, 1.0).spent)

    def test_a_request_that_could_pass_the_budget_is_never_sent(self):
        sent = mock.Mock()
        status, body = self.post(0.05, sent, {"model": MODEL, "input": "hi"})
        self.assertEqual(402, status)
        self.assertIn("budget", body["error"]["message"])
        sent.assert_not_called()

    def test_a_lost_answer_is_charged_at_its_upper_bound(self):
        status, _ = self.post(1.0, mock.Mock(side_effect=TimeoutError), {"model": MODEL, "input": "hi"})
        self.assertEqual(502, status)
        self.assertGreater(proxy.Ledger(self.path, 1.0).spent, 0.07)

    def test_unpriced_models_are_refused(self):
        sent = mock.Mock()
        self.assertEqual(400, self.post(1.0, sent, {"model": "gpt-unknown", "input": "hi"})[0])
        sent.assert_not_called()


if __name__ == "__main__":
    unittest.main()
