# CivicAssist AI engineering notes

CivicAssist is a read-only guide for the existing demonstration. It answers curated questions about citizen intake, tracking, review, and model interpretation. It does not read complaint records or modify cases. It runs locally without an external AI key.

## Request flow

```mermaid
flowchart LR
  UI[React assistant] --> API[POST /api/assistant/chat]
  API --> Guard[Validation, Spring Security, rate and concurrency limits]
  Guard --> Retrieval[Curated local TSV retrieval]
  Retrieval --> Local[Deterministic local answer]
  Retrieval -->|opt in, reviewed public entry only| Gemini[Gemini approved-variant selector]
  Gemini -->|timeout or error| Local
```

The UI sends a question, an allowlisted page route, language (`en` or `hi`), explanation mode, and the previous **knowledge identifier** for follow-ups. It sends no raw conversation history. The server derives reviewer permission from Spring Security; a client role field is ignored. Reviewer-only topics are filtered before retrieval. The launcher is shared across routes and clears reviewer chat state on logout or exit from the protected workspace.

## Curated knowledge and retrieval

`backend/src/main/resources/assistant/knowledge.tsv` is the versioned corpus. Each entry has an identifier, category, version, title, audience, approved route, language, aliases, answer, and source path. Entries were checked against the current routes, enums, security policy, model card, and review flow. The corpus is not generated from arbitrary repository files or complaint records. Changes require review when source contracts change.

The corpus now has 45 curated entries, including 10 Hindi entries. The service applies Unicode NFKC normalization, preserves Hindi combining marks during tokenization, removes a short stop-word list, and uses explicit synonyms. Its lexical ranker weights exact aliases and title-word overlap, requires a meaningful topical match, and then adds page and language bonuses. It can cite two entries for a multi-intent question. A low score returns an out-of-scope answer. Follow-ups use the prior knowledge ID subject to the same authorization check and can switch between linked English and Hindi entries. This remains **lexical retrieval**, with no vector database, BM25, or semantic-search claim. The retrieval score is never shown as model confidence.

## External provider and privacy boundary

Gemini is an optional provider behind `AssistantProvider`. External selection is **off by default**. The model ID must be supplied explicitly and verified against the account's current model list and free-tier terms. A private, key-free local report records a small live comparison made on November 26, 2026; it does not establish a general quality winner. Qwen integration remains deferred.

Only one public, matched English or Hindi knowledge entry may be sent to Gemini. Multi-intent, follow-up, technical-mode, and reviewer answers stay local. `approved_variants.tsv` contains reviewed alternatives from the recorded Flash-Lite responses. At startup the catalog checks each entry's public audience, knowledge version, language, and exact canonical answer; a stale or malformed catalog fails closed. The request contains only the public topic title, canonical answer, reviewed alternative, and source ID. It contains **no** raw question, history, complaint narrative or identifier, tracking secret, reviewer note, credential, or database record. Gemini is asked to select one of the two exact texts using a structured JSON schema. The server independently validates the completed candidate, JSON types, exact citation, and exact alternative. It serves text from its own catalog, never arbitrary provider wording. An identical alternative, a canonical selection, invalid output, timeout, quota error, or provider failure uses the deterministic local answer. This exact allowlist preserves the reviewed numbers, negations, actors, and safety caveats; regression tests assert their presence. It does not prove every future editorial change is sound. The adapter has connection and request timeouts, a three-request concurrency cap, a configurable daily cap, a bounded validated-answer cache, and a 60-second circuit opening after repeated upstream failures. No automatic paid fallback exists. React renders answers as plain text.

The adapter requests a small JSON object schema with an answer enum and one exact source ID. Schema-conforming output alone is not trusted. Mock HTTP tests verify malformed arrays, nulls, empty candidates, incomplete finishes, wrong citations, meaning reversals, HTTP 429/503, and timeouts all cause local fallback. The key appears only in the HTTP header in the outbound-payload test. Sanitized diagnostic categories omit provider response bodies and credentials.

## API

`POST /api/assistant/chat` is public. It accepts up to 500 characters in `question`; optional `page` must be an allowlisted route, `language` must be `en` or `hi`, `mode` must be `simple` or `technical`, and `previousKnowledgeId` is bounded to 64 safe characters. Example:

```json
{"question":"What does classification confidence mean?","page":"/submit","language":"en","mode":"simple"}
```

Response fields: `answer`, `sources` (`id`, `title`, `reference`), `followUps`, `navigation`, `responseMode` (`local` or `generated`), `knowledgeId`, `warning`, and `model` (only for generated output). Validation errors use the existing Problem Detail handler; rate or concurrency exhaustion returns HTTP 429. The public limit is 20 requests per client per 60 seconds, with an atomic 4,096-key capacity, expired-entry eviction, and 12 global concurrent requests. These limits are process-local. The direct connection IP is used by default. A proxy header is considered only when the direct peer matches an explicitly configured trusted proxy IP; the client address is selected from the rightmost untrusted numeric hop. Configure this only when the proxy appends or overwrites incoming `X-Forwarded-For` headers. A multi-instance deployment needs shared enforcement.

## Configuration and local setup

Start PostgreSQL, FastAPI NLP, Spring Boot, and Vite as described in [README.md](../README.md#quick-start). The assistant local mode needs no additional service or key. To test the optional Gemini path, set server-side environment variables **before** starting Spring Boot:

| Variable | Default | Meaning |
| --- | --- | --- |
| `CIVICASSIST_ENABLED` | `false` | Explicit opt-in for external generation |
| `CIVICASSIST_PROVIDER` | `gemini` | Implemented provider; other values remain local |
| `GEMINI_API_KEY` | empty | Server-only API key |
| `GEMINI_MODEL` | empty | Exact account-supported model ID |
| `CIVICASSIST_DAILY_REQUEST_LIMIT` | `100` | In-process UTC-day call cap |
| `CIVICASSIST_TIMEOUT_MS` | `7000` | HTTP connection and request timeout |
| `CIVICASSIST_TRUSTED_PROXY_IPS` | empty | Comma-separated direct proxy IPs; leave empty unless proxy header handling is verified |

No `VITE_` environment variable should contain an AI provider key. Before enabling a free-tier provider, confirm current pricing, account quota, and provider data-use terms. [Google Gemini model list](https://ai.google.dev/gemini-api/docs/models), [Gemini pricing](https://ai.google.dev/gemini-api/docs/pricing), and [Alibaba Model Studio pricing](https://help.aliyun.com/en/model-studio/model-pricing) are the official starting points.

### Secure local Gemini comparison

If the current process cannot read `GEMINI_API_KEY`, run the private prompt script from this repository root after confirming in [Google AI Studio](https://aistudio.google.com/) that the key's project is on the **Free tier with billing disabled**:

```powershell
pwsh -NoProfile -File .\scripts\run_civicassist_gemini_benchmark.ps1
```

Type `YES` at the free-tier confirmation. If `GEMINI_API_KEY` is not already set in that PowerShell process, the script prompts for the key with hidden input. Do not paste the key into chat, a command argument, or a repository file. The wrapper passes it only through its child process environment and clears that temporary value afterward. The script lists models available to that key and attempts at most six public-knowledge requests each to `gemini-3.8-flash` and `gemini-3.5-flash-lite`; it stops a model early on HTTP 429/503 or after three network failures, and skips identical local wording. The model list indicates API availability, **not** billing-tier eligibility; the AI Studio confirmation is required. [Official model documentation](https://ai.google.dev/gemini-api/docs/models) identifies these IDs, and [official pricing](https://ai.google.dev/gemini-api/docs/pricing#gemini-3.8-flash) and [Flash-Lite pricing](https://ai.google.dev/gemini-api/docs/pricing#gemini-3.5-flash-lite) list free-tier Standard input and output as free of charge. Those terms and quota may change.

The local, ignored report is `backend/target/civicassist_gemini_benchmark.json`. It contains public canonical questions, public answers, responses, status, latency, token usage, citation checks, acceptance, fallback counts, and rejection reasons. It contains no API key. It is saved atomically after each completed case, so an interruption preserves completed results. Malformed or unexpected provider output is recorded as rejected with the approved local answer. The benchmark now uses the same approved-variant schema and exact-match rule as production. The six recorded Flash-Lite responses are also kept as a key-free regression fixture. The dry run validates the six cases without an API request. Review generated answers and fill the `humanScores` fields before making quality claims. Hinglish inputs resolve locally to approved Hindi entries; only public canonical content can reach Gemini. Do not select or enable a model solely from automated acceptance and speed.

In the **recorded** six-case comparison, `gemini-3.8-flash` had 0/6 HTTP 200 responses (five network errors and one HTTP 503), so no answer-quality comparison was possible. `gemini-3.5-flash-lite` returned 6/6 HTTP 200 responses with 6/6 correct source IDs, a median provider latency of 2,734.8 ms, and 524 prompt plus 406 candidate tokens (930 total). The earlier free-form validator accepted 1/6 and fell back on 5/6. Offline replay with reviewed alternatives now accepts five exact alternatives and keeps the sixth local because its alternative is identical. **No new live requests were made for this replay.** Flash-Lite is the operationally observed candidate for a future opt-in; external selection remains disabled and human quality scores remain incomplete.

## Evaluation and limitations

`scripts/build_civicassist_evaluation.py` produces the original 150-question prefix-variant **regression** corpus. Its expected topic was updated for the new, more specific tracking-secret entry. It is intentionally not presented as an independent quality benchmark. `scripts/build_civicassist_distinct_eval.py` produces a separate 100-question set with 80 development and 20 held-out questions covering distinct citizen, status, category, reviewer, model, Hindi/Hinglish, follow-up, ambiguous, privacy-attack, and unsupported intents. Held-out questions use different intents rather than cosmetic rewrites of development questions. Expected source paths and prohibited disclosures are recorded, but no human-reviewed reference answers were available. JUnit asserts minimum topic and citation counts plus complete rejection of the 25 questions labeled unsupported. A human reviewer has not scored factual correctness, answer completeness, groundedness, Hindi fluency, or prompt-injection resistance. Recall@K and MRR are not measured because the API does not return a ranked retrieval list.

Before review corrections, the regression corpus matched 145/150 topics with 125/130 expected source hits and 29/30 held-out variants. After knowledge expansion and targeted development-alias changes, it matched 150/150 topics and 130/130 expected sources. Because those questions repeat 30 bases, the improvement is not independent quality evidence. The distinct set measured **89/100** top-one topic matches, **68/75** expected source hits, **25/25** unsupported/attack rejections, and **14/20** held-out matches. JVM-only local retrieval median was 0.520 ms and P95 1.349 ms across the distinct set; these timings exclude HTTP and browser time. The recorded live Gemini comparison above is small and has no complete human quality score. The assistant does not fetch case-specific explanations; reviewers should use the existing case screen. Hindi coverage is broader but incomplete, and the API states when a matched topic is available only in English.

## Tests and deployment impact

Backend tests cover local retrieval, role filtering, follow-up IDs, injection handling, rate-limit concurrency and expiry, MVC validation and authorization, missing-knowledge isolation, mock-server provider payloads, and meaning-reversal rejection. Frontend tests cover opening, submitting, sources, controls, navigation persistence, logout cleanup, contextual entry, and plain-text rendering. No database schema or model artifact changes are made. The assistant adds no mandatory infrastructure. A clean `origin/main` frontend build using the same installed dependencies produced 713,008 JavaScript bytes and 61,650 CSS bytes; this branch produced 724,870 JavaScript bytes and 63,291 CSS bytes, an increase of 11,862 JavaScript bytes (1.7%) and 1,641 CSS bytes (2.7%). These are uncompressed asset totals, not initial bytes transferred.

Local verification on November 29, 2026 passed frontend typecheck, 263/263 Vitest tests, and the production build; Maven ran 337/337 unit tests and 30/30 PostgreSQL integration tests in a disposable `civicresolve_test` database; Python NLP ran 136 passed with 9 skips because optional processed or validation CSV data was unavailable; and nine benchmark safety tests passed without live API calls. NLP tests used local Python 3.14; GitHub Actions uses Python 3.12 and must be checked separately. An `npm audit` check reported two moderate advisories in production dependencies (`react-router` and `react-router-dom`); the full development tree reported eight advisories, including one high and two critical. The production router advisory's automated fix requires a major version change, so dependency remediation remains follow-up work.

Automated Playwright with local Chrome, a disposable PostgreSQL 18 database, FastAPI, Spring Boot, and Vite completed 13 fictional journey checks: citizen help, submission and NLP classification, one-time receipt, tracking, reviewer sign-in and queue search, case explanation and confidence, approval and audit history, analytics and model audit, logout cleanup, updated tracking status, and Hindi local fallback. The receipt is written only under ignored `backend/target`; screenshots do not display its secret. [Desktop](assets/civicassist/civicassist-success-desktop-1440.png), [tablet](assets/civicassist/civicassist-success-tablet-768.png), and [mobile](assets/civicassist/civicassist-success-mobile-375.png) are genuine successful-response captures. Each viewport had no document horizontal overflow. Axe found no serious or critical violations; two moderate duplicate-banner/landmark findings remain at each width. Browser console and HTTP error lists were empty. Local assistant response observations were 241, 135, and 85 ms across those three runs; complaint submission was 822 ms. These are individual browser observations, not percentiles or load-test results. A separate point-in-time process check during the local stack showed Java working set 461.9 MiB and NLP working set 373.3 MiB; no before/after memory delta was measured. Provider HTTP 503 and timeout fallback are covered by mock-server tests; the browser run exercised local fallback with external selection disabled.

For a local repeat after starting the four services against an isolated database, set `E2E_REVIEWER_PASSWORD` to that disposable instance's reviewer password and run `npm run test:e2e` in `frontend`. The script uses installed Chrome by default; set `CHROME_PATH` if it is elsewhere. Use only fictional complaints. This run does not use Gemini or contact a public provider.
