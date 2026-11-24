#!/bin/bash
# Build curator-tool-ws with the server configuration, copy the plain jar to aws_curator_new,
# then reset the local dev environment back to the local configuration. The app is NOT restarted:
# depending on who started the running process, the restart may need sudo, so it is left to you
# (the command is printed at the end).
#
# Steps:
#   1. Link application.properties -> application.properties.server so the build picks up
#      the server configuration (Neo4j/H2 connection info, isProduction=true, etc.).
#   2. Build the jar with mvn clean package -DskipTests.
#   3. scp the jar to the app folder on aws_curator_new and swap it in, keeping the previous
#      jar as <jar>.prev for rollback.
#   4. Print the command to restart the app on aws_curator_new.
#   5. Link application.properties -> application.properties.local, so the local dev
#      environment is used again, and run mvn clean. This happens even if a step above fails.

set -e

REMOTE_HOST="aws_curator_new"
REMOTE_DIR="/home/gwu/webbench/curator-tool-ws"
REMOTE_MANAGE="/home/gwu/webbench/manage-apps.sh"
JAR_NAME="curator-tool-ws-1.0.0-SNAPSHOT.jar"

cd "$(dirname "$0")"

restore_local() {
    echo "Linking application.properties -> application.properties.local..."
    (cd src/main/resources && ln -sf application.properties.local application.properties)
}
trap restore_local EXIT

echo "Linking application.properties -> application.properties.server..."
(cd src/main/resources && ln -sf application.properties.server application.properties)

echo "Building jar (mvn clean package -DskipTests)..."
mvn clean package -DskipTests

JAR="target/$JAR_NAME"
if [ ! -f "$JAR" ]; then
    echo "Error: $JAR not found after build." >&2
    exit 1
fi

# Upload under a temporary name first: overwriting the jar of the running app in place can
# crash it before the restart. mv only replaces the directory entry, so the running process
# keeps reading the old file.
echo "Copying $JAR to $REMOTE_HOST:$REMOTE_DIR/..."
scp "$JAR" "$REMOTE_HOST:$REMOTE_DIR/$JAR_NAME.new"

echo "Installing the new jar (previous one kept as $JAR_NAME.prev)..."
ssh "$REMOTE_HOST" "cd '$REMOTE_DIR' && \
    { [ ! -f '$JAR_NAME' ] || cp -p '$JAR_NAME' '$JAR_NAME.prev'; } && \
    mv -f '$JAR_NAME.new' '$JAR_NAME'"

restore_local
trap - EXIT

echo "Running mvn clean..."
mvn clean

echo
echo "Done. The new jar is in place but the running app still uses the old one."
echo "Restart curator-tool-ws on $REMOTE_HOST to pick it up, e.g.:"
echo "  ssh $REMOTE_HOST '$REMOTE_MANAGE restart curator'"
echo "(If the running app is owned by another user, e.g. root, stop it with sudo first.)"
