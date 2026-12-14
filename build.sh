#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")"
project="$(pwd -P)"
dbeaver="${DBEAVER_ECLIPSE:-/Applications/DBeaver.app/Contents/Eclipse}"
jdk="${DBEAVER_MCP_JDK:-}"
if [[ -z "$jdk" ]]; then
    jdk="$(/usr/libexec/java_home -F -v 25 2>/dev/null || true)"
fi
if [[ -z "$jdk" ]]; then
    jdk="/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home"
fi
if [[ ! -x "$jdk/bin/javac" ]]; then
    printf '需要 JDK 25。请把 DBEAVER_MCP_JDK 指向 JDK 的 Contents/Home。\n' >&2
    exit 1
fi
jar_tool="$jdk/bin/jar"
if [[ ! -x "$jar_tool" ]]; then
    jar_tool="/usr/bin/jar"
fi
if [[ ! -d "$dbeaver/plugins" ]]; then
    printf '请把 DBEAVER_ECLIPSE 指向 DBeaver.app/Contents/Eclipse。\n' >&2
    exit 1
fi

case "${1:-}" in
    ""|test) ;;
    *) printf '用法：build.sh [test]\n' >&2; exit 2 ;;
esac

staging="$(mktemp -d /private/tmp/dbeaver-readonly-mcp-build.XXXXXXXX)"
trap 'rm -rf -- "$staging"' EXIT
mkdir -p "$staging"/{classes,input/features,input/plugins,site}
find src -name '*.java' -print > "$staging/sources"
classpath="$dbeaver/plugins/*"
"$jdk/bin/javac" -encoding UTF-8 --release 25 -classpath "$classpath" \
    -d "$staging/classes" @"$staging/sources"

(
    cd assistant
    if [[ ! -x node_modules/.bin/esbuild || package-lock.json -nt node_modules/.package-lock.json ]]; then
        npm ci --ignore-scripts --no-audit --no-fund
    fi
    node_modules/.bin/tsc --noEmit
    node build.mjs "$staging/classes/assistant"
)

assets="$staging/classes/terminal"
mkdir -p "$assets/web"
cp terminal/{pty_bridge.py,LICENSE-xterm,LICENSE-addon-fit} "$assets/"
cp terminal/web/{index.html,terminal.js,xterm.js,xterm.css,addon-fit.js} "$assets/web/"

if [[ "${1:-}" == "test" ]]; then
    find tests -name '*.java' -print > "$staging/test-sources"
    "$jdk/bin/javac" -encoding UTF-8 --release 25 -classpath "$classpath:$staging/classes" \
        -d "$staging/classes" @"$staging/test-sources"
    "$jdk/bin/java" -cp "$classpath:$staging/classes" io.github.dhandil.dbeaver.mcp.ChatSmoke
    node tests/markdown.mjs
    DBEAVER_READONLY_MCP_DIR="$staging/socket" \
        /usr/bin/python3 tests/smoke.py "$jdk/bin/java" "$classpath:$staging/classes"
    /usr/bin/python3 tests/terminal.py "$jdk/bin/java" "$classpath:$staging/classes"
    exit 0
fi

"$jar_tool" --create \
    --file "$staging/input/plugins/io.github.dhandil.dbeaver.readonlymcp_0.11.1.jar" \
    --manifest META-INF/MANIFEST.MF -C "$staging/classes" . plugin.xml
"$jar_tool" --create \
    --file "$staging/input/features/io.github.dhandil.dbeaver.readonlymcp.feature_0.11.1.jar" \
    -C feature feature.xml

mkdir -p "$staging/config/org.eclipse.equinox.simpleconfigurator"
cp "$dbeaver/configuration/config.ini" "$staging/config/"
cp "$dbeaver/configuration/org.eclipse.equinox.simpleconfigurator/bundles.info" \
    "$staging/config/org.eclipse.equinox.simpleconfigurator/"
launcher=("$dbeaver"/plugins/org.eclipse.equinox.launcher_*.jar)
java="$dbeaver/jre/Contents/Home/bin/java"
eclipse=("$java" -jar "${launcher[0]}" -nosplash -install "$dbeaver"
    -configuration "$staging/config" -data "$staging/workspace"
    -eclipse.keyring "$staging/keyring" -consoleLog)
repo="file:$staging/site"

"${eclipse[@]}" -application org.eclipse.equinox.p2.publisher.FeaturesAndBundlesPublisher \
    -metadataRepository "$repo" -artifactRepository "$repo" \
    -source "$staging/input" -compress -publishArtifacts
cp feature/category.xml "$staging/category.xml"
"${eclipse[@]}" -application org.eclipse.equinox.p2.publisher.CategoryPublisher \
    -metadataRepository "$repo" -categoryDefinition "file:$staging/category.xml" -compress

mkdir -p build
rm -rf -- build/p2
mv "$staging/site" build/p2
printf '本地 DBeaver 更新源 %s/build/p2\n' "$project"

