#!/bin/sh
# Builds Brassbox.apk. Needs: aapt apksigner zipalign dalvik-exchange android-sdk-platform-23 and a JDK.
set -e
cd "$(dirname "$0")"
JAR=/usr/lib/android-sdk/platforms/android-23/android.jar
rm -rf build && mkdir -p build/classes
# 1. Java -> .class -> .dex (the format Android runs)
javac -source 8 -target 8 -bootclasspath $JAR -d build/classes src/com/adi/brassbox/*.java
dalvik-exchange --dex --min-sdk-version=26 --output=build/classes.dex build/classes
# 2. pack manifest, icon and web page, then add the code
aapt package -f -M AndroidManifest.xml -S res -A assets -I $JAR -F build/unsigned.apk
(cd build && aapt add unsigned.apk classes.dex >/dev/null)
# 3. align and sign (Android refuses unsigned apps)
zipalign -f 4 build/unsigned.apk build/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias brassbox -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Brassbox"
apksigner sign --ks debug.keystore --ks-pass pass:android --out Brassbox.apk build/aligned.apk
rm -rf build
