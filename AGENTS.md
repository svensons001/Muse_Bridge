# AGENTS.md

## Red Lines

- **No provider keys in any upload.** Remove them before every push, every release
  asset and anything else that leaves the machine, and re-check what was already
  published. Tool: `node tools/check-secrets.mjs` (see
  https://github.com/svensons001/ClawCode/blob/main/scripts/check-secrets.mjs);
  masked output, exit code 1 on a hit. Report the numbers.
- Don't share private data with people or services the user didn't ask for.
- Prefer recoverable actions over irreversible ones.
