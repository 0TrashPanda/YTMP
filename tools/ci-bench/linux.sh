#!/bin/bash
# The AppImage part, in a container of linux.Dockerfile, with the repository in /src:
#   linux.sh prepare    the bundled files and the compiled app, untimed
#   linux.sh appimage   makes the AppImage, its passes timed apart
set -eo pipefail
cd /src
export CI=true APPIMAGE_EXTRACT_AND_RUN=1
echo '{"version":"0.0.1"}' > desktop/release.conf.json
case $1 in
prepare | files)
  # As release.yml does it, all at the same time. `files`: timed, with only our own crate and
  # the host's Kotlin to compile again.
  if [ "$1" = files ]; then
    touch desktop/src-tauri/src/main.rs
    rm -rf {protocol,core,cast,host,desktop/host}/build "$GRADLE_USER_HOME/caches/build-cache-1" desktop/src-tauri/resources
  fi
  start=$(date +%s.%N)
  lane() { local from=$(date +%s.%N); "$1" > "/logs/$1.log" 2>&1; local result=$?; echo "  $1 $(awk "BEGIN{print $(date +%s.%N) - $from}")"; return $result; }
  web() { cd frontend && pnpm install --frozen-lockfile && pnpm build; }
  module() { python3.13 desktop/scripts/bundle_module.py; }
  compile() { cd desktop && pnpm install --frozen-lockfile && pnpm tauri build --no-bundle --config release.conf.json --config '{"bundle":{"resources":[]}}'; }
  gradle() { ./gradlew :desktop-host:installDist -q; }
  lane web & web=$!
  lane module & module=$!
  lane compile & compile=$!
  lane gradle & gradle=$!
  wait $web; wait $gradle
  python3.13 desktop/scripts/bundle_host.py > /logs/host.log 2>&1
  wait $module; wait $compile
  echo "files $(awk "BEGIN{print $(date +%s.%N) - $start}")"
  ;;
appimage)
  rm -rf desktop/src-tauri/target/release/bundle
  java="$PWD/desktop/src-tauri/resources/java/lib"
  export LD_LIBRARY_PATH="$java/server:$java"
  cd desktop
  start=$(date +%s.%N)
  export DISABLE_COPYRIGHT_FILES_DEPLOYMENT=1
  scripts/appimage_licences.sh > licences.conf.json
  pnpm tauri bundle --verbose --bundles appimage --config release.conf.json --config licences.conf.json 2>&1 | while IFS= read -r line; do
    printf '%s %s\n' "$EPOCHREALTIME" "$line"
  done > /logs/appimage.log
  end=$(date +%s.%N)
  echo "appimage $(awk "BEGIN{print $end - $start}")"
  grep -aE "Running (input|output) plugin|Generating squashfs|Success$|Bundling" /logs/appimage.log | awk -v s="$start" '{t=$1; $1=""; printf "  %6.1f %s\n", t-s, substr($0,1,110)}'
  stat -c '%s %n' src-tauri/target/release/bundle/appimage/*.AppImage
  ;;
esac
