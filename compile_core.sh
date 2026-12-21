#!/bin/bash
# compile_core.sh — 用缓存的 kotlin-compiler-embeddable 直接编译+运行 JVM core 单测（绕 Gradle）
# 纪律同 wa-translate：PureSim.kt 必须零 Android 依赖，JVM 直跑。
set -e
cd "$(dirname "$0")"
KDIR=/home/chenbin/.gradle/caches/modules-2/files-2.1
KC=$(ls $KDIR/org.jetbrains.kotlin/kotlin-compiler-embeddable/1.9.24/*/kotlin-compiler-embeddable-1.9.24.jar)
STD=$(ls $KDIR/org.jetbrains.kotlin/kotlin-stdlib/1.9.24/*/kotlin-stdlib-1.9.24.jar)
TROVE=$(ls $KDIR/org.jetbrains.intellij.deps/trove4j/*/*/trove4j-*.jar)
ANN=$(ls $KDIR/org.jetbrains/annotations/13.0/*/annotations-13.0.jar)
rm -rf /tmp/kt-out-tcy && mkdir -p /tmp/kt-out-tcy
java -cp "$KC:$STD:$TROVE:$ANN" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -nowarn -no-reflect -no-stdlib -cp "$STD:$ANN" \
  app/src/main/java/id/co/tongchuanyi/PureSim.kt \
  core-test/PureSimTest.kt -d /tmp/kt-out-tcy
java -cp "/tmp/kt-out-tcy:$STD:$ANN" id.co.tongchuanyi.PureSimTest
