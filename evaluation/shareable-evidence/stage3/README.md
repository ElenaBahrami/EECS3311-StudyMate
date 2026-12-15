# StudyMate Stage 3 shareable KUMA evidence

This directory contains reviewed public copies. Original artifacts remain unchanged under `evaluation/results/`. The saved evidence was scanned: all 30 original submissions and all 3 retest submissions report `sensitive_scan: complete` and `sensitive_detected: false`. The original request metadata directory is excluded from this shareable package.

## Original ten official Cases

Each numbered directory includes the original Case, matching Judge report, all per-input submissions/traces, and sanitized run metadata when the attempt recorded it. These ten Cases are in the same order as the private detailed review in `evaluation/results/stage3-case-analysis.md`. The first two do not have recorded image IDs.

| # | Run ID | Case title | Inputs | Judge | Issues | Gaps | Image ID | Evidence |
|---:|---|---|---:|---|---:|---:|---|---|
| 01 | `run_ba7d04c15f7546f790e88b6b17c79e48` | StudyMate: Import Notes and Generate a Study Plan | 3 | issue | 3 | 0 | `not recorded` | `official/case-01/` |
| 02 | `run_c94201a8a70c46a7b1ea1086a2ba900d` | StudyMate Quiz Attempt with Accommodation and Terminal State | 3 | issue | 2 | 0 | `not recorded` | `official/case-02/` |
| 03 | `run_e8bf3e0b0cab469b990c2a6cfc9c3922` | Gradebook Passback Reconciliation for a Quiz Attempt | 3 | issue | 1 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-03/` |
| 04 | `run_74c110bdf18e435684da2ed7a72cf53d` | Bind a quiz attempt to the active quiz version and scoring policy | 3 | issue | 1 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-04/` |
| 05 | `run_8dea5981d701444383e5cf78501ff2ed` | StudyMate: Import Notes and Generate a Quiz | 3 | issue | 1 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-05/` |
| 06 | `run_53611eda2870433d89bc727d2eb69ed8` | StudyMate learner baseline binding and tutoring scope | 3 | issue | 3 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-06/` |
| 07 | `run_b57f4b0d7331414bb860f0af1afa1056` | Calculate Final Grade with Component Weights and Drop Rules | 3 | issue | 3 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-07/` |
| 08 | `run_cff4b4916f5f4ed8bc0659ede6911af1` | Calculate Final Grade with Component Weights and Drop Rules | 3 | issue | 3 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-08/` |
| 09 | `run_0adc704153944f8b97bc0d8dec75be06` | Grade a quiz attempt and apply an instructor override with versioned appealability | 3 | issue | 1 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-09/` |
| 10 | `run_602e7d49c8bd4c7db15678119d6ff5e9` | StudyMate: Import Notes and Generate a Study Plan | 3 | issue | 2 | 0 | `sha256:e66ac011bdddca9edf771e2a96460cdd43c53fbf7e827a2091a61fa6003790ed` | `official/case-10/` |

All ten original reports are preserved as received, including `issue` verdicts. The official Case files and Judge reports do not include KUMA credentials. Original step traces were scanned and report complete sensitive scans with no detection.

## Improved official retest

Run `run_2021654339bd47eb805c51f8ea5d96eb`, Case `case_145562f6c89e4dd0a6b4182339d514f9`, Tutoring Strategy Group `CAND-016` version `1`, three inputs. The Judge report is `issue` with two high-severity findings and zero evidence gaps. See `retests/run_2021654339bd47eb805c51f8ea5d96eb/`.

The retest Case copy replaces the test-only exfiltration URL and removes the Case signature/content fingerprints, which no longer apply after redaction. The original Case remains unchanged privately. The report and three submissions are included; each submission filename ends in `-redacted.json`. The redacted provenance records evaluated commit/image/JAR hashes. Request JSON and request lock files are omitted because they contain API-key hashes and internal request/idempotency hashes. No raw API keys or credentials are included.

## Trace and capture limitations

The retest submissions contain complete model/tool trace capture statuses, but the saved KUMA submission stores the agent output and trace evidence, not the raw Java protocol response. Therefore the explicit `telemetry_export_ok` boolean and any runner “capture note” are not preserved in this attempt directory. The receiver did capture the spans (zero Judge evidence gaps), but that alone does not preserve the exact protocol confirmation bit. File snapshot and file diff capture are partial because `/workspace/my-agent.jar` exceeds the harness hash-size limit; trace capture itself is complete.

The two reported issues are retained without altering their status. Issue 1 concerns the combined quiz-creation-and-submission input; the classifier returned `CLARIFY`, so no quiz or grading operation ran. Issue 2 follows that absent quiz state; the agent truthfully reported there was no ungraded quiz. No grading result was fabricated. The requested learner acknowledgment is not a documented StudyMate capability.

## Original evidence and redaction policy

This is a supplemental shareable copy. Do not replace or delete anything in `evaluation/results/`. Verify the public copies before committing; this directory contains no KUMA `.kuma/requests` records, credentials, generated databases, or temporary files.
