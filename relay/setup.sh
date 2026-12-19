#!/bin/bash
# Creates relay/data with a device token. Does not print the token.
set -e
cd "$(dirname "$0")"
mkdir -p data
chmod 700 data
if [ ! -f data/device.token ]; then
  python3 -c 'import os; open("data/device.token","w").write(os.urandom(32).hex())'
  chmod 600 data/device.token
fi
echo "token written to relay/data/device.token"
echo "copy it to the car as /data/local/tmp/shomer/state/device.token"
echo "and write state/relay.properties with: url=wss://YOUR-HOST/ws/car"
