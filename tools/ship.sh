#!/usr/bin/env bash
# Ships a Mímir version from main in one go (owner, 2026-11-29: "don't be afraid to push a release
# when a batch of fixes or developments are done"):
#   tools/ship.sh <version> <notes file>
# The notes file is the release notes in plain words: a "# Mímir <version>" title, then a first
# paragraph that also becomes the CHANGELOG line. Steps: VERSION, docs/release-notes/<version>.md,
# CHANGELOG entry, one commit "Mímir <version>" (ODN-WKS, UTC), the full checks on that exact commit,
# push main, tools/release.sh --publish. Stops at the first failure; nothing is undone by hand.
# Log: ~/.cache/mimir/ship-<version>.log
set -euo pipefail
ver="${1:?version, like 0.14}"; notes="${2:?release notes file}"
R="$(cd "$(dirname "$0")/.." && pwd)"; log="$HOME/.cache/mimir/ship-$ver.log"
say() { echo "$(date +%H:%M:%S) $*" | tee -a "$log"; }
fail() { say "FAILED: $*"; exit 1; }
[[ "$ver" =~ ^[0-9]+\.[0-9]+$ ]] || fail "version must have one dot, like 0.14"
[ -f "$notes" ] || fail "no notes file $notes"
cd "$R"
[ "$(git branch --show-current)" = main ] || fail "not on main"
[ -z "$(git status --porcelain --untracked-files=no)" ] || fail "main has uncommitted changes"
head -1 "$notes" | grep -qx "# Mímir $ver" || fail "notes must start with '# Mímir $ver'"
summary="$(awk 'NR>1 && NF{p=1} p&&!NF{exit} p' "$notes" | tr '\n' ' ' | sed 's/ *$//')"
[ -n "$summary" ] || fail "notes have no first paragraph"
say "start: $ver from $(git rev-parse --short HEAD)"
echo "$ver" > VERSION
cp "$notes" "docs/release-notes/$ver.md"
python3 - "$ver" "$summary" <<'EOF'
import sys
ver, summary = sys.argv[1], sys.argv[2]
p = 'CHANGELOG.md'; s = open(p, encoding='utf-8').read()
i = s.index('\n## ')
s = s[:i] + f'\n## {ver}\n{summary} See `docs/release-notes/{ver}.md`.\n' + s[i:]
open(p, 'w', encoding='utf-8').write(s)
EOF
git add VERSION CHANGELOG.md "docs/release-notes/$ver.md" tools/ship.sh
TZ=UTC git -c user.name=ODN-WKS -c user.email=noreply@odnwks.invalid commit -q -m "Mímir $ver"
say "committed $(git rev-parse --short HEAD)"
"$HOME/.claude/hooks/run-checks.sh" >> "$log" 2>&1 || fail "full checks (see $log)"
say "full checks pass"
git push -q origin main >> "$log" 2>&1 || fail "push (see $log)"
say "pushed main"
tools/release.sh --publish >> "$log" 2>&1 || fail "release.sh --publish (see $log)"
say "done: Mímir $ver is live"
