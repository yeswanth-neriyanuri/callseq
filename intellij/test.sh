#!/bin/sh
# Installs the plugin in a throwaway, windowless IntelliJ and drives it on a temporary project that
# reads ../test/Sample.java and Caffeine's and Spring's sources. Your own IDE and its settings are not touched.
set -e
cd "$(dirname "$0")"
./build.sh
idea=${IDEA:-/Applications/IntelliJ IDEA.app}
caffeine=${CAFFEINE:-$HOME/GitHub/caffeine}/caffeine
box=$(pwd)/build/sandbox; project=$box/project
jdk=$(/usr/libexec/java_home)
cp=$(find "$idea/Contents/lib" "$idea/Contents/plugins/java/lib" -name '*.jar' | tr '\n' ':')
mkdir -p "$box/plugins/callseq/lib" "$box/plugins/callseq-test/lib" "$box/classes" "$project/.idea"
"$idea/Contents/jbr/Contents/Home/bin/javac" -nowarn -proc:none -cp "$cp" -d "$box/classes" \
  test/callseq/test/*.java
cp -R test/META-INF "$box/classes/"
(cd "$box/classes" && zip -qr "$box/plugins/callseq-test/lib/test.jar" .)
cp build/callseq.jar "$box/plugins/callseq/lib/"

root() { echo "<content url=\"file://$1\"><sourceFolder url=\"file://$1\" isTestSource=\"false\"/></content>"; }
spring=${SPRING:-$HOME/GitHub/spring-framework}
roots=$(for module in core beans context aop expression; do root "$spring/spring-$module/src/main/java"; done)
jars=$(find "$HOME/.gradle/caches/modules-2" \( -name 'jspecify-*.jar' -o -name 'error_prone_annotations-*.jar' \) \
  ! -name '*-sources.jar' ! -name '*-javadoc.jar' -exec echo '<root url="jar://{}!/"/>' \;)
cat > "$project/callseq-test.iml" <<XML
<module type="JAVA_MODULE" version="4"><component name="NewModuleRootManager">
$(root "$(cd .. && pwd)/test") $(root "$caffeine/src/main/java")
$(root "$caffeine/build/generated/sources/node") $(root "$caffeine/build/generated/sources/local-cache") $roots
<orderEntry type="inheritedJdk"/><orderEntry type="sourceFolder" forTests="false"/>
<orderEntry type="module-library"><library><CLASSES>$jars</CLASSES><JAVADOC/><SOURCES/></library></orderEntry>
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
for dir in config system log plugins; do echo "idea.$dir.path=$box/$dir"; done > "$box/idea.properties"
cat "$idea/Contents/bin/idea.vmoptions" > "$box/idea.vmoptions"
printf '%s\n' -Xmx2g -Djava.awt.headless=true -Didea.trust.all.projects=true >> "$box/idea.vmoptions"

IDEA_PROPERTIES=$box/idea.properties IDEA_VM_OPTIONS=$box/idea.vmoptions \
  "$idea/Contents/MacOS/idea" callseq-test "$project" "$box" "$jdk" 2>"$box/stderr.txt"
