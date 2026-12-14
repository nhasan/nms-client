#!/bin/bash
#
# Builds the backend's Docker images from their repositories, and with --push
# publishes them to Docker Hub. Needs only git and Docker: nms-client is built
# with Gradle in a container, and the D-ATIS client's Dockerfile builds itself
# with Maven.
#
#   build.sh [--push] [--skip-tests] [--workdir DIR] [component ...]
#
# Components: nms-client, tfr-client, flightintel-api, tdes-client; all when none is
# given. Each is cloned into, or updated in, DIR (default ~/sw/build), at its
# default branch, and tagged with its version and latest:
#
#   pr0t0n/nms-client-flightintel   the version in build.gradle.kts
#   pr0t0n/tfr-client-flightintel   the version in build.gradle.kts
#   pr0t0n/flightintel-api          the version in package.json
#   pr0t0n/tdes-client-flightintel  the version in pom.xml
#
# IMAGE_PREFIX changes the Docker Hub account (default pr0t0n). --push needs
# `docker login` first. Building nms-client takes about 1.5 GB of memory.
set -euo pipefail

PREFIX=${IMAGE_PREFIX:-pr0t0n}
WORKDIR=$HOME/sw/build
PUSH=false
SKIP_TESTS=false
COMPONENTS=()

usage() { sed -n '3,22p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

while [ $# -gt 0 ]; do
    case "$1" in
        --push) PUSH=true ;;
        --skip-tests) SKIP_TESTS=true ;;
        --workdir) WORKDIR=$2; shift ;;
        -h|--help) usage ;;
        nms-client|tfr-client|flightintel-api|tdes-client) COMPONENTS+=("$1") ;;
        *) echo "Unknown argument: $1" >&2; usage 2 ;;
    esac
    shift
done
[ ${#COMPONENTS[@]} -eq 0 ] && COMPONENTS=(nms-client tfr-client flightintel-api tdes-client)

for tool in git docker; do
    command -v "$tool" >/dev/null || { echo "$tool is needed" >&2; exit 1; }
done
mkdir -p "$WORKDIR"

# Clones REPO into WORKDIR/NAME, or brings it to its default branch's latest
checkout() {
    local name=$1 repo=$2 dir=$WORKDIR/$1
    if [ -d "$dir/.git" ]; then
        git -C "$dir" fetch -q --recurse-submodules origin
        git -C "$dir" reset -q --hard "origin/HEAD"
        git -C "$dir" submodule -q update --init --recursive
    else
        git clone -q --recurse-submodules "https://github.com/$repo.git" "$dir"
    fi
    echo "$name at $(git -C "$dir" log -1 --format='%h %s')" >&2
}

# Tags IMAGE:VERSION as latest too, and pushes both when asked
publish() {
    local image=$1 version=$2
    docker tag "$image:$version" "$image:latest"
    if $PUSH; then
        docker push -q "$image:$version"
        docker push -q "$image:latest"
    fi
    echo "built $image:$version and :latest$($PUSH && echo ', pushed')"
}

build_nms_client() { build_gradle nms-client; }
build_tfr_client() { build_gradle tfr-client; }

# A Kotlin service: nms-client or tfr-client, alike to build
build_gradle() {
    local name=$1 dir=$WORKDIR/$1 image=$PREFIX/$1-flightintel version tasks
    checkout "$name" "nhasan/$name"
    version=$(sed -n 's/^version = "\(.*\)"/\1/p' "$dir/build.gradle.kts")
    tasks="test installDist"
    $SKIP_TESTS && tasks="installDist"
    # Gradle in a container, as the repository's own user, its caches kept in
    # the work folder between builds
    docker run --rm -u "$(id -u):$(id -g)" -v "$dir:/src" -w /src \
        -e GRADLE_USER_HOME=/src/.gradle-home -e HOME=/tmp \
        eclipse-temurin:21-jdk ./gradlew --no-daemon -q $tasks
    docker build -q -t "$image:$version" "$dir" >/dev/null
    publish "$image" "$version"
}

build_flightintel_api() {
    local dir=$WORKDIR/flightintel-api image=$PREFIX/flightintel-api version
    checkout flightintel-api nhasan/FlightIntel-api
    version=$(sed -n 's/^ *"version": "\(.*\)",$/\1/p' "$dir/package.json" | head -1)
    docker build -q -t "$image:$version" "$dir" >/dev/null
    publish "$image" "$version"
}

build_tdes_client() {
    local dir=$WORKDIR/tdes-client image=$PREFIX/tdes-client-flightintel version
    checkout tdes-client nhasan/tdes-client
    # The project's own version: the first <version> in pom.xml, before any
    # dependency's
    version=$(sed -n 's|^  <version>\(.*\)</version>|\1|p' "$dir/pom.xml" | head -1)
    docker build -q -t "$image:$version" "$dir" >/dev/null
    publish "$image" "$version"
}

for component in "${COMPONENTS[@]}"; do
    "build_${component//-/_}"
done
