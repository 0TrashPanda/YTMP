#!/bin/bash
# The licences of the Ubuntu libraries in the AppImage, as a Tauri config that adds them:
#
#   desktop/scripts/appimage_licences.sh > licences.conf.json
#
# linuxdeploy can do it too, but asks for the package of each library apart, about 1000 times:
# a quarter of the time the AppImage took. This asks once, for everything the app, its web view,
# its sound (GStreamer) and the bundled files need. Run it after compiling the app and making the
# bundled files, with linuxdeploy's own turned off (DISABLE_COPYRIGHT_FILES_DEPLOYMENT=1).
set -eo pipefail
tauri="$(dirname "$0")/../src-tauri"
libs=/usr/lib/x86_64-linux-gnu

roots=$(
  echo "$tauri/target/release/ytmp"
  find "$tauri/resources" -name '*.so*' -type f
  find $libs/{webkit2gtk-4.1,gstreamer-1.0,gstreamer1.0,gtk-3.0,gdk-pixbuf-2.0,gio} -type f
)
# ldd and dpkg-query fail on what isn't a library or isn't from a package: our own files.
needed=$(echo "$roots" | xargs ldd 2>/dev/null | awk '$3 ~ /^\// {print $3}' || true)
packages=$(printf '%s\n' "$roots" "$needed" | sort -u | xargs realpath | sort -u |
  { xargs dpkg-query -S 2>/dev/null || true; } | sed 's/[:,].*//' | sort -u)

files=""
for package in $packages; do
  file="/usr/share/doc/$package/copyright"
  [ ! -f "$file" ] || files+="${files:+,}\"$file\":\"$file\""
done
[ -n "$files" ] || { echo "No licences found" >&2; exit 1; }
echo "{\"bundle\":{\"linux\":{\"appimage\":{\"files\":{$files}}}}}"
