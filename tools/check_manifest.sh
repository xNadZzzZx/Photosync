#!/bin/sh
# every Activity class must be in the manifest
cd "$(dirname "$0")/../android/app/src/main" || exit 1
fail=0
for f in $(find java -name '*Activity.java'); do
  n=$(basename "$f" .java)
  grep -q "\.$n\"" AndroidManifest.xml || { echo "Not in AndroidManifest.xml: $n"; fail=1; }
done
exit $fail
