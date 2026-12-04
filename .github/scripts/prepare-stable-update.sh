#!/usr/bin/env bash
set -euo pipefail

tag=$1
rebuild=$2
base=$(git rev-parse HEAD)

if [[ ! "$tag" =~ ^[0-9]+(\.[0-9]+)+s?$ ]]; then
    echo "::error::The upstream release tag is not a version number."
    exit 1
fi
echo "tag=$tag" >> "$GITHUB_OUTPUT"

git fetch --no-tags --no-recurse-submodules \
    https://github.com/yuliskov/SmartTube.git "refs/tags/$tag"
upstream=$(git rev-parse 'FETCH_HEAD^{commit}')
echo "upstream=$upstream" >> "$GITHUB_OUTPUT"

if git merge-base --is-ancestor "$upstream" "$base"; then
    echo "Upstream $tag ($upstream) is already included."
    printf 'publish=false\nbuild=%s\ncandidate=%s\n' "$rebuild" "$base" >> "$GITHUB_OUTPUT"
    exit 0
fi

git config user.name 'github-actions[bot]'
git config user.email '41898282+github-actions[bot]@users.noreply.github.com'
if ! git merge --no-ff --no-commit "$upstream"; then
    git rev-parse --verify MERGE_HEAD >/dev/null
fi

# The fork owns its automation and workflow permissions.
git restore --source="$base" --staged --worktree -- .github
conflicts=$(git diff --name-only --diff-filter=U)
if [[ -n "$conflicts" ]]; then
    echo "::error::Upstream $tag conflicts with the fork. Resolve the paths listed below."
    printf '%s\n' "$conflicts"
    exit 1
fi

git -c commit.gpgsign=false commit -m "Merge upstream SmartTube $tag (Stable)"
git bundle create "$RUNNER_TEMP/upstream-candidate.bundle" HEAD "^$base"
printf 'publish=true\nbuild=true\ncandidate=%s\n' "$(git rev-parse HEAD)" >> "$GITHUB_OUTPUT"
