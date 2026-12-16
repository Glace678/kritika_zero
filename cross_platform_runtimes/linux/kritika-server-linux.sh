#!/bin/sh
set -eu
umask 077
here=$(CDPATH= cd -P -- "$(dirname -- "$0")" && pwd)
exec /usr/bin/python3 -IB "$here/local_service.py" "$@"
