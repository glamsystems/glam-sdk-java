#!/usr/bin/env bash
# Every commit that moves a generated channel record must carry that generation's
# movement evidence.
#
# Consumer AGENTS.md files state the invariant: "A change to a generated `sources.json`
# hash without a matching change to the movement report means the generation was run
# without retaining its channel-movement evidence." This is that sentence as a gate.
# Movement is an event: the run that first sees it is the only one that reports it, so
# evidence a commit fails to carry is unrecoverable one generation later. In idl-clients
# the gate had fired on six of the thirty commits before it existed, each discovered a
# generation too late; in glam-sdk-java a ten-record redeploy pickup (92318b2) lost its
# report the same way before the gate arrived there.
#
# CANONICAL COPY — this file lives in idl-src-gen, beside the serializer whose output it
# reads. The KEYS set and the anchored one-key-per-line greps below are contracts with
# `IdlChannels.sourcesJson`, which is why the audit lives here: a serializer change and
# the audit change it forces land in one commit, and ReportEvidenceScriptTests fails the
# build that changes one side without the other. Consumers run a byte-identical vendored
# copy at `.github/report-evidence.sh` — the pre-push hook must work in any clone,
# offline, with no idl-src-gen checkout beside it, and a gate fetched at main would
# change behavior fleet-wide with no consumer-side review. Consumer CI diffs the
# vendored copy against this file on every push-audit run and every scheduled monitor
# run, so drift is caught within hours; `consumer/sync.sh` re-vendors it.
#
# Keyed on the movement-implying *lines* of a modified record, never on the file being
# touched. Three facts force that narrowing:
#
#   * `programDataStateSlot` can be restamped fleet-wide with no movement anywhere
#     (idl-src-gen#4: a fatal between the record read and the per-program restore leaves
#     the corpus recordless, and the next run takes the silent first-generation path).
#     A file-level check would fail every one of those records for nothing.
#   * The report carries no timestamp by design, so two consecutive no-movement runs
#     write it byte-identical. A file-level check would demand a diff that must not exist.
#   * A top-level key can *appear* in every record at once when the record format grows
#     a field (glam-sdk-java 1fee3f8: a first `programDataPayloadSha256` in all 24
#     records, not one `-` line among them, and a generation behind every record).
#     Introduction is the schema moving, not the program, so a top-level key implies
#     movement only when the record also *lost* a value for it. A channel `hash` counts
#     on any sign: a channel appearing or disappearing IS movement
#     (IdlChannels.Movement.Kind), and an appearing one arrives as pure `+` lines.
#
# Modified and renamed records count; a renamed record whose content also moved is
# detected under its destination path. An *added* record is a program's first
# generation — no baseline to have moved against — and a deleted one is a program
# leaving the corpus; neither demands evidence.
#
# Usage:  report-evidence.sh <range>                 # e.g. HEAD~30..HEAD, or $before..$after
#         report-evidence.sh <commit>                # that commit alone
#         report-evidence.sh <sha> --not --remotes   # everything not yet published
#         report-evidence.sh --pre-push              # hook mode: git's ref lines on stdin
#
# Range arguments are handed to `git rev-list` as given, so any commit set it names can
# be audited; the single-commit form is the one convenience on top of that. `--pre-push`
# reads the lines git feeds a pre-push hook and audits exactly what each push would
# publish, at the one moment the fix is still free: a pushed commit is an ancestor of a
# remote ref and must not be rewritten, so CI can only report what is already permanent,
# while here `git commit --amend` is a legal answer.
#
# A commit that legitimately moves a record without a generation behind it — a hand-fixed
# hash, a package repointed at another address — says so in trailers the audit trail then
# carries with it, and the excuse is checked, not just required to exist:
#
#   * `Report-Evidence:` — why no report accompanies the movement, in prose.
#   * `Report-Evidence-Path:` — one per moved record, naming its repo-relative path.
#
# The path set must equal, exactly, the set of moved records the audit itself detects
# without their report — a superset would let a list be padded until it covers whatever
# moved, and a subset is an omission, which is the error this exists to catch: the first
# excused commit written in idl-clients summarized four redeploys and silently omitted a
# fifth record's channel-hash move. Prose cannot be validated; the paths can be, so the
# checkable half of the claim lives in them. On failure the audit prints the exact set it detected, so
# complying is a copy-paste rather than a guess. The report counts as evidence only when
# its regular-file blob arrives or changes — a mode-only touch or a deletion is not
# providing it.
#
# A consumer that generates from more than one config — mainnet and devnet, each run
# writing only its own records and its own report — assigns records to reports in
# `.github/report-evidence.reports`, beside this script but its own, never vendored:
# one `<record pattern> <report path>` per line, `#` comments and blank lines ignored,
# the first pattern matching a record deciding its report, and an unmatched record
# going to REPORT. A record is covered only by the report it is assigned to, never by
# whichever report changed: the devnet run never saw a mainnet program, so its report
# cannot be that program's evidence. A commit passes when every moved record is covered
# or the trailers declare exactly the moved records that are not. Each commit is judged
# by the mapping in its own tree, because that mapping says which config generated its
# records: a devnet program promoted to mainnet leaves the mapping, and the commits from
# before it must keep the verdict they had. Every line must parse and be the first match
# of at least one record: a line that decides nothing (a typo, a leading `./`, a broader
# line above it) sends the records it was written for to REPORT without a word, so it is
# refused rather than read. Both are held at a tip — the checkout in range mode, each
# pushed tip in hook mode — and, against its own records, at each audited commit that
# moves one: held at the tip alone, a typo would hide that commit's missing report as soon
# as a later commit corrected it. The audit fails, naming the commit and line. Only a tip
# must also hold every mapped report tracked.
#
# This is a mistake-catcher, not a security boundary. Anyone who can push can edit this
# script in the same push, so a deliberate adversary is out of scope by construction.
# Shapes deliberately left out rather than detected, because closing them was tried and
# cost a small semantic-diff system that changed no verdict across a full replay of
# idl-clients history: movement laundered through a delete and a re-add (same commit or later —
# the re-add is indistinguishable from a first generation), a record rewritten compact
# (the generator always pretty-prints; the anchored grep assumes it), and merge commits
# (--no-merges; the consumer repositories have no human merges and release-please's
# never touch a record). A generator older than idl-src-gen's fix for #5 rendered a
# second consecutive member-less movement (an unmodeled IDL section moved, versions
# unchanged) byte-identical to the first, so the blob could not change and that record
# commit needed the trailers; a moved entry now names the hash pair it moved between,
# so consecutive reports differ and the shape no longer arises.
set -uo pipefail

# Pathspecs below are repo-relative; run from anywhere inside the repository.
cd "$(git rev-parse --show-toplevel)" || exit 2

# Sets GAP_OF to the standing-gap dashboard beside report $1, by ChangeReport's naming.
# Discriminated on the basename: a dot in a directory component is not an extension.
gap_of() {
  case "${1##*/}" in
    *.*) GAP_OF="${1%.*}-gap.${1##*.}" ;;
    *) GAP_OF="${1}-gap" ;;
  esac
}

# The movement report. Named explicitly rather than globbed: the standing-gap dashboard
# beside it — the report's name with "-gap" before the extension, per ChangeReport — is
# NOT evidence of anything, because it re-renders whether or not this run saw movement.
# The overrides exist for a consumer whose layout diverges; neither current consumer
# sets them, and a RECORDS value must read identically as a git pathspec and as a shell
# case pattern (the default does).
REPORT="${REPORT_EVIDENCE_REPORT:-idl-change-report.txt}"
RECORDS="${REPORT_EVIDENCE_RECORDS:-*/gen/sources.json}"
gap_of "$REPORT"
GAP="$GAP_OF"
# Deliberately not overridable: which keys imply movement is the serializer's fact, not
# a consumer's choice, and a consumer that could narrow the set could silently stop
# auditing. `programDataState` is a member because a pure state transition —
# upgradeable to closed, say — rewrites only the state and its slot, and IS movement
# (the generator alerts it and writes a movement entry, so the invariant applies). The
# state's *slot* stays excluded: idl-src-gen#4's baseline-blind restamps moved it
# fleet-wide while leaving every state value untouched, so the value is the honest
# signal and the slot is the noisy one. `program` is a member because it is the one
# field that catches a package repointed at another address — the serializer writes it
# for exactly that reason — and under the introduction rule below only an address
# *change* counts, never the key's first appearance. ReportEvidenceScriptTests holds
# this line to IdlChannels.sourcesJson.
KEYS='"(hash|lastDeploySlot|program|programDataState|programDataPayloadSha256)"'

# Every git invocation that prints diff or file-name output runs through this: color
# codes prefix each line and blind the anchored ^[+-] grep — a clone with
# color.ui=always would pass every movement silently — and quotePath escaping would
# make a non-ASCII record path match no pathspec.
GIT=(git -c color.ui=false -c core.quotePath=false)

MAP=.github/report-evidence.reports
MAP_PRESENT=''
# The commit whose mapping is loaded, empty for the working tree's, and the blob it was
# parsed from ('none' for a tree without one), so an unchanged blob is not parsed again.
MAP_COMMIT=''
MAP_BLOB=''
# Set once a commit fails under a mapping, which is what the hook's closing advice follows.
FAIL_MAPPED=''
MAP_COUNT=0
MAP_PATTERN=()
MAP_REPORT=()
MAP_LINE_NUMBER=()
MAP_LINE=()
MAP_MATCHES=()
MAP_DECIDES=()

# Refuses mapping line $1, whose text is $3, for problem $2, ending with hint $4.
map_refusal() {
  echo "report-evidence: ${MAP_COMMIT:+$(git rev-parse --short "$MAP_COMMIT"):}$MAP line $1: $2:" >&2
  echo "                 $3" >&2
  echo "                 $4" >&2
}

# Loads the mapping text $1, read from commit $2 or, when $2 is empty, the working tree.
# A malformed line exits 2 on the spot: a skipped one silently sends its records to the
# default report.
map_parse() {
  local line number=0 pattern report extra problem stem
  MAP_PRESENT=1
  MAP_COMMIT="$2"
  MAP_COUNT=0
  while IFS= read -r line || [ -n "$line" ]; do
    number=$((number + 1))
    problem=''
    # `read` splits without pathname expansion; the pattern holds `*` and the cwd is the
    # repository root, so any unquoted word-splitting would expand it to real paths.
    read -r pattern report extra <<< "$line"
    case "$pattern" in ''|\#*) continue ;; esac
    if [ -z "$report" ]; then
      problem='a record pattern with no report path'
    elif [ -n "$extra" ]; then
      problem='more than two fields'
    else
      stem="${report##*/}"
      case "$stem" in *.*) stem="${stem%.*}" ;; esac
      case "$stem" in
        *-gap) problem='a gap dashboard as the report, which is never evidence' ;;
      esac
      # Such a path can name a directory, which `git ls-tree` then lists by its files, and any
      # of them would read as the report.
      case "/$report/" in
        *//* | */./* | */../*) problem='a report path with an empty, . or .. part' ;;
      esac
      # A record mapped to itself would be its own evidence.
      case "$report" in
        $RECORDS) problem='a channel record as the report' ;;
      esac
    fi
    if [ -n "$problem" ]; then
      map_refusal "$number" "$problem" "$line" "expected '<record pattern> <report path>'."
      exit 2
    fi
    MAP_PATTERN[MAP_COUNT]="$pattern"
    MAP_REPORT[MAP_COUNT]="$report"
    MAP_LINE_NUMBER[MAP_COUNT]="$number"
    MAP_LINE[MAP_COUNT]="$line"
    MAP_MATCHES[MAP_COUNT]=''
    MAP_DECIDES[MAP_COUNT]=''
    MAP_COUNT=$((MAP_COUNT + 1))
  done <<< "$1"
}

# Loads commit $1's own mapping, or none when its tree has none; exits 2 when it cannot.
map_at() {
  local entry mode type blob rest text
  MAP_COMMIT="$1"
  entry=$(git ls-tree "$1" -- "$MAP") || exit 2
  read -r mode type blob rest <<< "$entry"
  [ "${blob:-none}" != "$MAP_BLOB" ] || return 0
  MAP_BLOB="${blob:-none}"
  MAP_PRESENT=''
  MAP_COUNT=0
  [ -n "$blob" ] || return 0
  case "$mode" in 100*) ;; *)
    echo "report-evidence: $(git rev-parse --short "$1"):$MAP is not a regular file." >&2
    exit 2 ;;
  esac
  text=$(git cat-file blob "$blob") || exit 2
  map_parse "$text" "$1"
}

# Sets ASSIGNED to the report record $1 is evidenced by. The patterns are matched as
# case patterns, the reading RECORDS already has here; a mapping only splits the records
# RECORDS selects, so it is never needed as a pathspec.
assign() {
  local i=0
  ASSIGNED="$REPORT"
  while [ "$i" -lt "$MAP_COUNT" ]; do
    case "$1" in ${MAP_PATTERN[i]}) ASSIGNED="${MAP_REPORT[i]}"; return 0 ;; esac
    i=$((i + 1))
  done
  return 0
}

# Sets REQUIRED to every report the tracked records listed in $1 are assigned to, one per
# line, and refuses (returns 2) the first mapping line that decides none of them — is the
# first match of no record. Such a line is a mistake whatever its cause (a typo, a
# leading `./`, the wrong case, an unescaped bracket, a line shadowed by a broader one
# above it), and the records it was meant for would fall silently to REPORT, which is
# exactly the evidence the mapping exists to keep apart.
map_required() {
  local path i first
  REQUIRED=''
  i=0
  while [ "$i" -lt "$MAP_COUNT" ]; do
    MAP_MATCHES[i]=''
    MAP_DECIDES[i]=''
    i=$((i + 1))
  done
  while IFS= read -r path; do
    case "$path" in $RECORDS) ;; *) continue ;; esac
    ASSIGNED="$REPORT"
    first=''
    i=0
    while [ "$i" -lt "$MAP_COUNT" ]; do
      case "$path" in
        ${MAP_PATTERN[i]})
          MAP_MATCHES[i]=1
          if [ -z "$first" ]; then
            first=1
            MAP_DECIDES[i]=1
            ASSIGNED="${MAP_REPORT[i]}"
          fi
          ;;
      esac
      i=$((i + 1))
    done
    case $'\n'"$REQUIRED" in
      *$'\n'"$ASSIGNED"$'\n'*) ;;
      *) REQUIRED="${REQUIRED}${ASSIGNED}"$'\n' ;;
    esac
  done <<< "$1"
  i=0
  while [ "$i" -lt "$MAP_COUNT" ]; do
    if [ -z "${MAP_DECIDES[i]}" ]; then
      if [ -n "${MAP_MATCHES[i]}" ]; then
        map_refusal "${MAP_LINE_NUMBER[i]}" \
          'a line that decides no record: every tracked record it matches is decided by an earlier line' \
          "${MAP_LINE[i]}" \
          'each line must be the first match of a tracked record; reorder or remove it.'
      else
        map_refusal "${MAP_LINE_NUMBER[i]}" \
          'a line that decides no record: its pattern matches no tracked record' \
          "${MAP_LINE[i]}" \
          'a pattern is a case-sensitive shell pattern over repo-relative paths (no ./, [ ] escaped); add a line with or after its first record.'
      fi
      return 2
    fi
    i=$((i + 1))
  done
  return 0
}

# Evidence is the report's *content* arriving or changing in commit $1 — a status letter
# is not enough, since a mode-only change is status M with an untouched blob, and a
# deleted report is the opposite of evidence. The object must be a regular file: a
# symlink or tree at the report path is not a report. A report is looked up as a path,
# here and in both tracking guards: as a pathspec, `:` is the whole tree.
is_evidence() {
  local now before
  now=$(git --literal-pathspecs ls-tree "$1" -- "$2" | awk '$1 ~ /^100/ {print $3}')
  before=$(git --literal-pathspecs ls-tree "$1^" -- "$2" | awk '$1 ~ /^100/ {print $3}')
  [ -n "$now" ] && [ "$now" != "$before" ]
}

# Audits every commit `git rev-list --no-merges <args>` names. Prints one line per
# verdict and a per-call summary; returns 1 when a commit lacks evidence, 2 when the
# arguments name nothing resolvable — an unresolvable range must fail loudly, never
# read as an empty one that passed.
audit() {
  local commits
  commits=$(git rev-list --no-merges "$@") || {
    echo "report-evidence: git rev-list could not resolve: $*" >&2
    return 2
  }

  local violations=0 checked=0
  local commit name_status status p1 p2 record hunks lines moved moving moved_paths sample
  local detected excuse declared record_count missing extra
  local evidenced unevidenced wanted covered_paths expected evidenced_extra tracked
  while read -r commit; do
    [ -n "$commit" ] || continue
    checked=$((checked + 1))

    # Movement is detected per record, not per commit, because the path set is part of
    # the contract: a record restamped only at `programDataStateSlot` is modified but
    # did not move, and must be neither counted nor demanded in the trailers. Statuses
    # M and R both count — a rename that also moved content is the "package repointed"
    # case itself — and an R record is keyed to its destination. -M pins rename
    # detection on rather than inheriting it.
    #
    # Materialized before the loop, not process-substituted into it: a substitution's
    # exit status is discarded, so a git that could not enumerate the commit's records
    # (a missing blob in a partial clone) would certify zero movement instead of
    # failing the audit.
    name_status=$("${GIT[@]}" show --format='' --name-status -M "$commit" -- "$RECORDS") || {
      echo "report-evidence: git show --name-status failed for $commit" >&2
      return 2
    }
    moving=0
    moved_paths=''
    sample=''
    evidenced=''
    unevidenced=''
    wanted=''
    covered_paths=''
    expected=''
    while IFS=$'\t' read -r status p1 p2; do
      [ -n "$status" ] || continue
      case "$status" in
        M*) record="$p1" ;;
        R*) record="$p2" ;;
        *) continue ;;
      esac
      case "$record" in $RECORDS) ;; *) continue ;; esac
      # --text --no-textconv: a .gitattributes rule (`*.json -diff`, a textconv driver)
      # collapses the diff to "Binary files differ", which greps as no movement — one
      # committed attributes line would blind every consumer silently. The records are
      # text by construction, so forcing a textual diff is always the honest reading.
      hunks=$("${GIT[@]}" show --format='' --unified=0 -M --text --no-textconv "$commit" -- "$p1" ${p2:+"$p2"}) || {
        echo "report-evidence: git show failed for $commit -- $record" >&2
        return 2
      }
      lines=$(printf '%s\n' "$hunks" | grep -E "^[+-][[:space:]]*${KEYS}") || true
      [ -n "$lines" ] || continue
      # The introduction rule from the header: a channel `hash` line counts on any
      # sign; any other key's lines count only when this record also has a `-` line
      # for that same key. Scoped per record, so one record's loss never vouches for
      # another record's introduction.
      moved=$(printf '%s\n' "$lines" | awk '
        {
          all[NR] = $0
          match($0, /"[^"]+"/)
          key = substr($0, RSTART + 1, RLENGTH - 2)
          keyof[NR] = key
          if (key == "hash") keep[NR] = 1
          else if ($0 ~ /^-/) lost[key] = 1
        }
        END { for (i = 1; i <= NR; i++) if (keep[i] || lost[keyof[i]]) print all[i] }
      ')
      [ -n "$moved" ] || continue
      # Only a record its own report does not cover is counted, sampled and demanded in
      # the trailers, so an excuse names precisely what lacks evidence.
      if [ "$MAP_COMMIT" != "$commit" ]; then
        map_at "$commit"
        if [ -n "$MAP_PRESENT" ]; then
          tracked=$("${GIT[@]}" ls-tree -r --name-only "$commit") || exit 2
          map_required "$tracked" || exit 2
        fi
      fi
      assign "$record"
      case $'\n'"$evidenced" in
        *$'\n'"$ASSIGNED"$'\n'*)
          covered_paths="${covered_paths}${record}"$'\n'
          continue
          ;;
      esac
      case $'\n'"$unevidenced" in
        *$'\n'"$ASSIGNED"$'\n'*) ;;
        *)
          if is_evidence "$commit" "$ASSIGNED"; then
            evidenced="${evidenced}${ASSIGNED}"$'\n'
            covered_paths="${covered_paths}${record}"$'\n'
            continue
          fi
          unevidenced="${unevidenced}${ASSIGNED}"$'\n'
          wanted="${wanted:+${wanted}, }${ASSIGNED}"
          ;;
      esac
      moving=$((moving + $(printf '%s\n' "$moved" | grep -c .)))
      moved_paths="${moved_paths}${record}"$'\n'
      sample="${sample}${moved}"$'\n'
      expected="${expected}${record} -> ${ASSIGNED}"$'\n'
    done <<< "$name_status"
    [ "$moving" -gt 0 ] || continue

    detected=$(printf '%s' "$moved_paths" | sort -u)
    excuse=$(git show -s --format='%(trailers:key=Report-Evidence,valueonly,unfold)' "$commit" | tr -d '\n')
    # sort -u: the contract is a set, so a duplicated trailer is harmless rather than a
    # phantom "declared but did not move".
    declared=$(git show -s --format='%(trailers:key=Report-Evidence-Path,valueonly,unfold)' "$commit" \
      | grep . | sort -u) || true

    if printf '%s' "$excuse" | grep -q '[^[:space:]]' && [ "$declared" = "$detected" ]; then
      echo "note  $(git show -s --format='%h %s' "$commit")"
      echo "      record moved with no report; excused by Report-Evidence: ${excuse}"
      printf '%s\n' "$detected" | sed 's/^/        /'
      continue
    fi

    violations=$((violations + 1))
    record_count=$(printf '%s' "$detected" | grep -c .)
    echo "FAIL  $(git show -s --format='%h %s' "$commit")"
    echo "      $moving movement-implying line(s) in $record_count record(s), and no change to $wanted"
    # The sample is the detection pass's own saved lines, so an exempt record (a first
    # generation, a restamp, one its report covers) can never occupy it while being absent
    # from the demanded set.
    printf '%s' "$sample" | grep . | sed 's/^/        /' | head -4
    if [ -n "$MAP_PRESENT" ]; then
      FAIL_MAPPED=1
      echo "      the movement report each of them is assigned by $MAP:"
      printf '%s' "$expected" | grep . | sort -u | sed 's/^/        /'
    fi
    if ! printf '%s' "$excuse" | grep -q '[^[:space:]]'; then
      echo "      no Report-Evidence trailer. A record moved by hand needs one, plus exactly"
      echo "      these Report-Evidence-Path trailers — the records the audit detected:"
      printf '%s\n' "$detected" | grep . | sed 's/^/        Report-Evidence-Path: /'
    else
      echo "      Report-Evidence is present, but its Report-Evidence-Path set does not match"
      echo "      the records that moved. The audit detected:"
      printf '%s\n' "$detected" | grep . | sed 's/^/        Report-Evidence-Path: /'
      missing=$(comm -23 <(printf '%s\n' "$detected" | grep .) <(printf '%s\n' "$declared" | grep .))
      extra=$(comm -13 <(printf '%s\n' "$detected" | grep .) <(printf '%s\n' "$declared" | grep .))
      [ -n "$missing" ] && { echo "      missing from the trailers:"; printf '%s\n' "$missing" | sed 's/^/        /'; }
      if [ -n "$extra" ] && [ -n "$covered_paths" ]; then
        evidenced_extra=$(comm -12 <(printf '%s\n' "$extra") <(printf '%s' "$covered_paths" | sort -u))
        extra=$(comm -23 <(printf '%s\n' "$extra") <(printf '%s' "$covered_paths" | sort -u))
        [ -n "$evidenced_extra" ] && { echo "      declared, but its own report carries its evidence:"; printf '%s\n' "$evidenced_extra" | sed 's/^/        /'; }
      fi
      [ -n "$extra" ] && { echo "      declared but did not move:"; printf '%s\n' "$extra" | sed 's/^/        /'; }
    fi
  done <<< "$commits"

  echo
  echo "checked $checked commit(s); $violations without movement evidence"
  [ "$violations" -eq 0 ]
}

# Hook mode's misadoption guard: the pushed tip's tree, never this checkout's index — a
# push can carry refs the checkout has never had (`git push origin otherbranch:main`),
# and the index says nothing about them. A tip with no records is not a consumer state
# and audits trivially (a docs branch is fine to push); a tip carrying records without
# a tracked report is the swallowed-report trap on a branch, and pushing it publishes
# commits whose evidence can never be committed. Returns 2 for that, and 3 when a line
# of the tip's own mapping decides none of the tip's records.
tip_guard() {
  local tip="$1"
  map_at "$tip"
  # Enumerated and matched with the same case pattern the audit loop uses, because
  # `git ls-tree` does not wildmatch its pathspecs the way `git show` does — handing
  # it the glob directly matches nothing and would wave every tip through.
  local path records='' required report
  while IFS= read -r path; do
    case "$path" in $RECORDS) records="${records}${path}"$'\n' ;; esac
  done < <("${GIT[@]}" ls-tree -r --name-only "$tip")
  if [ -z "$records" ]; then
    return 0
  fi
  # The tip's records are the tracked ones here, as they are for the report guard below.
  required="$REPORT"$'\n'
  if [ -n "$MAP_PRESENT" ]; then
    map_required "$records" || return 3
    required="$REQUIRED"
  fi
  while IFS= read -r report; do
    [ -n "$report" ] || continue
    if [ -z "$(git --literal-pathspecs ls-tree "$tip" -- "$report" | awk '$1 ~ /^100/ {print $3}')" ]; then
      gap_of "$report"
      echo "report-evidence: pushed tip $tip carries channel records but no tracked $report," >&2
      echo "                 so no commit on it can carry movement evidence. Re-include" >&2
      echo "                 $report and $GAP_OF on that branch before pushing it." >&2
      return 2
    fi
  done <<< "$required"
  return 0
}

if [ "$#" -eq 0 ]; then
  echo "usage: $0 <range|commit|rev-list arguments...> | --pre-push" >&2
  exit 2
fi

if [ "$1" = "--pre-push" ]; then
  # Hook mode: the lines git feeds a pre-push hook, one per ref being pushed. An audit
  # failure and an infrastructure failure both refuse the push — a gate that waves a
  # push through because it could not look is the failure this script exists to catch,
  # one level up — but they refuse with different words. A range that would not resolve
  # is usually the remote holding commits this clone has not fetched (git itself is one
  # step from saying "fetch first"), and telling that operator to amend a report in
  # would be advice for a violation nobody committed.
  status=0
  infra=0
  badcfg=0
  deadmap=0
  audited=0
  while read -r _local_ref local_sha _remote_ref remote_sha; do
    # A deletion pushes no commits.
    if [[ "$local_sha" =~ ^0+$ ]]; then
      continue
    fi
    audited=1
    tip_guard "$local_sha"
    case "$?" in
      0) ;;
      3) deadmap=1; continue ;;
      *) badcfg=1; continue ;;
    esac
    if [[ "$remote_sha" =~ ^0+$ ]]; then
      # The remote has no such branch yet, so there is no far end to subtract.
      # Everything this push would publish is everything not already on some remote.
      audit "$local_sha" --not --remotes
    else
      audit "$remote_sha..$local_sha"
    fi
    case "$?" in
      0) ;;
      1) status=1 ;;
      *) infra=1 ;;
    esac
  done

  if [ -n "$FAIL_MAPPED" ]; then
    cat >&2 <<MSG

pre-push: refusing to push — a commit above moves a generated channel record with no
change to the movement report that $MAP assigns it (each
FAIL above names it), so the generation's movement evidence is not in the commit.
Movement is an event: the next run reports nothing, and then what this one saw cannot
be recovered from anything.

  * the report is probably still in your working tree — \`git add\` it and the gap
    dashboard beside it, and \`git commit --amend\`
  * a record moved with no generation behind it (a hand-fixed hash, a package repointed
    at another address) says so on that commit: a \`Report-Evidence:\` trailer carrying
    the why, plus one \`Report-Evidence-Path:\` trailer per record its report does not
    cover — the audit output above prints the exact set it expects, ready to paste
  * \`git push --no-verify\` overrides this, and CI will still say so

MSG
  elif [ "$status" -ne 0 ]; then
    cat >&2 <<MSG

pre-push: refusing to push — a commit above moves a generated channel record with no
change to $REPORT beside it, so the generation's movement evidence is not
in the commit. Movement is an event: the next run reports nothing, and then what this
one saw cannot be recovered from anything.

  * the report is probably still in your working tree — \`git add $REPORT
    $GAP\` and \`git commit --amend\`
  * a record moved with no generation behind it (a hand-fixed hash, a package repointed
    at another address) says so on that commit: a \`Report-Evidence:\` trailer carrying
    the why, plus one \`Report-Evidence-Path:\` trailer per moved record — the audit
    output above prints the exact set it expects, ready to paste
  * \`git push --no-verify\` overrides this, and CI will still say so

MSG
  fi
  if [ "$infra" -ne 0 ]; then
    echo >&2
    echo "pre-push: could not audit this push — a range above did not resolve. Usually the" >&2
    echo "          remote has commits this clone has not fetched; fetch/rebase and retry." >&2
    echo "          Refusing rather than passing unaudited; --no-verify overrides." >&2
    echo >&2
  fi
  if [ "$badcfg" -ne 0 ]; then
    echo >&2
    echo "pre-push: refusing to push — a pushed tip above carries channel records without a" >&2
    echo "          tracked movement report (details above). --no-verify overrides." >&2
    echo >&2
  fi
  if [ "$deadmap" -ne 0 ]; then
    echo >&2
    echo "pre-push: refusing to push — $MAP has a line that decides none of a" >&2
    echo "          pushed tip's records (details above). --no-verify overrides." >&2
    echo >&2
  fi
  [ "$audited" -eq 1 ] || exit 0
  if [ "$status" -eq 0 ] && { [ "$infra" -ne 0 ] || [ "$badcfg" -ne 0 ] || [ "$deadmap" -ne 0 ]; }; then
    exit 2
  fi
  exit "$status"
fi

# Range mode's misadoption guard is the current checkout's index — CI checks out the
# very ref it audits, and a local range audit runs where the corpus lives — so a hard
# error here, never a quiet pass. A repository with no tracked records has nothing for
# this audit to protect, and an untracked report cannot carry evidence into any
# commit: glam-sdk-java's whitelist .gitignore swallowed both report files at its
# 2026-08-20 record commit (the three earlier record commits predate the generator
# writing a report by default and carried none to lose), and the movement that cost is
# what this guard names. Hook mode guards each pushed tip's tree instead (tip_guard
# above), because a push can carry refs this checkout does not have.
if [ -z "$(git ls-files -- "$RECORDS" | head -n 1)" ]; then
  echo "report-evidence: no tracked records match '$RECORDS'." >&2
  echo "                 Wrong repository, or REPORT_EVIDENCE_RECORDS does not fit its layout." >&2
  exit 2
fi
# Every report some tracked record is assigned to, since a whitelist .gitignore can
# swallow a second config's report exactly as it swallowed the first.
required="$REPORT"
if [ -e "$MAP" ] || [ -L "$MAP" ]; then
  if [ ! -f "$MAP" ] || [ ! -r "$MAP" ]; then
    echo "report-evidence: $MAP is not a readable regular file." >&2
    exit 2
  fi
  map_parse "$(< "$MAP")" ''
  if ! git ls-files --error-unmatch -- "$MAP" >/dev/null 2>&1; then
    echo "report-evidence: $MAP is not tracked, so CI and every other clone audit" >&2
    echo "                 without it. A whitelist .gitignore swallows it silently; re-include it," >&2
    echo "                 commit it, and re-run." >&2
    exit 2
  fi
  tracked=$("${GIT[@]}" ls-files -- "$RECORDS") || exit 2
  map_required "$tracked" || exit 2
  required="$REQUIRED"
fi
while IFS= read -r report; do
  [ -n "$report" ] || continue
  if ! git --literal-pathspecs ls-files --error-unmatch -- "$report" >/dev/null 2>&1; then
    gap_of "$report"
    echo "report-evidence: $report is not tracked, so no commit can carry movement evidence." >&2
    echo "                 A whitelist .gitignore swallows it silently; re-include $report and" >&2
    echo "                 $GAP_OF, commit both, and re-run." >&2
    exit 2
  fi
done <<< "$required"

# One bare commit means that commit alone. Without this it would read as "everything
# reachable from it", which on a mature branch audits the entire history every time.
if [ "$#" -eq 1 ]; then
  case "$1" in
    *..*|-*) ;;
    *) set -- "$1^!" ;;
  esac
fi

audit "$@"
