#!/bin/bash
# usage: run-tier.sh tierfile logfile   (only touches packages present in before.txt)
ADB="/c/Users/Chris/AppData/Local/Android/Sdk/platform-tools/adb.exe"; S=ce0616063425971e03
pkgs=$(sed 's/^package:.*=//' before.txt)
: > "$2"
while read -r line; do
  [ -z "$line" ] && continue
  if [[ $line == re:* ]]; then list=$(echo "$pkgs" | grep -E "^${line#re:}\$"); else list=$(echo "$pkgs" | grep -Fx "$line"); fi
  [ -z "$list" ] && { echo "SKIP(not in baseline) $line" >> "$2"; continue; }
  for p in $list; do
    r=$("$ADB" -s $S shell pm uninstall -k --user 0 "$p" 2>&1 </dev/null | tr -d '\r' | tr '\n' ' ')
    echo "$p => $r" >> "$2"
  done
done < "$1"
