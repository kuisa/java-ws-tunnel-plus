#!/usr/bin/env python3
"""Emit shell exports for one server config out of a JSON secret blob.

    emit_env.py <configs-json> <config-name>

The JSON blob is an object mapping a config name to its settings:

    {
      "alpha": {
        "VLESS_UID": "6021c57c-...",
        "TUNNEL_HOST": "tunnel.example.com",
        "TUNNEL_PORT": "65000",
        "TUNNEL_TOKEN": "ct_xxx"
      }
    }

Prints one `export KEY='value'` line per setting, ready to be sourced by the
build script. Values are shell-quoted, so anything with spaces or quotes is safe.
Settings that are absent are simply not exported, and the config file's
${VAR} placeholder then expands to an empty string.

This exists because reading a per-server secret by a dynamic name
(secrets[format('{0}_KEY', matrix.config)]) is not something the GitHub Actions
expression language is guaranteed to accept. One JSON secret is simpler and
works everywhere.
"""
import json
import shlex
import sys


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2

    raw = sys.argv[1]
    name = sys.argv[2]

    try:
        data = json.loads(raw)
    except json.JSONDecodeError as e:
        print("# emit_env: invalid JSON: %s" % e)
        return 1

    entry = data.get(name)
    if entry is None:
        print("# emit_env: no entry named %r in the config blob" % name)
        return 0

    if not isinstance(entry, dict):
        print("# emit_env: entry %r must be an object" % name)
        return 1

    for key, value in entry.items():
        if value is None:
            continue
        text = str(value)
        if text == "":
            continue
        # GitHub Actions $GITHUB_ENV format: bare KEY=value lines (heredoc style
        # for safety). It is NOT a shell file -- "export KEY=..." would create a
        # variable literally named "export KEY".
        print("%s<<EOF" % key)
        print(text)
        print("EOF")

    return 0


if __name__ == "__main__":
    sys.exit(main())
