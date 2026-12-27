#!/bin/sh
# Installs the plugin in two throwaway, windowless IntelliJs and drives it on temporary projects. One
# reads ../java/test, Caffeine's and Spring's sources, the other test/spring with Spring as a library.
# Your own IDE and its settings are not touched.
set -e
cd "$(dirname "$0")"
./build.sh
idea=${IDEA:-/Applications/IntelliJ IDEA.app}
caffeine=${CAFFEINE:-$HOME/GitHub/caffeine}/caffeine
box=$(pwd)/build/sandbox; app=$box/app
jdk=$(/usr/libexec/java_home)
cp=$(find "$idea/Contents/lib" "$idea/Contents/plugins/java/lib" -name '*.jar' | tr '\n' ':')
mkdir -p "$box/plugins/callseq/lib" "$box/plugins/callseq-test/lib" "$box/classes" "$box/library"
"$idea/Contents/jbr/Contents/Home/bin/javac" -nowarn -proc:none -cp "$cp" -d "$box/classes" \
  test/callseq/test/*.java
cp -R test/META-INF "$box/classes/"
(cd "$box/classes" && zip -qr "$box/plugins/callseq-test/lib/test.jar" .)
cp build/callseq.jar "$box/plugins/callseq/lib/"

root() { echo "<content url=\"file://$1\"><sourceFolder url=\"file://$1\" isTestSource=\"false\"/></content>"; }
jar() { find "$HOME/.gradle/caches/modules-2" "$HOME/.m2/repository" -name "$1" ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -1; }
library() { echo "<root url=\"jar://$1!/\"/>"; }

# Writes a project in a directory, with the given sources and libraries, and drives the plugin there
drive() {
  dir=$1; suite=$2; project=$dir/project
  mkdir -p "$project/.idea" "$dir/plugins"
  [ "$dir" = "$box" ] || cp -R "$box/plugins/" "$dir/plugins/"
  cat > "$project/callseq-test.iml" <<XML
<module type="JAVA_MODULE" version="4"><component name="NewModuleRootManager">
$3
<orderEntry type="inheritedJdk"/><orderEntry type="sourceFolder" forTests="false"/>
<orderEntry type="module-library"><library><CLASSES>$4</CLASSES><JAVADOC/><SOURCES>$5</SOURCES></library></orderEntry>
</component></module>
XML
  cat > "$project/.idea/modules.xml" <<'XML'
<project version="4"><component name="ProjectModuleManager"><modules>
<module fileurl="file://$PROJECT_DIR$/callseq-test.iml" filepath="$PROJECT_DIR$/callseq-test.iml"/>
</modules></component></project>
XML
  cat > "$project/.idea/misc.xml" <<'XML'
<project version="4"><component name="ProjectRootManager" version="2" languageLevel="JDK_21"
  project-jdk-name="test-jdk" project-jdk-type="JavaSDK"/></project>
XML
  for path in config system log plugins; do echo "idea.$path.path=$dir/$path"; done > "$dir/idea.properties"
  cat "$idea/Contents/bin/idea.vmoptions" > "$dir/idea.vmoptions"
  printf '%s\n' -Xmx2g -Djava.awt.headless=true -Didea.trust.all.projects=true >> "$dir/idea.vmoptions"
  IDEA_PROPERTIES=$dir/idea.properties IDEA_VM_OPTIONS=$dir/idea.vmoptions \
    "$idea/Contents/MacOS/idea" callseq-test "$project" "$dir" "$jdk" "$suite" 2>"$dir/stderr.txt"
}

spring=${SPRING:-$HOME/GitHub/spring-framework}
jspecify=$(jar 'jspecify-*.jar'); annotations=$(jar 'jakarta.annotation-api-*.jar')
jars=
for name in core beans context aop web jcl; do jars="$jars $(jar "spring-$name-6.*.jar")"; done
# There may be no jar of the transactions module, so its real sources are compiled
tx=$spring/spring-tx/src/main/java/org/springframework/transaction
"$idea/Contents/jbr/Contents/Home/bin/javac" -nowarn -proc:none -d "$box/library" \
  -sourcepath "$spring/spring-tx/src/main/java" -cp "$(echo $jars "$jspecify" | tr ' ' ':')" \
  $(find test/library -name '*.java') "$tx/annotation/Transactional.java" \
  "$tx/event/TransactionalEventListener.java" "$tx/support/TransactionTemplate.java" 2>"$box/library.log" \
  || { cat "$box/library.log"; exit 1; }

# A repository of its own, with a branch that is changed further without a commit
versions=$app/versions
rm -rf "$versions"; mkdir -p "$versions/versions"
git() { command git -C "$versions" -c user.name=test -c user.email=test@example.invalid -c commit.gpgsign=false "$@"; }
git init -q -b main; cp test/versions/old/*.java "$versions/versions"
git add .; git commit -qm old; git checkout -qb feature
rm "$versions/versions/Ledger.java"; cp test/versions/new/Shop.java test/versions/new/Desk.java "$versions/versions"
git add -A; git commit -qm new
rm "$versions/versions/Cheque.java"; cp test/versions/new/Archive.java "$versions/versions"

# Real coverage and a real profile, of a program that runs for so many milliseconds
mill=$app/mill; mkdir -p "$mill"
"$jdk/bin/javac" -g -d "$mill" test/runs/runs/Mill.java
"$jdk/bin/java" "-javaagent:$idea/Contents/lib/intellij.platform.coverage.agent.jar=$app/mill.ic false false false true runs\\..*" \
  -cp "$mill" runs.Mill 1 > "$app/mill.log" 2>&1
"$jdk/bin/java" "-XX:StartFlightRecording=filename=$app/mill.jfr,settings=profile" \
  -cp "$mill" runs.Mill 3000 >> "$app/mill.log" 2>&1

drive "$app" app "$(root "$versions") $(root "$(pwd)/test/runs") $(root "$(pwd)/test/spring") $(root "$(pwd)/test/kotlin")" "$(library "$(jar 'kotlin-stdlib-2*.jar')")
<root url=\"file://$box/library\"/>
$(for jar in $jars "$jspecify" "$annotations"; do library "$jar"; done)" \
  "<root url=\"file://$spring/spring-tx/src/main/java\"/>" > "$box/app.log" & pid=$!
status=0
drive "$box" sources "$(root "$(cd .. && pwd)/java/test") $(root "$caffeine/src/main/java")
$(root "$caffeine/build/generated/sources/node") $(root "$caffeine/build/generated/sources/local-cache")
$(for name in core beans context aop expression; do root "$spring/spring-$name/src/main/java"; done)" \
  "$(library "$jspecify") $(library "$(jar 'error_prone_annotations-*.jar')")" || status=1
wait $pid || status=1
cat "$box/app.log"
exit $status
