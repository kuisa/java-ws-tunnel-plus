#!/usr/bin/env python3
"""Inject per-server settings into the proxy sources at build time.

The proxy code keeps its settings in `static final` constants. Editing those
constants by hand for every server is a footgun, so this script rewrites them
from a properties file while building the payload. The repository sources stay
untouched.

Usage:
    inject_config.py <ProxyService.java> <config.properties> <out.java>

Config keys (all optional; missing keys keep the value already in the source):

    server.name        -> SERVER_NAME
    vless.uuid         -> VLESS_UID
    vless.port         -> VLESS_PORT
    tunnel.host        -> TUNNEL_HOST
    tunnel.port        -> TUNNEL_PORT
    tunnel.token       -> TUNNEL_TOKEN
    tunnel.client      -> TUNNEL_CLIENT
    tunnel.localPort   -> TUNNEL_LOCAL_PORT
    tunnel.conns       -> TUNNEL_CONNS
    tunnel.verbose     -> TUNNEL_VERBOSE
    tunnel.ingressPort -> TUNNEL_PORT_INGRESS
    mux.port           -> MUX_PORT
    mux.gamePort       -> MUX_GAME_PORT
    mux.wsPort         -> MUX_WS_PORT
    tg.token           -> TG_TOKEN
    tg.chatId          -> TG_CHAT_ID
    komari.host        -> KOMARI_HOST
    komari.token       -> KOMARI_TOKEN
"""
import os
import re
import sys

STRING_KEYS = {
    "server.name": "SERVER_NAME",
    "vless.uuid": "VLESS_UID",
    "tunnel.host": "TUNNEL_HOST",
    "tunnel.token": "TUNNEL_TOKEN",
    "tunnel.client": "TUNNEL_CLIENT",
    "tg.token": "TG_TOKEN",
    "tg.chatId": "TG_CHAT_ID",
    "komari.host": "KOMARI_HOST",
    "komari.token": "KOMARI_TOKEN",
}

INT_KEYS = {
    "mux.port": "MUX_PORT",
    "mux.gamePort": "MUX_GAME_PORT",
    "mux.wsPort": "MUX_WS_PORT",
    "vless.port": "VLESS_PORT",
    "tunnel.port": "TUNNEL_PORT",
    "tunnel.localPort": "TUNNEL_LOCAL_PORT",
    "tunnel.conns": "TUNNEL_CONNS",
    "tunnel.ingressPort": "TUNNEL_PORT_INGRESS",
}

BOOL_KEYS = {
    "tunnel.verbose": "TUNNEL_VERBOSE",
}


def expand(value):
    """Expand ${VAR} placeholders from the environment.

    Lets a config file stay in git while the secrets (tokens, UUIDs) come from
    CI secrets or the local shell.
    """
    out = value
    missing = []

    def repl(m):
        name = m.group(1)
        if name in os.environ:
            return os.environ[name]
        missing.append(name)
        return ""

    out = re.sub(r"\$\{([A-Za-z_][A-Za-z0-9_]*)\}", repl, out)
    if missing:
        print("WARN: unset environment variable(s): %s" % ", ".join(sorted(set(missing))))
    return out


def read_props(path):
    props = {}
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or line.startswith("#") or line.startswith("!"):
                continue
            if "=" not in line:
                continue
            k, v = line.split("=", 1)
            props[k.strip()] = expand(v.strip())
    return props


def java_string(value):
    out = value.replace("\\", "\\\\").replace('"', '\\"')
    return '"%s"' % out


def main():
    if len(sys.argv) != 4:
        print(__doc__)
        return 2
    src, cfg, out = sys.argv[1], sys.argv[2], sys.argv[3]

    props = read_props(cfg)
    text = open(src, encoding="utf-8").read()
    applied = []

    for key, name in STRING_KEYS.items():
        if key not in props:
            continue
        pat = re.compile(r"(static\s+final\s+String\s+%s\s*=\s*)([^;]*)(;)" % re.escape(name))
        text, n = pat.subn(lambda m: m.group(1) + java_string(props[key]) + m.group(3), text, count=1)
        if n:
            applied.append("%s=%s" % (name, key))

    for key, name in INT_KEYS.items():
        if key not in props:
            continue
        try:
            ival = int(props[key])
        except ValueError:
            print("WARN: %s is not an integer, skipping" % key)
            continue
        pat = re.compile(r"(static\s+final\s+int\s+%s\s*=\s*)([^;]*)(;)" % re.escape(name))
        text, n = pat.subn(lambda m: m.group(1) + str(ival) + m.group(3), text, count=1)
        if n:
            applied.append("%s=%s" % (name, key))

    for key, name in BOOL_KEYS.items():
        if key not in props:
            continue
        bval = props[key].strip().lower() in ("1", "true", "yes", "on")
        pat = re.compile(r"(static\s+final\s+boolean\s+%s\s*=\s*)([^;]*)(;)" % re.escape(name))
        text, n = pat.subn(lambda m: m.group(1) + ("true" if bval else "false") + m.group(3), text, count=1)
        if n:
            applied.append("%s=%s" % (name, key))

    with open(out, "w", encoding="utf-8") as f:
        f.write(text)

    print("injected %d setting(s): %s" % (len(applied), ", ".join(applied) or "none"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
