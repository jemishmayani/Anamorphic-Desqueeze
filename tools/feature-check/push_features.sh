#!/bin/sh
# Puts the test files where FeatureTest looks for them: files/features inside the (debug) app. Usage: push_features.sh DIR
set -e
tar c -C "$1" . > /tmp/features.tar
adb push /tmp/features.tar /data/local/tmp/features.tar > /dev/null
adb shell chmod a+r /data/local/tmp/features.tar
adb shell "run-as com.desqueeze.app mkdir -p files/features && cat /data/local/tmp/features.tar | run-as com.desqueeze.app tar x -C files/features && rm /data/local/tmp/features.tar"
adb shell run-as com.desqueeze.app ls files/features
