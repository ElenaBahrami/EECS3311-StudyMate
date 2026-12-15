#!/usr/bin/env python3
"""Run official StudyMate Cases sequentially, with a fresh results mount per Case."""

import argparse
import getpass
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parent
RESULTS = ROOT / "results"
IMAGE = "studymate-kuma:stage3"
RUN_ID = re.compile(r"run_[0-9a-f]+")
FAILURE_OUTPUT = "StudyMate could not complete that request. Please try again."


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def verify_attempt(directory, seen, report_ready, auth_error):
    if auth_error:
        raise ValueError("Authentication failed. Check the corresponding API key before retrying.")
    cases = list(directory.glob("run_*-case.json"))
    if len(cases) != 1:
        raise ValueError("Expected one saved KUMA Case.")
    run_id = cases[0].name.removesuffix("-case.json")
    if not RUN_ID.fullmatch(run_id) or run_id in seen:
        raise ValueError("Invalid or duplicate KUMA run ID.")

    report_path = directory / f"{run_id}.json"
    if not report_ready or not report_path.is_file():
        raise ValueError("KUMA did not reach report_ready and save a Judge report.")
    report = read_json(report_path)
    if report["run_id"] != run_id:
        raise ValueError("The Judge report has a different run ID.")

    expected = [step["step_id"] for step in read_json(cases[0])["case"]["steps"]]
    submissions = directory / ".kuma" / "runs" / run_id / "submissions"
    observed = []
    for path in sorted(submissions.glob("step-*.json")):
        submission = read_json(path)
        observed.append(submission["input_id"])
        if submission.get("status") != "completed" or submission.get("output") == FAILURE_OUTPUT:
            raise ValueError("An agent input failed execution.")
        trace = submission.get("extensions", {}).get("trace_evidence", {})
        for span in trace.get("spans", []):
            for event in span.get("events", []):
                if event.get("name") in {"error.UnauthorizedException", "error.AuthenticationException"}:
                    raise ValueError("Authentication failed in the agent trace.")
    if not expected or observed != expected:
        raise ValueError("Saved submissions do not match the Case inputs.")

    seen.add(run_id)
    return run_id, report["status"]


def run_attempt(image, max_steps, directory, keys, seen):
    print(f"Saving attempt to {directory}", flush=True)
    command = [
        "docker", "run", "--rm", "-e", "KUMA_API_KEY", "-e", "OPENAI_API_KEY",
        "-e", f"KUMA_MAX_STEPS={max_steps}",
        "--mount", f"type=bind,source={directory},target=/results", image,
    ]
    env = {**os.environ, **keys}
    report_ready = auth_error = False
    with (directory / "runner.log").open("x", encoding="utf-8") as log:
        with subprocess.Popen(command, cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              encoding="utf-8", errors="replace") as process:
            for line in process.stdout:
                report_ready |= line.strip() == "Run state: report_ready"
                auth_error |= any(label in line for label in
                                  ("UnauthorizedException", "AuthenticationException", "AuthenticationError"))
                for key in keys.values():
                    line = line.replace(key, "[REDACTED]")
                print(line, end="", flush=True)
                log.write(line)
            if process.wait() != 0:
                if auth_error:
                    raise ValueError("Authentication failed before the runner completed.")
                raise ValueError("Docker or the KUMA runner exited unsuccessfully.")
    return verify_attempt(directory, seen, report_ready, auth_error)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("count", type=int, choices=range(1, 11), metavar="COUNT",
                        help="number of new Cases to generate and judge (1–10)")
    parser.add_argument("--max-steps", type=int, choices=range(1, 11), default=3)
    args = parser.parse_args()
    if not (sys.stdin.isatty() and sys.stderr.isatty()):
        parser.error("use an interactive terminal for hidden API key prompts")

    os.umask(0o077)
    try:
        image = subprocess.check_output(
            ["docker", "image", "inspect", IMAGE, "--format", "{{.Id}}"], text=True
        ).strip()
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", image):
            raise ValueError("Could not pin the evaluated Docker image ID.")
        print(f"Preparing {args.count} paid Case(s) with up to {args.max_steps} inputs each.")
        keys = {name: getpass.getpass(f"{label} API key: ") for name, label in
                (("KUMA_API_KEY", "KUMA"), ("OPENAI_API_KEY", "OpenAI"))}
        if any(not key or any(c.isspace() for c in key) for key in keys.values()):
            raise ValueError("Both API keys must be nonempty and contain no whitespace.")

        official = RESULTS / "official"
        official.mkdir(parents=True, exist_ok=True)
        seen = {path.name.removesuffix("-case.json")
                for path in official.rglob("run_*-case.json")}
        for number in range(1, args.count + 1):
            directory = Path(tempfile.mkdtemp(prefix="attempt.", dir=official))
            (directory / "batch-metadata.json").write_text(
                json.dumps({"image_id": image, "max_steps": args.max_steps,
                            "batch_position": number}, indent=2) + "\n", encoding="utf-8"
            )
            run_id, verdict = run_attempt(image, args.max_steps, directory, keys, seen)
            print(f"Completed {number}/{args.count}: {run_id} ({verdict})", flush=True)
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as error:
        # Parser and transport exceptions can carry raw payloads; only our fixed messages are shown.
        message = str(error) if type(error) is ValueError else "Check the runner log and saved evidence."
        print(f"Batch stopped. {message} Existing attempt directories were preserved.", file=sys.stderr)
        return 1
    except (KeyboardInterrupt, EOFError):
        print("\nBatch stopped. Existing attempt directories were preserved.", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
