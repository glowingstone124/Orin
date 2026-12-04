#!/usr/bin/env bash
set -euo pipefail

repository="${ORIN_CONTEXT_GITHUB_FULLNAME:-}"
commit="${ORIN_CONTEXT_GITHUB_AFTER:-}"
ref="${ORIN_CONTEXT_GITHUB_REF:-}"
singbox_proxy_host="10.10.0.3"
singbox_proxy_port="7890"
host_proxy="http://${singbox_proxy_host}:${singbox_proxy_port}"
java_tool_options="${JAVA_TOOL_OPTIONS:-}"
if [[ -n "$java_tool_options" ]]; then
    java_tool_options+=" "
fi
java_tool_options+="-Dhttp.proxyHost=${singbox_proxy_host} -Dhttp.proxyPort=${singbox_proxy_port} -Dhttps.proxyHost=${singbox_proxy_host} -Dhttps.proxyPort=${singbox_proxy_port}"

if [[ "$repository" != "glowingstone124/KasugaLibNext" ]]; then
    echo "Unexpected repository: $repository" >&2
    exit 2
fi

if [[ ! "$commit" =~ ^[0-9a-f]{40}$ ]]; then
    echo "Invalid push commit SHA." >&2
    exit 2
fi

if [[ "$ref" != refs/heads/* && "$ref" != refs/tags/* ]]; then
    echo "Unsupported push ref: $ref" >&2
    exit 2
fi

repo_dir="$(mktemp -d -t kasuga-libnext-ci.XXXXXX)"
trap 'rm -rf -- "$repo_dir"' EXIT

git -C "$repo_dir" init --quiet
git -C "$repo_dir" remote add origin "https://github.com/${repository}.git"
if [[ -n "$host_proxy" ]]; then
    git -C "$repo_dir" config http.proxy "$host_proxy"
fi
fetched=false
for attempt in 1 2 3; do
    if git -C "$repo_dir" fetch --quiet --depth=1 origin "$commit"; then
        fetched=true
        break
    fi
    sleep "$((attempt * 5))"
done
if [[ "$fetched" != "true" ]]; then
    echo "Could not fetch push commit $commit after 3 attempts." >&2
    exit 3
fi
git -C "$repo_dir" checkout --quiet --detach FETCH_HEAD

if [[ "$(git -C "$repo_dir" rev-parse HEAD)" != "$commit" ]]; then
    echo "Fetched commit does not match the push event." >&2
    exit 4
fi

cd "$repo_dir"
echo "Running Docker unit suites: Gradle plugin, geometry, shader, shader-graal."
echo "Using Sing-box proxy ${singbox_proxy_host}:${singbox_proxy_port} for Git and Gradle."
KASUGA_CI_DOCKER_CPUS=8 \
KASUGA_CI_DOCKER_MEMORY=16g \
KASUGA_CI_DOCKER_PROXY= \
KASUGA_CI_DOCKER_SUDO=false \
JAVA_TOOL_OPTIONS="$java_tool_options" \
GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx3g -XX:+UseParallelGC" \
bash scripts/run-gradle-ci-docker.sh \
    :modules:geometry:test \
    :modules:shader:test \
    :modules:shader-graal:test \
    :gradle-plugin:test \
    --no-daemon --console=plain
