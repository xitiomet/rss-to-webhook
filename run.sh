#!/bin/bash
# Compiles and runs org.openstatic.RSStoWebhookMain via Maven; arguments are passed to the program.
# exec.args is a single string, so each argument is quoted ("...", or '...' if it contains a double quote).
args=()
for arg in "$@"; do
    if [[ "$arg" == *'"'* ]]; then args+=("'$arg'"); else args+=("\"$arg\""); fi
done
exec mvn -q -f "$(dirname "$0")/pom.xml" compile exec:java -Dexec.mainClass=org.openstatic.RSStoWebhookMain -Dexec.args="${args[*]}"
