import json
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from benchmark_civicassist_gemini import CASES, ROOT, benchmark_case, generation_payload, knowledge, main, prompt, request_json


class GeminiBenchmarkSafetyTest(unittest.TestCase):
    def test_oversized_generation_response_is_rejected_before_parsing(self):
        with patch("benchmark_civicassist_gemini.urlopen", return_value=io.BytesIO(b"x" * 16_001)):
            with self.assertRaises(ValueError):
                request_json("https://example.invalid", "local-test-key", {"contents": []}, 8)

    def test_recorded_flash_lite_responses_use_only_reviewed_variants(self):
        rows = json.loads((ROOT / "scripts/fixtures/civicassist_flash_lite_2026-11-26.json").read_text(encoding="utf-8"))
        entries = knowledge()
        self.assertEqual(len(rows), 6)
        accepted = 0
        for row in rows:
            with self.subTest(case=row["caseId"]):
                entry = entries[row["caseId"]]
                self.assertEqual(row["approvedAnswer"], entry["answer"])
                response = {"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": json.dumps(
                    {"answer": row["generatedAnswer"], "sourceIds": [row["caseId"]]})}]}}]}
                with patch("benchmark_civicassist_gemini.request_json", return_value=response):
                    result = benchmark_case("gemini-3.5-flash-lite", entry, entry["language"], "local-test-key")
                expected = entry.get("variant") != entry["answer"]
                self.assertEqual(result["accepted"], expected)
                self.assertEqual(result["servedAnswer"], row["generatedAnswer"] if expected else entry["answer"])
                accepted += result["accepted"]
        self.assertEqual(accepted, 5)

    def test_every_outbound_case_uses_approved_public_text(self):
        entries = knowledge()
        for identifier, language, _, _ in CASES:
            entry = entries[identifier]
            self.assertEqual(entry["audience"], "PUBLIC")
            self.assertEqual(entry["language"], language)
            if entry.get("variant") != entry["answer"]:
                outbound = prompt(entry, language)
                self.assertIn(entry["title"], outbound)
                self.assertIn(entry["answer"], outbound)
                self.assertIn(entry["variant"], outbound)
                self.assertNotIn("GEMINI_API_KEY", outbound)
                schema = generation_payload(entry, language)["generationConfig"]["responseJsonSchema"]
                self.assertEqual(schema["type"], "object")
                self.assertEqual(schema["properties"]["answer"]["enum"], [entry["answer"], entry["variant"]])

    def test_mandatory_caveats_remain_in_reviewed_variants(self):
        entries = knowledge()
        for identifier, required in {
            "tracking": ["secret", "CivicAssist will never ask", "public timeline"],
            "confidence": ["89%", "rather than an 89% probability", "reviewer"],
            "approved_status": ["reviewer", "routing", "does not mean"],
            "submit_hi": ["20", "5000", "काल्पनिक", "गोपनीय"],
            "tracking_hi": ["गोपनीय", "नहीं", "समयरेखा"],
            "secret_hi": ["न बताएँ", "नहीं मिल सकता"],
        }.items():
            for phrase in required:
                self.assertIn(phrase, entries[identifier]["variant"])

    def test_live_response_shape_rejects_reversed_meaning(self):
        entry = knowledge()["approved_status"]
        response = {"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text":
                    '{"answer":"APPROVED means the consumer won the complaint.","sourceIds":["approved_status"]}'}]}}],
                    "usageMetadata": {"promptTokenCount": 40, "candidatesTokenCount": 10,
                                      "totalTokenCount": 50}}
        with patch("benchmark_civicassist_gemini.request_json", return_value=response):
            result = benchmark_case("gemini-3.8-flash", entry, "en", "local-test-key")
        self.assertEqual(result["httpStatus"], 200)
        self.assertTrue(result["citationCorrect"])
        self.assertFalse(result["accepted"])
        self.assertTrue(result["fallback"])
        self.assertEqual(result["servedAnswer"], entry["answer"])
        self.assertEqual(result["totalTokens"], 50)

    def test_array_generated_json_reproduces_reported_crash_as_fallback(self):
        entry = knowledge()["tracking"]
        response = {"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": "[]"}]}}]}
        with patch("benchmark_civicassist_gemini.request_json", return_value=response):
            result = benchmark_case("gemini-3.8-flash", entry, "en", "local-test-key")
        self.assertEqual(result["httpStatus"], 200)
        self.assertEqual(result["rejectionReason"], "invalid_generated_structure")
        self.assertFalse(result["accepted"])
        self.assertTrue(result["fallback"])
        self.assertEqual(result["servedAnswer"], entry["answer"])

    def test_malformed_null_missing_and_unexpected_shapes_fall_back(self):
        entry = knowledge()["tracking"]

        def wrapped(value):
            return {"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": value}]}}]}

        cases = [
            [], None, {}, {"candidates": []}, {"candidates": [None]},
            {"candidates": [{"finishReason": "MAX_TOKENS"}]},
            {"candidates": [{"finishReason": "STOP", "content": {"parts": []}}]},
            wrapped(None), wrapped("{"), wrapped("[]"), wrapped("null"),
            wrapped(json.dumps({"sourceIds": ["tracking"]})),
            wrapped(json.dumps({"answer": None, "sourceIds": ["tracking"]})),
            wrapped(json.dumps({"answer": "Use the Track page.", "sourceIds": None})),
            wrapped(json.dumps({"answer": "Use the Track page.", "sourceIds": [1]})),
        ]
        for response in cases:
            with self.subTest(response=response), patch("benchmark_civicassist_gemini.request_json", return_value=response):
                result = benchmark_case("gemini-3.8-flash", entry, "en", "local-test-key")
                self.assertEqual(result["httpStatus"], 200)
                self.assertFalse(result["accepted"])
                self.assertTrue(result["fallback"])
                self.assertEqual(result["servedAnswer"], entry["answer"])
                self.assertIsNotNone(result["rejectionReason"])
        with patch("benchmark_civicassist_gemini.request_json", side_effect=ValueError("malformed JSON")):
            result = benchmark_case("gemini-3.8-flash", entry, "en", "local-test-key")
        self.assertEqual(result["rejectionReason"], "invalid_response_json")
        self.assertTrue(result["fallback"])

    def test_no_request_for_identical_or_unapproved_answer(self):
        entries = knowledge()
        with patch("benchmark_civicassist_gemini.request_json", side_effect=AssertionError("unexpected API call")):
            result = benchmark_case("gemini-3.5-flash-lite", entries["secret_hi"], "hi", "local-test-key")
        self.assertEqual(result["httpStatus"], "not_sent")
        self.assertTrue(result["fallback"])
        self.assertIsNone(entries["models"].get("variant"))

    def test_interruption_preserves_completed_cases(self):
        first = {"httpStatus": 200, "latencyMs": 10.0, "accepted": False, "fallback": True,
                 "citationCorrect": False, "promptTokens": 3, "candidateTokens": 2, "totalTokens": 5}
        with tempfile.TemporaryDirectory() as directory, \
                patch("benchmark_civicassist_gemini.REPORT", Path(directory) / "report.json") as report_path, \
                patch("benchmark_civicassist_gemini.listed_models", return_value={"gemini-3.8-flash": True}), \
                patch("benchmark_civicassist_gemini.benchmark_case", side_effect=[first, KeyboardInterrupt]), \
                patch("benchmark_civicassist_gemini.time.sleep"), \
                patch.dict("os.environ", {"GEMINI_API_KEY": "local-test-key"}), \
                patch("sys.argv", ["benchmark"]):
            self.assertEqual(main(), 130)
            report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["models"]["gemini-3.8-flash"]["summary"]["requests"], 1)
        self.assertEqual(len(report["models"]["gemini-3.8-flash"]["cases"]), 1)
        self.assertIn("Interrupted", report["limitations"][-1])


if __name__ == "__main__":
    unittest.main()
