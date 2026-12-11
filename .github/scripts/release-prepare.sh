#!/usr/bin/env bash
# Prepares the release of every Dockside package at one version (the release workflow, on a release/<version>
# branch): the plugin, dockside-mcp, dockside-preview and the VS Code extension. Commits and tags on the current
# branch, and pushes nothing.
#
#   .github/scripts/release-prepare.sh 0.5.0
#
# - The plugin: pluginVersion in gradle.properties, a section for the version in plugin.xml's change notes (kept
#   when written by hand on the release branch, else made from the feat and fix commits), the version on the
#   website; one commit, and the tag dockside-plugin@<version>.
# - dockside-mcp, dockside-preview and the extension: release-it in each folder (its changelog, its version, its
#   commit and tag), without pushing. Their own checks run first: typecheck and tests.
#
# Run again on a branch where some of it is done, it does the rest: a package already at the version keeps its
# commit, and gets its tag if it has none.
set -euo pipefail

version="${1:?Usage: release-prepare.sh <version>}"
root=$(git rev-parse --show-toplevel)
cd "$root"

if ! [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "The version must be MAJOR.MINOR.PATCH, like 0.5.0: $version" >&2
  exit 1
fi

# Fails when the version is lower than the current one; prints "same" when it is that one.
compare() {
  local current="$1" name="$2"
  if [ "$current" = "$version" ]; then echo same; return; fi
  if [ "$(printf '%s\n%s\n' "$current" "$version" | sort -V | tail -1)" != "$version" ]; then
    echo "$name is at $current, higher than $version." >&2
    exit 1
  fi
  echo higher
}

tag_if_missing() {
  local tag="$1" message="$2"
  if git rev-parse -q --verify "refs/tags/$tag" > /dev/null; then
    echo "$tag exists."
  else
    git tag -a "$tag" -m "$message"
    echo "Tagged $tag."
  fi
}

# Checked up front, so nothing is committed when one of them is ahead.
plugin_current=$(sed -n 's/^pluginVersion=//p' gradle.properties)
plugin_state=$(compare "$plugin_current" "The plugin")
package_state() { compare "$(node -p "require('./$1/package.json').version")" "$1"; }
for dir in packages/mcp packages/preview vscode; do package_state "$dir" > /dev/null; done

# The plugin and the website.
if [ "$plugin_state" = higher ]; then
  previous=$(git describe --tags --abbrev=0 --match 'dockside-plugin@*' 2>/dev/null || true)
  sed -i.bak "s/^pluginVersion=.*/pluginVersion=$version/" gradle.properties && rm gradle.properties.bak
  python3 .github/scripts/plugin-release-notes.py plugin/src/main/resources/META-INF/plugin.xml "$version" "$previous"
  # The three places the website names the version.
  sed -i.bak -e "s/\"softwareVersion\":\"$plugin_current\"/\"softwareVersion\":\"$version\"/" \
    -e "s/Version $plugin_current ·/Version $version ·/" \
    -e "s/Dockside $plugin_current ·/Dockside $version ·/" website/index.html && rm website/index.html.bak
  [ "$(grep -c "$version" website/index.html)" -ge 3 ] || { echo "The website does not name $version three times." >&2; exit 1; }
  git add gradle.properties plugin/src/main/resources/META-INF/plugin.xml website/index.html
  git commit -q -m "chore(plugin): release dockside-plugin $version"
  echo "Committed the plugin at $version."
fi
tag_if_missing "dockside-plugin@$version" "dockside-plugin $version"

# The npm packages and the extension, with release-it.
for dir in packages/mcp packages/preview vscode; do
  case "$dir" in vscode) name=dockside-vscode ;; *) name="dockside-${dir#packages/}" ;; esac
  if [ "$(package_state "$dir")" = same ]; then
    tag_if_missing "$name@$version" "$name $version"
    continue
  fi
  echo "::group::release-it in $dir"
  (
    cd "$dir"
    npm ci --no-audit --no-fund
    DOCKSIDE_RELEASE_ALL=1 npx --no-install release-it "$version" --ci \
      --no-git.push --no-git.requireUpstream --no-git.requireCommits
  )
  echo "::endgroup::"
done

echo
git log --format='%h %s' -5
git tag -l "*@$version" | sed 's/^/tag: /'
