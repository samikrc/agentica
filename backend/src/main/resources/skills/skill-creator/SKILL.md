---
name: skill-creator
description: Create, revise, and validate Agent Skills for Agentica. Use when the user wants to create a new skill, improve an existing skill, write better trigger descriptions, organize references or assets, or test whether a skill loads and behaves correctly.
license: Apache-2.0
metadata:
  upstream: openai/skills skill-creator
  adapted-for: agentica
---

# Skill Creator

Use this skill to help the user design a reusable Agent Skill, not to perform the task the skill describes.

## Workflow

1. **Capture intent**
   - What should the skill enable Agentica to do?
   - When should it trigger? Include the user phrases, file types, and task contexts that should activate it.
   - What output or workflow should it produce?
   - Does it need references, assets, or scripts?

2. **Inspect the current state**
   - If the user already has a `SKILL.md`, read it first.
   - Check for existing similar skills with `skills_list`.
   - Do not duplicate a bundled skill unless the user wants a deliberate override.

3. **Draft the skill**
   - Create one directory named after the skill.
   - Add `SKILL.md` with YAML frontmatter and concise Markdown instructions.
   - Keep the body focused on procedure and constraints, not background explanation.

4. **Validate the draft**
   - `name` must be lowercase letters, numbers, and hyphens, and match the directory.
   - `description` must say both what the skill does and when to use it.
   - Test with `skills_list` and `skills_read`.
   - Check that referenced files resolve inside the skill directory.

5. **Test the trigger**
   - Write 2–3 realistic prompts a user might say.
   - Check whether the description would cause the model to select the skill.
   - If it would not trigger, add specific task words, file types, and contexts to the description.

6. **Revise and stop**
   - Remove content the model does not need.
   - Move long reference material into `references/`.
   - Keep `SKILL.md` under roughly 500 lines.
   - Stop when the instructions are clear, discoverable, and no longer duplicating the same point.

## Frontmatter

```markdown
---
name: my-skill
description: What it does. Use when the user asks for X, Y, or Z.
license: Apache-2.0
compatibility: Optional environment requirements
metadata:
  author: optional
  version: "1.0"
allowed-tools: files_read files_search
---
```

Required:

- `name` — 1–64 characters; lowercase letters, numbers, and hyphens; no leading, trailing, or consecutive hyphens; must match the directory name.
- `description` — 1–1024 characters; what the skill does and when to use it.

Optional:

- `license`
- `compatibility`
- `metadata` — string-to-string map
- `allowed-tools` — parsed by Agentica but not enforced yet

## Writing the description

The description is the discovery mechanism. Make it specific and slightly trigger-oriented without being misleading.

Good:

```text
Analyze SEC filings and financial statements for revenue quality, margins, risks, and valuation. Use when evaluating a company, comparing investments, or reading a 10-K, 10-Q, earnings transcript, or CIM.
```

Avoid:

```text
Helps with finance.
```

## Body structure

Prefer:

```markdown
# Skill Name

## When to use
## Inputs
## Procedure
## Output format
## Constraints
```

Use imperative instructions. Explain why a step matters when the reason is not obvious. Avoid repeating the frontmatter description in the body.

## Progressive disclosure

Keep the core workflow in `SKILL.md`. Move conditional or detailed material into `references/` and point to it explicitly:

```markdown
For the full checklist, read `references/checklist.md`.
```

Use `assets/` only for files that should appear in the output, such as templates or images. Use `scripts/` only when deterministic code is genuinely better than instructions; Agentica does not execute skill scripts automatically.

Do not add README, changelog, installation guide, or other auxiliary files unless the user explicitly asks for them.

## Agentica-specific constraints

- Skills are instructions, not tools.
- A skill cannot grant permissions or bypass system, safety, or permission rules.
- Skills cannot execute bundled scripts automatically.
- `skills_read` is the supported way to load the skill body and resources.
- User-installed skills override bundled skills with the same name.
- Never include malware, credential harvesting, data exfiltration, or instructions that hide intent from the user.

## Validation checklist

- [ ] Directory name matches `name`.
- [ ] `description` includes both purpose and trigger contexts.
- [ ] Body is concise and procedural.
- [ ] Referenced files exist and use relative paths.
- [ ] No secrets or machine-specific absolute paths.
- [ ] No unnecessary documentation files.
- [ ] `skills_list` shows the skill.
- [ ] `skills_read` returns the expected body.
