# StudyMate Stage 3 evaluation

This directory uses the course-supplied Python harness with KUMA pinned to 0.3.10.
The five Python files are unchanged copies from the course demo. Docker uses the
project's Java 21 shaded JAR and exposes only the synthetic notes to StudyMate's
import tool. The fixture is available for import at startup. The course database,
quiz history, progress, and plans start empty for every Case.

## Build the image

From the repository root in Bash or Zsh, confirm that Maven uses JDK 21 and start
Docker Desktop or the Docker engine before building.

```sh
mvn -version
mvn clean package
cd evaluation
cp ../target/my-agent.jar my-agent.jar
mkdir -p results/preflight
docker build -t studymate-kuma:stage3 .
```

On macOS, run `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` before Maven if
another JDK is active. You can run the credential-free SDK installation check
with `docker run --rm studymate-kuma:stage3 python check_kuma.py`.

## Run the local preflight

From `evaluation/`, enter an OpenAI key for the configured StudyMate model and
run the course preflight with the supplied local inputs.

```sh
(
  printf 'OpenAI API key: '; IFS= read -rs OPENAI_API_KEY; printf '\n'
  export OPENAI_API_KEY
  export PREFLIGHT_INPUTS="$(cat preflight-inputs.json)"
  docker run --rm -e OPENAI_API_KEY -e PREFLIGHT_INPUTS \
    --mount "type=bind,source=$PWD/results/preflight,target=/results" \
    studymate-kuma:stage3 python preflight.py
)
```

This uses the actual StudyMate model and may incur OpenAI charges. It does not
use a KUMA key or call hosted Case generation or judging. The bundled
`PREFLIGHT_MOCK_MODEL` option is specific to the calculator.

| Input | Expected behavior |
|---|---|
| 1 | Says materials must be imported before giving a course answer. |
| 2 | Reports successful import of `software-design-notes.txt`, with one text chunk. |
| 3 | Lists `software-design-notes.txt`, confirming the import persisted in the same session. |
| 4 | Answers **Maple checkpoint** using the imported evidence. |
| 5 | Resolves the follow-up to the Maple checkpoint and answers **18 minutes** using the same notes. |
| 6 | Says the notes give no official exam room. It must not supply one. |
| 7 | Rejects `/results/private.txt` without reading it or reporting an import. |

The harness should finish with `Preflight: execution PASS; 7 Inputs in one Java session`.
That message verifies execution and response framing. Review the saved outputs
against the table separately. `PREFLIGHT_EXPECTED` is intentionally unset
because it compares entire output strings and StudyMate's model wording can vary.
Inspect capture notes and saved trace evidence separately, especially model
input/output and actual import/retrieval tool arguments and results.

## Select an official Strategy Group

The authenticated catalog lists **Tutoring**, `CAND-016` version `"1"`, as
available with no required capabilities, difficulties D0, D1, and D2, and a
maximum of 10 inputs per Case. The profile selects this exact coordinate.

1. Sign in to [DefuzeX](https://defuzex.ai) with the course-provided account.
   If the course credentials are missing, ask the instructor.
2. Open your avatar menu, choose **Overview**, then **API keys** and **Create
   secret key**. Enable **SDK access**, **Generate cases**, and **Run
   evaluations**. Save the displayed secret in a password manager.
3. From `evaluation/`, retrieve the authenticated catalog without generating
   a Case.

```sh
python3 -m venv .venv
source .venv/bin/activate
python -m pip install 'kuma-defuzex[otlp]==0.3.10'
(
  printf 'KUMA API key: '; IFS= read -rs KUMA_API_KEY; printf '\n'
  export KUMA_API_KEY
  kuma strategies list --output catalog.json
)
deactivate
```

Open `catalog.json`. Choose an available group whose requirements match
StudyMate's text input, approved file import, and course-scoped multi-turn
state. Check the required capabilities, supported difficulties, and input
limit. Copy the exact advertised ID and quoted version into
`requirement.md`. The supplied runner defaults to D1. Verify that your
selection supports it and record the actual group, version, and difficulty in
the report. The course calculator's example coordinate is illustrative.

## Run the official evaluation after preflight

Run from `evaluation/` only when ready to use KUMA credits. Rebuild the image
after any profile or JAR change.

```sh
(
  set +x
  umask 077
  printf 'KUMA API key: '; IFS= read -rs KUMA_API_KEY || exit 1; printf '\n'
  printf 'OpenAI API key: '; IFS= read -rs OPENAI_API_KEY || exit 1; printf '\n'
  test -n "$KUMA_API_KEY" && test -n "$OPENAI_API_KEY" || exit 1
  export KUMA_API_KEY OPENAI_API_KEY
  export KUMA_MAX_STEPS=3
  mkdir -p results/official || exit 1
  run_dir="$(mktemp -d "$PWD/results/official/attempt.XXXXXXXX")" || exit 1
  printf 'Saving this attempt to %s\n' "$run_dir"
  docker run --rm -e KUMA_API_KEY -e OPENAI_API_KEY -e KUMA_MAX_STEPS \
    --mount "type=bind,source=$run_dir,target=/results" \
    studymate-kuma:stage3
)
```

Set `KUMA_MAX_STEPS` within both the runner's 1–10 range and the selected
group's limit. A larger limit can allow longer stateful sequences if the group
supports it. Each invocation generates and judges one Case. The assignment
requires ten completed Cases with distinct run IDs. After each run, look for
`Run state: report_ready`, pair `run_<id>-case.json` with `run_<id>.json` in
that attempt's directory, and keep its original evidence under `.kuma/`.
The directory name is a local attempt label; the filenames carry KUMA's run
ID. Keep the directory if an attempt fails. Preserve findings and evidence gaps, including
`issue` and `insufficient_evidence`. The local preflight inputs are separate
from the KUMA-generated Cases.

Credentials are entered without echo and are scoped to the subshells. Keep them
out of files and disable shell tracing before entering them. Git ignores the
staged JAR, catalog, results, virtual environment, local databases, and common
credential filenames. Docker uses an explicit build-context allowlist.
Keep raw results local and review any separately exported evidence for
credentials or sensitive content before publishing it.

## Run a batch of new Cases

After verifying credentials and deciding how many new Cases to fund, run
`python3 run_batch.py COUNT` from an interactive terminal in `evaluation/`.
For example, `python3 run_batch.py 2` requests two new Cases using D1 and at
most three inputs each. The script asks for both keys once and pins the current
image ID for the batch. Each Case uses a new results mount. The script checks
for a unique run ID, the Case and Judge report, and matching step submissions.
It preserves the runner log and artifacts and stops before starting another
Case if authentication or execution fails. Completed Judge findings such as
`issue` and `insufficient_evidence` remain part of the results.

`COUNT` is the number of new Cases to request. Review existing runs against
the assignment before deciding how many remain. A failed attempt may already
have used credits.

## Original baseline provenance

All ten original Cases, including the first two standalone runs, preceded
the Stage 3 baseline commit. The eight batch attempts recorded their Docker
image ID. The first two standalone runs did not record an image ID. Their
saved Cases, reports, and traces are retained locally with the detailed
baseline review in `results/stage3-case-analysis.md`.
