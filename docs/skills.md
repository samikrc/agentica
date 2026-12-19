# Agent Skills

Agentica supports the open [Agent Skills](https://agentskills.io/specification) format. A skill is a directory containing a required `SKILL.md` file:

```text
my-skill/
  SKILL.md          # required: YAML frontmatter + Markdown instructions
  scripts/          # optional: executable resources, never run automatically
  references/       # optional: documentation loaded on demand
  assets/           # optional: templates and other resources
```

## Installation

Skills are discovered from two sources, in precedence order:

1. user-installed skills under `<AppDirs.dataDir>/skills/`;
2. bundled skills packaged in the application JAR.

User-installed skills override bundled skills with the same name.

Override the user location with:

```text
AGENTICA_SKILLS_DIR=/path/to/skills
```

### Bundled skills

Bundled skills live in:

```text
backend/src/main/resources/skills/
```

and are listed in:

```text
backend/src/main/resources/skills/index.txt
```

The index lists one skill directory per line. Maven includes both the index and skill resources in the application JAR, so no extra environment variable or release-directory copy is needed.

Current bundled skills:

- `skill-creator` — create and revise Agentica skills; adapted from the Apache-2.0 OpenAI `skill-creator`.
- `meeting-notes` — turn notes or transcripts into decisions, action items, owners, and deadlines.

### Manual install from GitHub

```bash
git clone --depth 1 https://github.com/owner/repo /tmp/skill-repo
cp -R /tmp/skill-repo/skills/my-skill ~/.local/share/Agentica/skills/
```

On macOS the default is:

```text
~/Library/Application Support/Agentica/skills/
```

On Windows:

```text
%APPDATA%\Agentica\skills\
```

Restart the backend after installing or changing skills so the system-prompt skill index is rebuilt.

## SKILL.md format

```markdown
---
name: financial-analysis
description: Analyze filings and financial statements for revenue quality, margins, risks, and valuation. Use when evaluating a company or investment.
license: Apache-2.0
compatibility: Requires access to the user's workspace
metadata:
  author: example
  version: "1.0"
allowed-tools: files_read files_search
---

# Financial Analysis

Read `references/checklist.md` before analyzing a filing.
```

Required fields:

- `name` — lowercase letters, numbers, and hyphens; must match the directory name.
- `description` — what the skill does and when to use it.

Optional fields:

- `license`
- `compatibility`
- `metadata`
- `allowed-tools` — parsed but not enforced yet

## How Agentica uses skills

Only skill names and descriptions are included in the system prompt. When a task matches a skill, the model calls:

```text
skills_read name="financial-analysis"
```

That loads the full `SKILL.md` body into the current agent context. The model then follows those instructions using normal Agentica tools. The existing plan→act→observe loop remains the only execution loop.

Referenced files can be loaded explicitly:

```text
skills_read name="financial-analysis" path="references/checklist.md"
```

## Tools

### `skills_list`

Lists installed skills and their descriptions.

### `skills_read`

Reads `SKILL.md` by default, or one skill-relative resource:

```text
skills_read name="report-writer" path="assets/template.md"
```

Paths are confined to the skill directory. Absolute paths, `..` escapes, symlink escapes, and oversized files are rejected.

## Trust and security

- Only install skills you trust. Skill bodies are instructions that the model may follow.
- Skills cannot grant permissions or bypass system, safety, or permission rules.
- `scripts/` are inert resources. Agentica does not execute them automatically.
- `allowed-tools` is parsed for compatibility but is not enforced in this version.
- Invalid skills are logged and skipped; they do not prevent backend startup.
- Bundled skills are part of the application and are trusted like the application code.
- Workspace-local skills are not loaded in this version. Installation is user-level or bundled only.
