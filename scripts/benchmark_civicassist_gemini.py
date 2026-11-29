"""Small, public-knowledge-only Gemini comparison. Invoked by the secure PowerShell wrapper."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import statistics
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen


ROOT = Path(__file__).resolve().parents[1]
KNOWLEDGE = ROOT / "backend/src/main/resources/assistant/knowledge.tsv"
VARIANTS = ROOT / "backend/src/main/resources/assistant/approved_variants.tsv"
REPORT = ROOT / "backend/target/civicassist_gemini_benchmark.json"
API = "https://generativelanguage.googleapis.com/v1beta/models"
MODELS = ("gemini-3.8-flash", "gemini-3.5-flash-lite")
CASES = (
    ("tracking", "en", "English tracking", None),
    ("confidence", "en", "English model explanation", None),
    ("approved_status", "en", "English status/negation", None),
    ("submit_hi", "hi", "Hindi intake", None),
    ("tracking_hi", "hi", "Hinglish tracking resolved locally", None),
    ("secret_hi", "hi", "Hinglish follow-up resolved locally", "tracking_hi"),
)
def knowledge() -> dict[str, dict[str, str]]:
    entries = {}
    for line in KNOWLEDGE.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        fields = line.split("|")
        if len(fields) != 10:
            raise ValueError("Malformed curated knowledge entry")
        item = dict(zip(("id", "category", "version", "title", "audience", "route",
                         "language", "aliases", "answer", "source"), fields))
        entries[item["id"]] = item
    for line in VARIANTS.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        fields = line.split("|")
        if len(fields) != 5:
            raise ValueError("Malformed approved variant")
        identifier, version, language, canonical, alternative = fields
        entry = entries.get(identifier)
        if entry is None or entry["audience"] != "PUBLIC" or entry["version"] != version \
                or entry["language"] != language or entry["answer"] != canonical or not alternative \
                or "variant" in entry:
            raise ValueError("Stale or non-public approved variant")
        entry["variant"] = alternative
    for identifier, language, _, previous in CASES:
        entry = entries[identifier]
        if entry["audience"] != "PUBLIC" or entry["language"] != language:
            raise ValueError("Benchmark case must use matching approved public knowledge")
        if previous and entries[previous]["audience"] != "PUBLIC":
            raise ValueError("Follow-up context must use public knowledge")
    return entries


def request_json(url: str, key: str, payload: dict | None, timeout: int) -> object:
    body = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    request = Request(url, data=body, headers={"x-goog-api-key": key,
                      "Content-Type": "application/json"}, method="GET" if body is None else "POST")
    with urlopen(request, timeout=timeout) as response:
        if body is None:
            return json.load(response)
        raw = response.read(16_001)
        if len(raw) > 16_000:
            raise ValueError("Provider response exceeds the production size limit")
        return json.loads(raw)


def listed_models(key: str) -> dict[str, bool]:
    found: dict[str, bool] = {}
    page_token = ""
    while True:
        url = API + "?pageSize=1000" + ("&pageToken=" + quote(page_token, safe="") if page_token else "")
        data = request_json(url, key, None, 15)
        if not isinstance(data, dict) or not isinstance(data.get("models"), list):
            raise ValueError("Invalid model list response")
        for model in data["models"]:
            if not isinstance(model, dict) or not isinstance(model.get("name"), str):
                raise ValueError("Invalid model entry")
            name = model["name"].removeprefix("models/")
            if name in MODELS:
                methods = model.get("supportedGenerationMethods")
                found[name] = isinstance(methods, list) and "generateContent" in methods
        page_token = data.get("nextPageToken", "")
        if not isinstance(page_token, str):
            raise ValueError("Invalid model list page token")
        if not page_token:
            break
    return found


def prompt(entry: dict[str, str], language: str) -> str:
    return ("Select the clearest of these two approved public CivicResolve answers for the canonical topic. "
            + "Return one answer exactly as written, with sourceIds containing only " + entry["id"] + ". "
            + "Do not invent or rewrite text. Canonical topic: " + entry["title"]
            + ". Answer A: " + entry["answer"] + " Answer B: " + entry["variant"])


def generation_payload(entry: dict[str, str], language: str) -> dict:
    schema = {"type": "object", "properties": {
        "answer": {"type": "string", "enum": [entry["answer"], entry["variant"]]},
        "sourceIds": {"type": "array", "items": {"type": "string", "enum": [entry["id"]]},
                      "minItems": 1, "maxItems": 1}},
        "required": ["answer", "sourceIds"], "additionalProperties": False}
    return {"contents": [{"parts": [{"text": prompt(entry, language)}]}],
            "generationConfig": {"maxOutputTokens": 220, "temperature": 0.1,
                                 "responseMimeType": "application/json",
                                 "responseJsonSchema": schema}}


def validate_response(response: object, entry: dict[str, str], result: dict) -> None:
    if not isinstance(response, dict):
        result["rejectionReason"] = "invalid_response_structure"
        return
    usage = response.get("usageMetadata")
    if isinstance(usage, dict):
        for field, api_field in (("promptTokens", "promptTokenCount"),
                                 ("candidateTokens", "candidatesTokenCount"),
                                 ("totalTokens", "totalTokenCount")):
            count = usage.get(api_field)
            if type(count) is int and count >= 0:
                result[field] = count
    candidates = response.get("candidates")
    if not isinstance(candidates, list) or not candidates or not isinstance(candidates[0], dict):
        result["rejectionReason"] = "invalid_response_structure"
        return
    candidate = candidates[0]
    finish_reason = candidate.get("finishReason")
    if isinstance(finish_reason, str):
        result["finishReason"] = finish_reason
    if finish_reason != "STOP":
        result["rejectionReason"] = "incomplete_candidate"
        return
    content = candidate.get("content")
    parts = content.get("parts") if isinstance(content, dict) else None
    if not isinstance(parts, list) or not parts or not isinstance(parts[0], dict):
        result["rejectionReason"] = "invalid_response_structure"
        return
    raw = parts[0].get("text")
    if not isinstance(raw, str) or not raw:
        result["rejectionReason"] = "invalid_response_structure"
        return
    try:
        parsed = json.loads(raw)
    except (ValueError, TypeError):
        result["rejectionReason"] = "invalid_generated_json"
        return
    if not isinstance(parsed, dict):
        result["rejectionReason"] = "invalid_generated_structure"
        return
    answer = parsed.get("answer")
    citations = parsed.get("sourceIds")
    if not isinstance(answer, str) or not isinstance(citations, list) or len(citations) != 1 \
            or not isinstance(citations[0], str):
        result["rejectionReason"] = "invalid_generated_structure"
        return
    result["generatedAnswer"] = answer
    result["citationCorrect"] = citations == [entry["id"]]
    if not result["citationCorrect"]:
        result["rejectionReason"] = "invalid_citation"
        return
    answer = answer.strip()
    if not answer or len(answer) > 700 or "http://" in answer or "https://" in answer \
            or answer != entry.get("variant"):
        result["rejectionReason"] = "unapproved_answer"
        return
    result["accepted"] = True
    result["fallback"] = False
    result["servedAnswer"] = entry["variant"]
    result["rejectionReason"] = None


def benchmark_case(model: str, entry: dict[str, str], language: str, key: str, timeout: int = 8) -> dict:
    start = time.perf_counter()
    result = {"httpStatus": None, "latencyMs": None, "generatedAnswer": None,
              "servedAnswer": entry["answer"], "citationCorrect": False, "accepted": False,
              "fallback": True, "promptTokens": None, "candidateTokens": None, "totalTokens": None,
              "finishReason": None, "rejectionReason": None, "humanScores": {"factualCorrectness": None,
              "relevance": None, "completeness": None, "simplicity": None, "languageQuality": None}}
    if not entry.get("variant") or entry["variant"] == entry["answer"]:
        result.update(httpStatus="not_sent", latencyMs=0, rejectionReason="no_approved_alternative")
        return result
    payload = generation_payload(entry, language)
    try:
        response = request_json(API + "/" + model + ":generateContent", key, payload, timeout)
        result["httpStatus"] = 200
        validate_response(response, entry, result)
    except HTTPError as error:
        result["httpStatus"] = error.code
        result["rejectionReason"] = "http_error"
    except (URLError, TimeoutError, OSError):
        result["httpStatus"] = "network_error"
        result["rejectionReason"] = "network_error"
    except ValueError:
        result["httpStatus"] = "invalid_json"
        result["rejectionReason"] = "invalid_response_json"
    finally:
        result["latencyMs"] = round((time.perf_counter() - start) * 1000, 1)
    return result


def summarize(rows: list[dict]) -> dict:
    latencies = [row["latencyMs"] for row in rows if row["httpStatus"] == 200]
    return {"requests": sum(row["httpStatus"] != "not_sent" for row in rows),
            "http200": sum(row["httpStatus"] == 200 for row in rows),
            "accepted": sum(row["accepted"] for row in rows),
            "fallbacks": sum(row["fallback"] for row in rows),
            "citationCorrect": sum(row["citationCorrect"] for row in rows),
            "medianLatencyMs": round(statistics.median(latencies), 1) if latencies else None,
            "promptTokens": sum(row["promptTokens"] or 0 for row in rows),
            "candidateTokens": sum(row["candidateTokens"] or 0 for row in rows),
            "totalTokens": sum(row["totalTokens"] or 0 for row in rows)}


def save_report(report: dict) -> None:
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=REPORT.parent,
                                         prefix=".civicassist-benchmark-", suffix=".tmp", delete=False) as output:
            temporary = Path(output.name)
            json.dump(report, output, ensure_ascii=False, indent=2)
            output.write("\n")
        os.replace(temporary, REPORT)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dry-run", action="store_true", help="Validate public cases without an API call")
    parser.add_argument("--timeout-seconds", type=int, default=8, choices=range(5, 21))
    args = parser.parse_args()
    entries = knowledge()
    if args.dry_run:
        print(f"Validated {len(CASES)} approved public cases; no API requests sent.")
        return 0
    key = os.environ.get("GEMINI_API_KEY", "")
    if not key:
        print("GEMINI_API_KEY is unavailable; run the secure PowerShell wrapper.", file=sys.stderr)
        return 2
    try:
        available = listed_models(key)
    except (HTTPError, URLError, TimeoutError, ValueError):
        print("Could not verify this account's model list; no generation requests sent.", file=sys.stderr)
        return 3
    report = {"runAtUtc": datetime.now(timezone.utc).isoformat(), "method": "Approved public answer selection; no unrestricted generation",
              "modelList": available, "models": {}, "limitations": ["Account billing tier requires user confirmation in AI Studio.",
              "Human quality scores are unfilled until a reviewer scores public answers.",
              "This direct API benchmark does not measure full application or browser latency."]}
    save_report(report)
    try:
        for model in MODELS:
            if not available.get(model, False):
                report["models"][model] = {"unavailable": "Not listed with generateContent for this key"}
                save_report(report)
                continue
            rows: list[dict] = []
            unavailable = 0
            report["models"][model] = {"cases": rows, "summary": summarize(rows)}
            save_report(report)
            for identifier, language, scenario, previous in CASES:
                entry = entries[identifier]
                outcome = benchmark_case(model, entry, language, key, args.timeout_seconds)
                rows.append({"caseId": identifier, "language": language, "scenario": scenario,
                             "previousKnowledgeId": previous, "canonicalQuestion": entry["title"],
                             "source": entry["source"], "approvedAnswer": entry["answer"], **outcome})
                report["models"][model]["summary"] = summarize(rows)
                save_report(report)
                if outcome["httpStatus"] == 429:
                    report["limitations"].append("Stopped after HTTP 429 to preserve free quota.")
                    break
                unavailable = unavailable + 1 if outcome["httpStatus"] in ("network_error", 503) else 0
                if unavailable >= 3 or outcome["httpStatus"] == 503:
                    report["limitations"].append("Stopped this model after repeated unavailability.")
                    break
                if outcome["httpStatus"] != "not_sent":
                    time.sleep(2)
            if rows and rows[-1]["httpStatus"] == 429:
                break
    except KeyboardInterrupt:
        report["limitations"].append("Interrupted; completed cases remain in this report.")
        return 130
    finally:
        save_report(report)
    print("Saved public-output benchmark to", REPORT)
    for model, data in report["models"].items():
        print(model, data.get("summary", data.get("unavailable")))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
