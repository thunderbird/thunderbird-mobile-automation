# Thunderbird Mobile Automation

Bots, workflows and other automation for the Thunderbird mobile teams, mostly run as GitHub Actions.

**First time?** Follow the [setup guide](docs/setup.md) to create the GitHub environment, the Matrix
bot account and the secrets.

## Layout

```
packages/tb-common/          shared code for all bots
  tb_common/matrix.py        send to E2EE Matrix rooms from stateless runners
  tb_common/matrix_setup.py  one-time bot device setup (`tb-matrix-setup`)
  tb_common/github.py        small GitHub REST client
bots/<bot-name>/             one package per bot: code, config, tests
bots/label-sync/             Kotlin module (Kotlin Toolchain), see below
labels/                      label-sync config: shared.yml and one file per team
bin/                         command-line launchers
docs/                        setup guide
.github/workflows/<bot>.yml  one workflow per bot
```

The Python bots are a [uv](https://docs.astral.sh/uv/) workspace. To add one, create `bots/<name>/`
with its own `pyproject.toml` (depend on `tb-common = { workspace = true }`), then add a workflow
that runs `uv sync --frozen --package <name>`. Kotlin bots in `bots/` go into the workspace's
`exclude` list in `pyproject.toml`.

```sh
uv sync --all-packages   # install everything
uv run pytest            # tests
uv run ruff check . && uv run ruff format .
```

Kotlin modules are built with the [Kotlin Toolchain](https://kotlin-toolchain.org/) through the
`./kotlin` wrapper, which downloads the toolchain and a JDK on first use. Modules are listed in
`project.yaml`, library versions in `libs.versions.toml`.

```sh
./kotlin check                              # tests, detekt and ktfmt
./kotlin test                               # tests only
./kotlin do formatKotlin -m <module>        # format with ktfmt (kotlinlang style)
./kotlin do coverageReport -m <module>      # coverage of the last test run: XML, HTML and a summary
./kotlin do updateDetektBaseline -m <module>  # accept the current detekt findings
```

- **Tests** use [TestBalloon](https://infix-de.github.io/testBalloon/) (`val MyTest by testSuite { test("…") { … } }`)
  with [AssertK](https://github.com/assertk-org/assertk) assertions.
- **detekt** runs with its default rules plus [`config/detekt.yml`](config/detekt.yml), without type resolution (detekt 1.x
  misreads Kotlin 2.4 code when it resolves types).
- **Coverage** comes from [Kover](https://github.com/Kotlin/kotlinx-kover): its agent records coverage while the tests
  run (`kover-maven-plugin.instrumentation`), and `coverageReport` reports on main classes only.
- The checks, `formatKotlin` and `coverageReport` come from a local plugin,
  [`build-logic/code-quality`](build-logic/code-quality). A module turns them on with
  `plugins: { code-quality: enabled }`. Tool versions are in its `plugin.yaml`.
- ktfmt needs a full JDK. The toolchain's own runtime is trimmed down, so the tools run on the JDK in
  `JAVA_HOME` (GitHub's runners set it). Without it, the checks fail and say so.

## Bots

### stale-pr-reminder

Every weekday at 16:00 UTC (the overlap of Berlin and Vancouver working hours) it posts the
PRs whose requested reviewers haven't responded to encrypted Matrix rooms, grouped by team, with
@mentions: Android PRs (including the shared components and Weblate repos) go to one room, iOS
PRs to another.

- **Stale:** a requested reviewer has been pending for `stale_after_working_days` (Mon–Fri)
  since they were (re-)requested. Only approving, requesting changes or a re-request ends or
  restarts that; comments and pushes don't. For team review requests, any review by someone other
  than the author resets the clock.
- **Teams:** each repo belongs to exactly one team, and its PRs are reported under that team.
- **Sections** show whose PR it is: **Maintainers** (`tb-team` label), **Dependencies** (Dependabot
  and Renovate), **Collaborators** (org members and repo collaborators) and **Community** (everyone
  else).
- **Labels** set the urgency in every section. PRs with `tb-team` or a `priority:` label are
  listed first and their reviewers are @mentioned: `priority: urgent` (stale immediately),
  `priority: high` (1 day), `tb-team` (2 days), `priority: medium` (3 days), `priority: low`
  (5 days). Priority labels also put a marker in front of the PR: 🔴 urgent, 🟠 high, 🟡 medium,
  🔵 low. Other PRs are listed after 10 working days (dependency updates after 3)
  without @mentions. `status: blocked` PRs and drafts are skipped.
- **Mentions:** GitHub logins are mapped to Matrix IDs by the `MATRIX_USERS` secret
  ([setup](docs/setup.md#5-map-github-users-to-matrix-users-optional)), so the mapping isn't
  public. Logs and the job summary only show GitHub logins.

Everything is configured in [`bots/stale-pr-reminder/config.yml`](bots/stale-pr-reminder/config.yml).

Try it locally without posting:

```sh
GITHUB_TOKEN=$(gh auth token) uv run stale-pr-reminder --dry-run
```

The workflow can also be started manually from the Actions tab, with a dry-run checkbox. The report
is always written to the job summary.

### label-sync

Keeps the GitHub labels of the Thunderbird mobile repos in line with [`labels/`](labels). It manages
only the labels the config defines: other labels are left alone and reported, so they can be adopted
or pruned.

- **`labels/shared.yml`** holds label groups both teams use (`base`, `triage`, `areas`, ...).
- **One file per team** (`labels/android.yml`, `labels/ios.yml`) lists the team's repos and the
  groups each repo uses, plus the team's own groups. Each repo belongs to exactly one team.
- **`renames`** turn an old label into a managed one. Renaming keeps the label on existing issues
  and PRs, unlike deleting and creating.
- **`to-issue-type`** (teams with `issue-types: true`, like Android) sets the issue type on every
  issue with the label, then deletes the label.
- **`retired`** labels are deleted, from all of the team's repos or only from the listed ones.
- **`unmanaged-exceptions`** are left alone and not reported.

Run it from anywhere in the checkout, or link `bin/label-sync` onto your `PATH`. It uses your `gh`
login when `GITHUB_TOKEN` isn't set, and the Kotlin Toolchain rebuilds it when the code changed.

```sh
bin/label-sync check                  # validate the config, offline
bin/label-sync plan                   # what would change in each repo; read-only
bin/label-sync plan --team iOS        # or --repo thunderbird/thunderbird-ios
bin/label-sync unmanaged              # unmanaged labels, with YAML to adopt or prune them
bin/label-sync apply --repo thunderbird/thunderbird-mobile-automation   # make the changes
```

`plan` also counts the issues and PRs that carry each label it would delete or move to an issue
type (`--no-usage` skips that), and checks that the issue types exist in the org.

`apply` shows the plan and asks before changing anything (`--yes` skips the question). It needs
`--repo`, `--team` or `--all`, and write access to the repos. Renames, updates and creates come
first, then issue-type moves and deletes. An issue-type move keeps the label when issues have
another type or PRs carry it, and says why. Conflicts are skipped, and a failed call doesn't stop
the other changes.

**To change a label,** edit the config and open a PR. The *Label sync* workflow checks the config,
runs the tests and posts the plan to the job summary. It also runs every Monday and fails when a
repo has drifted from the config. The workflow only reads: changes are applied with `apply` from a
maintainer's machine after the PR is merged.

`check` also makes sure the labels stale-pr-reminder depends on (`tb-team`, the `priority:` labels,
`status: blocked`) are managed in every repo it checks.

## Limitations

- Holidays aren't taken into account by stale-pr-reminder. Working days are Mon–Fri in UTC.
- In the label-sync workflow, the job's `GITHUB_TOKEN` may not be able to read the org's issue
  types; the plan then says the issue-type names weren't verified.
- See [docs/setup.md](docs/setup.md#limitations) for the Matrix and GitHub limitations.
