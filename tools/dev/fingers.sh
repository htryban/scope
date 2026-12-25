#!/bin/sh
# Two-finger gestures on a test display. fingers.sh build | fingers.sh DISPLAY X Y RADIUS0 RADIUS1 ANGLE0 ANGLE1 MS
D=/data/local/tmp/scopetest
if [ "$1" = build ]; then
  T=$(mktemp -d); S=${ANDROID_HOME:-/opt/android-sdk}; J=$(ls -d "$S"/platforms/android-* | sort -V | tail -1)/android.jar
  javac -cp "$J" -d "$T" "$(dirname "$0")/Fingers.java" && java -cp "$(ls -d "$S"/build-tools/* | sort -V | tail -1)/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 --lib "$J" --output "$T/f.jar" "$T"/*.class &&
  android "mkdir -p $D && cp /data/local/debian$T/f.jar $D/ && chown -R shell:shell $D"; rm -rf "$T"
else
  # app_process needs the environment that vd.sh start saved.
  E=$(android "ls /data/local/tmp/convoytest*/env" | head -1)
  android "su 2000 -c \". $E; CLASSPATH=$D/f.jar app_process / Fingers $*\""
fi
