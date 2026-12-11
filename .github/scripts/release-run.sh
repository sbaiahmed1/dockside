#!/usr/bin/env bash
# The build and publish steps of the release workflow (release.yml), for one version whose tags are pushed:
#
#   release-run.sh build 0.5.0     the VSIX and the plugin's ZIP, each in its GitHub release
#   release-run.sh publish 0.5.0   npm, the VS Code Marketplace (and Open VSX), the JetBrains Marketplace
#
# Each step starts its workflow (workflow_dispatch) and waits for it; what is already done is skipped, so running
# it again continues a release. Needs GH_TOKEN with actions: write; OPEN_VSX=true also publishes to Open VSX.
set -euo pipefail

step="${1:?Usage: release-run.sh build|publish <version>}"
version="${2:?Usage: release-run.sh build|publish <version>}"
summary="${GITHUB_STEP_SUMMARY:-/dev/stdout}"
note() { echo "$1"; echo "- $1" >> "$summary"; }

# Starts a workflow at a ref and prints the id of its run.
start() {
  local workflow="$1" ref="$2"; shift 2
  local since id=""
  since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  gh workflow run "$workflow" --ref "$ref" "$@" > /dev/null
  for _ in $(seq 1 30); do
    id=$(gh run list --workflow "$workflow" --event workflow_dispatch --branch "$ref" --limit 5 \
      --json databaseId,createdAt -q "[.[] | select(.createdAt >= \"$since\")] | .[0].databaseId // empty")
    [ -n "$id" ] && break
    sleep 10
  done
  [ -n "$id" ] || { echo "No run of $workflow at $ref appeared." >&2; exit 1; }
  echo "$id"
}

# Waits for a run to pass. A run whose jobs were dropped (cancelled, none failed: macOS runners are scarce) is run
# again, up to five times; a failed job fails the release.
wait_for() {
  local id="$1" label="$2" conclusion=""
  [ -n "$id" ] || { note "$label: its workflow did not start."; return 1; }
  for attempt in 1 2 3 4 5 6; do
    while [ "$(gh run view "$id" --json status -q .status)" != completed ]; do sleep 30; done
    conclusion=$(gh run view "$id" --json conclusion -q .conclusion)
    if [ "$conclusion" = success ]; then
      note "$label: passed ($GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$id)."
      return 0
    fi
    if gh run view "$id" --json jobs -q '.jobs[] | select(.conclusion == "failure") | .name' | grep -q .; then
      note "$label: failed ($GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$id)."
      return 1
    fi
    [ "$attempt" = 6 ] && break
    echo "$label: $conclusion with no failed job (a dropped job?); running it again."
    gh run rerun "$id" --failed
    sleep 20
  done
  note "$label: $conclusion after six attempts ($GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$id)."
  return 1
}

has_asset() { gh release view "$1" --json assets -q '.assets[].name' 2>/dev/null | grep -q "$2"; }

case "$step" in
  build)
    runs=()
    if has_asset "dockside-vscode@$version" '\.vsix$'; then
      note "The VSIX of $version is already released."
    else
      runs+=("$(start vscode.yml "dockside-vscode@$version"):VS Code build")
    fi
    if has_asset "dockside-plugin@$version" '\.zip$'; then
      note "The plugin ZIP of $version is already released."
    else
      runs+=("$(start plugin.yml "dockside-plugin@$version"):Plugin build")
    fi
    failed=""
    for run in ${runs[@]+"${runs[@]}"}; do
      wait_for "${run%%:*}" "${run#*:}" || failed=yes
    done
    [ -z "$failed" ]
    ;;

  publish)
    failed=""
    for name in dockside-mcp dockside-preview; do
      if npm view "$name@$version" version > /dev/null 2>&1 && gh release view "$name@$version" > /dev/null 2>&1; then
        note "$name $version is already on npm and released."
      else
        wait_for "$(start github-packages.yml "$name@$version" -f package="$name")" "$name to npm" || failed=yes
      fi
    done

    registries=marketplace
    [ "${OPEN_VSX:-}" = true ] && registries=both
    id=$(node -p "const p = require('./vscode/package.json'); p.publisher + '.' + p.name")
    on_marketplace=$(curl -fsS -X POST https://marketplace.visualstudio.com/_apis/public/gallery/extensionquery \
      -H 'Content-Type: application/json' -H 'Accept: application/json;api-version=7.2-preview.1' \
      -d "{\"filters\":[{\"criteria\":[{\"filterType\":7,\"value\":\"$id\"}]}],\"flags\":1}" \
      | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{const e=JSON.parse(s).results[0].extensions[0];console.log(e&&e.versions.some(v=>v.version===process.argv[1])?"yes":"")})' "$version" || true)
    if [ "$registries" = marketplace ] && [ -n "$on_marketplace" ]; then
      note "$id $version is already on the VS Code Marketplace."
    else
      wait_for "$(start vscode-marketplace.yml main -f release="dockside-vscode@$version" -f registries="$registries")" \
        "VS Code extension to $registries" || failed=yes
    fi

    if curl -fsS "https://plugins.jetbrains.com/api/plugins/36860/updates?size=50" \
        | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>process.exit(JSON.parse(s).some(u=>u.version===process.argv[1])?0:1))' "$version"; then
      note "The plugin $version is already on the JetBrains Marketplace."
    else
      wait_for "$(start marketplace.yml main -f release="dockside-plugin@$version")" "Plugin to the JetBrains Marketplace" || failed=yes
    fi

    # The website names the version: deployed once main is the release.
    git fetch -q origin main
    if [ "$(git rev-parse origin/main)" = "$(git rev-parse HEAD)" ]; then
      wait_for "$(start website.yml main)" "Website" || failed=yes
    else
      note "main is not the release: the website keeps its version until main has the release commits."
    fi
    [ -z "$failed" ]
    ;;

  *)
    echo "Unknown step: $step (build or publish)" >&2
    exit 1
    ;;
esac
