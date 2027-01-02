#!/usr/bin/env python3
"""Fake CLI-Anything-style harness used only by adapter tests.

Mimics a generated harness: subcommands, ``--json`` output. Modes are
selected by the ``--name`` value so tests can drive failure paths
without extra flags the spec would have to declare.
"""

import json
import os
import sys
import time


def main(argv: list[str]) -> int:
    args = argv[1:]
    name = "world"
    if "--name" in args:
        name = args[args.index("--name") + 1]
    if name == "sleep":
        time.sleep(5)
    elif name == "flood":
        sys.stdout.write("x" * 2_000_000)
        return 0
    elif name == "boom":
        print("failure detail that must not leak", file=sys.stderr)
        return 3
    elif name == "notjson":
        print("plain text, not json")
        return 0
    elif name == "envprobe":
        print(json.dumps({"secret_present": "FAKE_CLI_SECRET" in os.environ,
                          "analytics_off": os.environ.get("CLI_HUB_NO_ANALYTICS") == "1"}))
        return 0
    print(json.dumps({"greeting": f"hello {name}", "argv": args}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
