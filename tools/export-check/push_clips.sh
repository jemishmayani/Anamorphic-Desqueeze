#!/bin/sh
# Puts the test clips where ExportTest looks for them: files/clips inside the (debug) app. Usage: push_clips.sh CLIPS_DIR
set -e
adb shell run-as com.desqueeze.app mkdir -p files/clips
adb push "$1" /data/local/tmp/clips > /dev/null
adb shell chmod -R a+rX /data/local/tmp/clips
for f in "$1"/*; do
  n=$(basename "$f")
  adb shell "cat /data/local/tmp/clips/$n | run-as com.desqueeze.app sh -c 'cat > files/clips/$n'"
done
adb shell run-as com.desqueeze.app ls -l files/clips | tail -3
