#!/bin/sh
# Puts the test files where FeatureTest looks for them: files/features inside the (debug) app. Usage: push_features.sh DIR
set -e
tar c -C "$1" . > /tmp/features.tar
adb push /tmp/features.tar /data/local/tmp/features.tar > /dev/null
adb shell chmod a+r /data/local/tmp/features.tar
adb shell "run-as com.desqueeze.app mkdir -p files/features && cat /data/local/tmp/features.tar | run-as com.desqueeze.app tar x -C files/features 2>/dev/null; rm /data/local/tmp/features.tar"
# Android 10's tar complains that it can't set the files' owner and then reports failure, though every file is there: count them.
n=$(adb shell run-as com.desqueeze.app find files/features -type f | grep -c .)
[ "$n" = "$(find "$1" -type f | wc -l | tr -d ' ')" ] || { echo "Only $n test files arrived"; exit 1; }
echo "$n test files in place"
