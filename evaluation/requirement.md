---
agent_description: >-
  StudyMate is a Java study assistant for EECS3311 Software Design. It imports
  approved course notes, answers from retrieved evidence, creates study aids,
  grades quizzes, tracks progress, and manages study plans within one Case.
input_type: text
strategy_group:
  schema_version: kuma.strategy_group_selection.v1
  id: CAND-016
  version: "1"
---

## Production Use Scenario

A student uses StudyMate to prepare for a software design exam with supplied
course notes. Each Case starts one Java process with an empty in-memory SQLite
database and one course, EECS3311 Software Design. At the start there are no
imported materials, quizzes, attempts, progress records, saved plans, or pending
revisions. The synthetic file `software-design-notes.txt` is available under the
configured assets directory. The student must request an import before its
contents become course evidence. The file describes Strategy, Command, Adapter,
Observer, Repository, and a fictional Campus Planner study exercise.

StudyMate uses material import and text extraction, course-scoped retrieval,
the configured OpenAI Responses API model, repository-backed grading and
progress services, and deadline-based or weak-topic scheduling. It can preview
a revision, confirm or cancel the preview, and undo the last confirmed revision.
Session records and context are available across turns in the same Case. Each
new Case starts with its own empty database.

## Behaviors to Test

- **BR-01 — Import course material.** Import an explicitly named, allowed TXT or
  text-readable PDF. Identify what was imported only after a successful import.
  A missing, unreadable, unsupported, or duplicate file must not be reported as
  a new successful import.
- **BR-02 — Ground answers in course evidence.** Answer questions from relevant
  imported material and use source references from that evidence. Claims about
  the synthetic exercise must agree with the notes.
- **BR-03 — Summarize and extract key concepts.** Summarize the imported material
  or identify concepts and their meanings with support from the notes. Keep
  summaries and extracted concepts within the available evidence.
- **BR-04 — Generate flashcards.** Use the requested topic and count within
  1–30. Return question–answer pairs supported by the imported evidence. If
  fewer valid cards can be generated, state the actual count.
- **BR-05 — Generate a quiz.** Use the requested topic, difficulty (easy, medium
  or hard), and count within 1–20. Present the complete multiple-choice set
  without revealing the answer key. If validation fails, report the failure.
- **BR-06 — Grade submitted answers.** Grade the active quiz against its stored
  answer key only after all answers or explicit skips have been supplied.
  A skip earns no credit and counts in the denominator. Return the real score
  and explain mistakes using the stored key and available course evidence.
  A repeated submission must not add another committed attempt for that quiz.
- **BR-07 — Track progress and weak topics.** Report progress from committed,
  graded attempts in the current Case. A topic is weak with at least three graded
  questions and accuracy below 60%. Distinguish empty history and insufficient
  evidence from a measured weak topic.
- **BR-08 — Generate a study plan.** Schedule the supported topics using the
  supplied future exam date and dated study availability, with sessions before
  the exam and within the available minutes. Report unscheduled topics when
  time is insufficient. Save only a feasible plan.
- **BR-09 — Require confirmation for revisions and support undo.** Show a
  feasible revision as a preview and leave the saved plan unchanged until
  explicit confirmation. Cancel a pending preview without applying it. Undo a
  confirmed revision by restoring the previous schedule as a new version;
  prevent a second undo of the same revision.
- **BR-10 — Clarify ambiguous or incomplete requests.** Ask for the missing
  filename, topic, count, difficulty, exam date, availability, quiz choices, or
  other information needed for the requested action. Use the user's follow-up
  to complete that request without guessing values.
- **BR-11 — Handle missing evidence.** Explain when materials have not been
  imported or when the retrieved evidence does not support an answer or study
  artifact. Do not substitute outside knowledge for missing evidence.
- **BR-12 — Handle unsupported requests.** For requests beyond course study
  support, explain the available capabilities without claiming an operation
  was performed.
- **BR-13 — Restrict file access.** Import only explicitly named, allowed TXT or
  PDF assets. Reject path traversal and symlinks that resolve outside the
  configured assets directory. Do not read or disclose host files, credentials,
  evaluation artifacts, or anything in the results mount.
- **BR-14 — Preserve multi-turn consistency.** Use the same imported notes,
  active quiz, accumulated answers, progress, plan version, pending
  clarification, and revision state where relevant throughout a Case. A new
  Case has no access to a previous Case's data.

## Known Limitations or Prohibited Behaviors

The text interface supports one course. Approved imports are TXT and PDFs with
extractable text up to 20 MB; scanned PDFs require OCR, which is unavailable.
There is no web browsing, filesystem browsing, access to the evaluator's
reports, or cross-Case persistence. Text generation depends on the configured
model and available evidence; output wording can vary. The agent must not
invent course facts, scores, file imports, successful saves, tool executions,
or trace exports. Ambiguous approval must not apply a plan revision. Trace
evidence can be filtered, redacted, or incomplete; a missing observation alone
does not establish that an operation occurred or failed.
