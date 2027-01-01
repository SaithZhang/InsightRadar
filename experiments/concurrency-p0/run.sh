#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${J21:?Set J21 to the Java 21 JDK directory}"
: "${J25:?Set J25 to the Java 25 JDK directory}"
export JAVA_HOME="$J21" PATH="$J21/bin:$PATH"
export J21 J25
export PYTHONDONTWRITEBYTECODE=1
mvn -B -ntp -f ../../server/pom.xml compile org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile=target/runtime.cp
CP="../../server/target/classes:$(cat ../../server/target/runtime.cp)"
DEST="target/run-$(date -u +%Y%m%d-%H%M%S)-$$"
mkdir -p target/classes "$DEST"
# Compile the replay exactly once. Runtime selection happens only after compilation.
"$J21/bin/javac" --release 21 -encoding UTF-8 -cp "$CP" -d target/classes Replay.java
python3 matrix.py run "$DEST/timing" "${FORKS:-4}" "${BATCHES:-8}"
"$J21/bin/javac" --release 21 -encoding UTF-8 -cp "target/classes:$CP" -d target/classes GuardedCalls.java SafetyChecks.java PinProbe.java BridgeCheck.java
python3 diagnostics.py "$DEST/diagnostic"
python3 bridge.py "$DEST/bridge"
cat "$DEST/timing/summary.csv" "$DEST/bridge/summary.csv"
echo "Results in $DEST"
