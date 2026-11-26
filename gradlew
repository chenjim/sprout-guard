#!/bin/sh
set -eu

APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROPS="$APP_HOME/gradle/wrapper/gradle-wrapper.properties"

if [ -s "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" ]; then
  JAVACMD="${JAVA_HOME:+$JAVA_HOME/bin/java}"
  JAVACMD="${JAVACMD:-java}"
  exec "$JAVACMD" -Xmx64m -Xms64m -jar "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" "$@"
fi

DIST_URL=$(sed -n 's/^distributionUrl=//p' "$PROPS" | head -1 | sed 's/\\:/:/g')
DIST_ZIP=$(basename "$DIST_URL")
DIST_BASE=${DIST_ZIP%.zip}
GRADLE_VER=${DIST_BASE%-bin}
GRADLE_VER=${GRADLE_VER%-all}

GRADLE_HOME_DIR="${GRADLE_USER_HOME:-$HOME/.gradle}"
DISTS_DIR="$GRADLE_HOME_DIR/wrapper/dists/$DIST_BASE"

CACHED_GRADLE=$(find "$DISTS_DIR" -maxdepth 3 -path "*/$GRADLE_VER/bin/gradle" -type f 2>/dev/null | head -1 || true)
if [ -z "$CACHED_GRADLE" ]; then
  BOOT_DIR="$DISTS_DIR/bootstrap"
  if [ ! -x "$BOOT_DIR/$GRADLE_VER/bin/gradle" ]; then
    mkdir -p "$DISTS_DIR"
    TMP_DIR="$DISTS_DIR/.tmp-$$"
    mkdir -p "$TMP_DIR"
    trap 'rm -rf "$TMP_DIR"' EXIT
    echo "Downloading $DIST_URL ..." >&2
    curl -fsSL --retry 3 --retry-delay 3 "$DIST_URL" -o "$TMP_DIR/$DIST_ZIP"
    if command -v unzip >/dev/null 2>&1; then
      unzip -q "$TMP_DIR/$DIST_ZIP" -d "$TMP_DIR"
    else
      python3 -m zipfile -e "$TMP_DIR/$DIST_ZIP" "$TMP_DIR"
    fi
    rm -f "$TMP_DIR/$DIST_ZIP"
    chmod +x "$TMP_DIR/$GRADLE_VER/bin/gradle"
    if [ ! -x "$BOOT_DIR/$GRADLE_VER/bin/gradle" ]; then
      mv "$TMP_DIR" "$BOOT_DIR"
    else
      rm -rf "$TMP_DIR"
    fi
    trap - EXIT
  fi
  CACHED_GRADLE="$BOOT_DIR/$GRADLE_VER/bin/gradle"
fi

chmod +x "$CACHED_GRADLE" 2>/dev/null || true
exec "$CACHED_GRADLE" "$@"
