#!/usr/bin/env bash
# Make the one-commit snapshot that is published to GitHub, and — only with --push — send it.
#
# Why this exists as a script rather than a `git push` of the private history: the commit messages in this
# repository quote raw log lines, the owner's handset serial number and paths on the machine it was built on.
# That history is the author's working record and it does not go out. Nor does the rest of his working
# record: the long-form README, the per-version release notes, the plan files and the device captures. The
# public copy is a snapshot of one commit's tree, filtered by the two lists below, with a README written for
# a stranger in place of the one written for himself.
#
#   evidence/  docs/                 captures of the owner's handset and a stale note for an old version —
#                                   serial number, email addresses and screenshots inside them.
#   README.md  RELEASE-*.md  PLAN-*.md
#                                   the author's own prose: this file and one release note per version, each
#                                   naming his handset, his install timestamps and his own words. All of it
#                                   stays on his own forge. Held back by pattern, not by name, because on
#                                   2026-12-01 a note written that evening was not in the hand-written list
#                                   of four and appeared in the published file list.
#   README.public.md → README.md   the one-page version, published under the name a stranger expects.
#
# What always goes: source, tests, build tools, and the licence paperwork — LICENSE and
# THIRD-PARTY-NOTICES.md, which section 6 of the licence requires to ship with every copy. The script refuses
# to build a tree that is missing any required file, and refuses one that still holds an excluded path.
#
# The commit is built from the blob hashes of the commit named on the command line, never from the working
# copy, so an uncommitted edit cannot ride along unannounced. Nothing in this repository is modified or
# moved; the snapshot commit is unreachable from any branch here — it exists to be pushed to the other
# remote and nowhere else.
#
#   bash tools/github-snapshot.sh HEAD                      # what it would publish, and nothing else
#   bash tools/github-snapshot.sh --list HEAD               # the published file list, one per line
#   bash tools/github-snapshot.sh --push HEAD               # build it and push it, first time only
#   bash tools/github-snapshot.sh --push --replace HEAD     # ... or overwrite what is already there
#
# The revision is never defaulted: publishing to a public repository should not be something a bare command
# can do by accident. It is named, printed, and written into the commit message.
#
# Pushing to a public repository is not undoable: a retracted commit stays in forks, caches and clones, and
# stays reachable by its full SHA on GitHub's own site until that site decides to garbage-collect it. So the
# default is to print, the remote is contacted only under --push, and an existing branch is refused unless
# --replace says in words that overwriting it is the intent.
set -uo pipefail

REPO="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../" && pwd)"
REMOTE="${DOSE_GITHUB_REMOTE:-ssh://git@github.com/Dimensionalexpressions/Dose.git}"
BRANCH="refs/heads/main"
ref_tag="${DOSE_RELEASE_TAG:-v0.1.9-alpha}"

# Directories and files that are the author's working record. A trailing slash means the whole directory.
# A pattern is matched against the whole path with a bash `case`, so `RELEASE-*.md` is anchored at the start
# of the path and holds back every version's note without anyone remembering to add the next one: a list of
# names was the previous design, and on 2026-12-01 it published nothing private by luck alone — the note for
# 0.1.9 was not in the list and went out in the `--list` output until it was added.
EXCLUDE_PREFIXES=("evidence/" "docs/")
EXCLUDE_PATTERNS=("RELEASE-*.md" "PLAN-*.md")
EXCLUDE_PATHS=("README.md")
# Published under a different name. The target must itself be excluded, or the two would collide.
PUBLISH_AS_FROM="README.public.md"
PUBLISH_AS_TO="README.md"
# A public copy without one of these is a mistake, not a variant.
REQUIRED_PATHS=("LICENSE" "THIRD-PARTY-NOTICES.md" "README.md" "app/build.gradle.kts")

is_excluded() {
    local p="$1" e
    for e in "${EXCLUDE_PREFIXES[@]}"; do case "$p" in "$e"*) return 0 ;; esac; done
    for e in "${EXCLUDE_PATHS[@]}"; do [ "$p" = "$e" ] && return 0; done
    # Unquoted on purpose: this is the glob match, and it is anchored at the start of the path, so
    # `RELEASE-*.md` cannot catch a file in a subdirectory and cannot be reached by a sneaky `./` prefix.
    for e in "${EXCLUDE_PATTERNS[@]}"; do case "$p" in $e) return 0 ;; esac; done
    return 1
}

exclusion_reason() {
    local p="$1" e
    for e in "${EXCLUDE_PATHS[@]}"; do [ "$p" = "$e" ] && { echo "excluded file $p"; return; }; done
    for e in "${EXCLUDE_PATTERNS[@]}"; do case "$p" in $e) { echo "file $p matching excluded pattern $e"; return; }; esac; done
    echo "excluded directory ${p%%/*}/"
}

mode="print"; replace="no"; rev=""
for arg in "$@"; do
    case "$arg" in
        --list) mode="list" ;;
        --push) mode="push" ;;
        --replace) replace="yes" ;;
        --*) echo "unknown flag: $arg" >&2; exit 2 ;;
        *) rev="$arg" ;;
    esac
done

if [ -z "$rev" ]; then
    echo "name the commit to publish, explicitly: bash tools/github-snapshot.sh --push HEAD" >&2
    exit 2
fi
if ! git -C "$REPO" rev-parse -q --verify "$rev^{commit}" > /dev/null; then
    echo "not a commit in this repository: $rev" >&2
    exit 1
fi
commit_src="$(git -C "$REPO" rev-parse "$rev^{commit}")"

# The substitution is only sane if the name it publishes under is dropped from the source tree.
if ! printf '%s\n' "${EXCLUDE_PATHS[@]}" | grep -qxF "$PUBLISH_AS_TO"; then
    echo "refusing: $PUBLISH_AS_TO is not excluded, so $PUBLISH_AS_FROM would collide with it." >&2
    exit 1
fi
for f in "${EXCLUDE_PATHS[@]}"; do
    if ! git -C "$REPO" cat-file -e "$commit_src:$f" 2>/dev/null; then
        echo "refusing: the exclusion list names $f, which $commit_src does not contain." >&2
        echo "Either the name is misspelled or that file is gone. Fix the list — a typo here would" >&2
        echo "publish the very file it was meant to hold back. Nothing built, nothing pushed." >&2
        exit 1
    fi
done
# A pattern that matches nothing in the tree is as dangerous as a name that is misspelled: it reads like a
# rule and behaves like an absence. So every pattern has to hold back at least one file in this commit.
for pat in "${EXCLUDE_PATTERNS[@]}"; do
    held=0
    while IFS= read -r -d '' line; do
        path="${line#*	}"
        case "$path" in $pat) held=$((held + 1)) ;; esac
    done < <(git -C "$REPO" ls-tree -r -z "$commit_src")
    if [ "$held" -eq 0 ]; then
        echo "refusing: the exclusion pattern $pat holds back nothing in $commit_src." >&2
        echo "A rule that matches no file is how a private note gets published by omission. Nothing built," >&2
        echo "nothing pushed." >&2
        exit 1
    fi
    echo "pattern $pat holds back $held file(s) in this commit" >&2
done
if ! git -C "$REPO" cat-file -e "$commit_src:$PUBLISH_AS_FROM" 2>/dev/null; then
    echo "refusing: $commit_src has no $PUBLISH_AS_FROM to publish as $PUBLISH_AS_TO." >&2
    echo "Nothing built, nothing pushed." >&2
    exit 1
fi

# Build a private index from that tree. The index is a temporary file that does not exist yet — an empty
# file is not a valid git index, so `mktemp -u` reserves the name without creating it — and the real index
# and the working copy are never touched.
tmp_index="$(mktemp -u "${TMPDIR:-/tmp}/dose-snapshot-index.XXXXXX")"
trap 'rm -f "$tmp_index"' EXIT
export GIT_INDEX_FILE="$tmp_index"

n=0
skipped=0
failed=0
total=0
while IFS= read -r -d '' line; do
    meta="${line%%	*}"
    path="${line#*	}"
    total=$((total + 1))
    out_path="$path"
    if [ "$path" = "$PUBLISH_AS_FROM" ]; then
        out_path="$PUBLISH_AS_TO"
    elif is_excluded "$path"; then
        skipped=$((skipped + 1))
        continue
    fi
    read -r entry_mode entry_type entry_sha <<< "$meta"
    if git -C "$REPO" update-index --add --cacheinfo "$entry_mode,$entry_sha,$out_path"; then
        n=$((n + 1))
    else
        echo "failed to stage: $out_path" >&2
        failed=$((failed + 1))
    fi
done < <(git -C "$REPO" ls-tree -r -z "$commit_src")

if [ "$failed" -ne 0 ]; then
    echo "$failed files failed to stage. Nothing built, nothing pushed." >&2
    exit 1
fi
if [ "$n" -eq 0 ]; then
    echo "$commit_src leaves no files after the exclusions. Nothing built, nothing pushed." >&2
    exit 1
fi

tree="$(git -C "$REPO" write-tree)" || { echo "write-tree failed. Nothing built, nothing pushed." >&2; exit 1; }
tree_files="$(git -C "$REPO" ls-tree -r --name-only "$tree")"

# Self-verification. The exclusion is the whole point of the script, so the script checks its own output
# rather than trusting its own loop.
if [ "$(printf '%s\n' "$tree_files" | wc -l)" -ne "$n" ]; then
    echo "the snapshot tree does not hold the $n files it was built from. Nothing built, nothing pushed." >&2
    exit 1
fi
if [ "$((n + skipped))" -ne "$total" ]; then
    echo "arithmetic does not add up: $n published + $skipped excluded != $total in the source tree." >&2
    echo "Nothing built, nothing pushed." >&2
    exit 1
fi
# A file name must match exactly; a prefix must match the start of a path. Matching either loosely would
# pass a tree holding `docs/../README.md`-style oddities or fail on `docsXYZ/x`. The one name the substitution
# is allowed to publish under is checked separately, below, against the file it came from.
for f in "${EXCLUDE_PATHS[@]}"; do
    [ "$f" = "$PUBLISH_AS_TO" ] && continue
    if printf '%s\n' "$tree_files" | grep -qxF "$f"; then
        echo "the snapshot tree still holds $(exclusion_reason "$f"). Nothing built, nothing pushed." >&2
        exit 1
    fi
done
for d in "${EXCLUDE_PREFIXES[@]}"; do
    if printf '%s\n' "$tree_files" | grep -q "^${d}"; then
        echo "the snapshot tree still holds files under $(exclusion_reason "$d")." >&2
        echo "Nothing built, nothing pushed." >&2
        exit 1
    fi
done
# Same check for the patterns, matched the same way is_excluded matches them, so the loop that filters and
# the check that verifies cannot drift apart.
for pat in "${EXCLUDE_PATTERNS[@]}"; do
    while IFS= read -r p; do
        case "$p" in $pat)
            echo "the snapshot tree still holds $(exclusion_reason "$p"). Nothing built, nothing pushed." >&2
            exit 1
            ;;
        esac
    done <<< "$tree_files"
done
if printf '%s\n' "$tree_files" | grep -qxF "$PUBLISH_AS_FROM"; then
    echo "the snapshot tree holds $PUBLISH_AS_FROM, which is the author's draft, not a published name." >&2
    echo "Nothing built, nothing pushed." >&2
    exit 1
fi
# The published README must be the stranger's page, byte for byte — not the author's notes, and not a mix.
if [ "$(git -C "$REPO" rev-parse "$commit_src:$PUBLISH_AS_FROM")" != "$(git -C "$REPO" rev-parse "$tree:$PUBLISH_AS_TO")" ]; then
    echo "the README in the snapshot tree is not the bytes of $PUBLISH_AS_FROM. Nothing built, nothing pushed." >&2
    exit 1
fi
for f in "${REQUIRED_PATHS[@]}"; do
    if ! printf '%s\n' "$tree_files" | grep -qxF "$f"; then
        echo "the snapshot tree is missing $f, which a public copy must have. Nothing built, nothing pushed." >&2
        exit 1
    fi
done

size="$(git -C "$REPO" ls-tree -r -l "$tree" | awk '{ s += $4 } END { printf "%.1f MB", s / 1048576 }')"

if [ "$mode" = "list" ]; then
    printf '%s\n' "$tree_files"
    echo "# $n files, $size, published from $total files in $commit_src; $skipped excluded" >&2
    exit 0
fi

echo "snapshot tree $tree: $n files, $size"
echo "published from $total files in $commit_src; $skipped excluded as the author's own record:"
for f in "${EXCLUDE_PATHS[@]}"; do echo "    file      $f"; done
for f in "${EXCLUDE_PATTERNS[@]}"; do echo "    pattern   $f"; done
for f in "${EXCLUDE_PREFIXES[@]}"; do echo "    directory $f"; done
echo "published under a different name: $PUBLISH_AS_FROM -> $PUBLISH_AS_TO"
echo "source of the tree: $commit_src ($(git -C "$REPO" describe --tags --always "$commit_src"))"

if [ "$mode" = "print" ]; then
    echo "nothing built, nothing pushed. --push builds the commit and sends it to:"
    echo "  $REMOTE  $BRANCH"
    exit 0
fi

version="$(git -C "$REPO" show "$tree:app/build.gradle.kts" |
    sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' | head -1)"
[ -n "$version" ] || version="version unknown"

# Refuse to overwrite a published branch by accident. The snapshot has no parent, so a second snapshot is
# never a fast-forward, and git would only let it through with force.
remote_ref="$(git -C "$REPO" ls-remote --heads "$REMOTE" "${BRANCH#refs/heads/}" | awk '{ print $1 }')"
if [ -n "$remote_ref" ] && [ "$replace" = "no" ]; then
    echo "$REMOTE already has ${BRANCH##*/} at $remote_ref." >&2
    echo "A snapshot is a fresh commit with no parent, so this push would have to overwrite it — which on a" >&2
    echo "public repository does not undo anything: the old commit stays reachable by its SHA and in anyone's" >&2
    echo "clone. Re-run with --replace if overwriting it is what you mean. Nothing built, nothing pushed." >&2
    exit 1
fi

# Measured, not assumed: is this tree the code the release tag names, or is it something else?
# "The code" means what goes into an APK: app/src/main and app/build.gradle.kts. Comparing all of
# app/ instead made this script cry wolf on 2026-12-01, when the only thing under app/ that had
# changed since the tag was a unit test — the published commit message would have told a stranger
# the snapshot was "not byte-identical to the build that release installed" about a file that is in
# no build. Test-only differences are named as exactly that, below.
tag_commit="$(git -C "$REPO" rev-parse -q --verify "$ref_tag^{commit}" || echo none)"
rev_label="$rev ($(git -C "$REPO" rev-parse --short "$commit_src"))"
shipped_paths=(app/src/main app/build.gradle.kts)
if [ "$tag_commit" = "none" ]; then
    code_line="$(printf '%s\n' \
        "WARNING: the tag $ref_tag was not found in the author's repository when this snapshot was" \
        "made, so nothing here was compared against any release. Treat the version in README.md as" \
        "unverified against a tag until the author says otherwise.")"
    echo "WARNING: $ref_tag not in this repository — the snapshot makes no claim about a tagged build." >&2
else
    app_diff="$(git -C "$REPO" diff --name-only "$ref_tag" "$commit_src" -- app/ 2>/dev/null)"
    shipped_diff="$(git -C "$REPO" diff --name-only "$ref_tag" "$commit_src" -- "${shipped_paths[@]}" 2>/dev/null)"
    if [ "$commit_src" = "$tag_commit" ]; then
        code_line="$(printf '%s\n' \
            "This snapshot is taken from the tag $ref_tag itself, so its code is the tagged release" \
            "by construction.")"
    elif [ -z "$shipped_diff" ] && [ -z "$app_diff" ]; then
        code_line="$(printf '%s\n' \
            "Nothing under app/ differs between this tree and the tag $ref_tag, so the source here is" \
            "the code of that release. Re-check that in the author's repository, which holds both:" \
            "  git diff --stat $ref_tag $commit_src -- app/")"
    elif [ -z "$shipped_diff" ]; then
        shown="$(printf '%s\n' "$app_diff" | head -6 | tr '\n' ' ')"
        extra=$(( $(printf '%s\n' "$app_diff" | wc -l) - 6 ))
        [ "$extra" -gt 0 ] && shown="$shown (and $extra more)"
        code_line="$(printf '%s\n' \
            "Nothing that is compiled into the release build differs from the tag $ref_tag:" \
            "app/src/main and app/build.gradle.kts are identical, so building this source produces" \
            "the same app that release installed. What does differ under app/ is source no APK" \
            "contains — tests, which are published here and run on a JVM:" \
            "  $shown" \
            "Re-check either half in the author's repository, which holds both trees:" \
            "  git diff --stat $ref_tag $commit_src -- ${shipped_paths[*]}" \
            "  git diff --name-only $ref_tag $commit_src -- app/")"
    else
        code_line="$(printf '%s\n' \
            "NOTE: this tree differs from the tag $ref_tag in code that is compiled into the release" \
            "build (app/src/main, app/build.gradle.kts), so it is not the build that release" \
            "installed. Read README.md before installing anything, and see the difference in the" \
            "author's repository:" \
            "  git diff $ref_tag $commit_src -- ${shipped_paths[*]}")"
        echo "NOTE: $rev differs from $ref_tag in shipped code — not the tagged build." >&2
    fi
fi

message="$(cat <<EOF
Dose $version — source snapshot, taken from $rev_label

This repository is a snapshot of one tree in a single commit, not a working history, and it
is the copy written for someone who has never seen the app. The author's own record stays on
his private forge: the commit messages there quote raw log lines and paths on the machine the
app was built on, the evidence/ directory holds captures of his own handset, and the long-form
README, the per-version release notes and the plan files are about one person's phone. None of
those are needed to check what this app claims, because the claims are written out plainly in
README.md — including the list of things that have never been seen working on a real phone,
which is near the top rather than buried. What is here: source, tests, build tools, the
FUAL-1.0 licence, the third-party notices section 6 of it requires, and the one-page README.

$code_line

How this commit was made, and how to print exactly the list of files it holds — run in the
author's repository, since this one has no history:

  bash tools/github-snapshot.sh --list $commit_src

The app is alpha and there is no warranty. Read README.md before installing anything.
EOF
)"

author_name="$(git -C "$REPO" log -1 --format='%an' "$commit_src")"
author_email="$(git -C "$REPO" log -1 --format='%ae' "$commit_src")"
GIT_AUTHOR_NAME="$author_name" GIT_AUTHOR_EMAIL="$author_email" \
GIT_COMMITTER_NAME="$author_name" GIT_COMMITTER_EMAIL="$author_email" \
    snapshot="$(git -C "$REPO" commit-tree "$tree" -m "$message")"

echo "snapshot commit $snapshot (author $author_name <$author_email>)"
if [ -n "$remote_ref" ]; then
    echo "overwriting $remote_ref on $REMOTE because --replace was given; the old commit stays"
    echo "  reachable on the remote by its own SHA even after this."
    push_args=(--force)
else
    push_args=()
fi
echo "pushing to $REMOTE"
if git -C "$REPO" push "${push_args[@]}" "$REMOTE" "$snapshot:$BRANCH"; then
    echo "pushed: $BRANCH now $snapshot at $REMOTE"
else
    rc=$?
    echo "the push FAILED (exit $rc). The commit exists in this repository as $snapshot and is on no remote," >&2
    echo "so nothing was published; check the remote URL and the access rights before trying again." >&2
    exit "$rc"
fi
