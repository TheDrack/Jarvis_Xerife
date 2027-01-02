"""Generic, contained subprocess adapter for external CLI tools.

This is the runtime half of ADR-012 (CLI-Anything integration, slice 1).
It exposes one configured executable per operation to the Universal Tool
Registry, behind the ToolDispatcher and the fail-closed tool gateway.

Containment rules, all enforced here and covered by tests:

- argv is built only from allowlisted fields declared in the operation
  spec; unknown input fields are refused before any subprocess starts.
- ``shell=False`` always; the executable is an absolute path fixed in the
  spec, never taken from tool input.
- Values that look like flags (leading ``-``) are refused, so input cannot
  inject options the spec did not declare.
- Path fields must resolve inside the operation workdir (no traversal,
  no absolute escape, symlinks resolved before the check).
- The child runs with ``cwd`` confined to the workdir and a minimal
  environment (no inherited secrets); extra env vars must be declared in
  the spec by name and are read from this process environment at call
  time, never logged.
- Timeout kills the child; stdout/stderr are capped and overflow is a
  structured error, not a truncated success.
- With ``json_output`` the child's stdout must parse as a JSON object;
  anything else is a structured error. Tool output is untrusted data.

Errors are returned as ``{"success": False, "error_code": ...}`` dicts so
the dispatcher maps them to a stable failure envelope. Refusals of
malformed input raise ``ValueError`` (dispatcher: ``authorization_denied``
/ rejected), because they must never reach the subprocess.
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Literal

_FIELD_PATTERN = re.compile(r"^[a-z][a-z0-9_]*$")
_FLAG_PATTERN = re.compile(r"^--[a-z][a-z0-9-]*$")

ArgKind = Literal["flag_value", "positional", "path", "flag_bool"]


@dataclass(frozen=True)
class CliArgument:
    """One allowlisted input field of a CLI operation.

    ``flag_value`` renders ``--flag value``; ``positional`` renders the
    bare value; ``path`` renders a workdir-confined path; ``flag_bool``
    renders ``--flag`` only when the input value is ``True``.
    """

    name: str
    kind: ArgKind = "flag_value"
    flag: str | None = None
    required: bool = False

    def __post_init__(self) -> None:
        if not _FIELD_PATTERN.fullmatch(self.name):
            raise ValueError(f"invalid argument name: {self.name!r}")
        if self.kind in ("flag_value", "flag_bool"):
            flag = self.flag or f"--{self.name.replace('_', '-')}"
            if not _FLAG_PATTERN.fullmatch(flag):
                raise ValueError(f"invalid flag for {self.name!r}: {flag!r}")
            object.__setattr__(self, "flag", flag)
        elif self.flag is not None:
            raise ValueError(f"{self.kind} argument {self.name!r} takes no flag")


@dataclass(frozen=True)
class CliOperationSpec:
    """Declarative, operator-reviewed description of one CLI operation.

    The spec is code/config reviewed in a PR, never built from tool input
    or from a remote registry (ADR-012).
    """

    executable: str
    workdir: str
    # Fixed argv inserted after the executable (e.g. a script path when
    # the executable is an interpreter). Operator-declared, never input.
    argv_prefix: tuple[str, ...] = ()
    subcommand: tuple[str, ...] = ()
    arguments: tuple[CliArgument, ...] = ()
    json_output: bool = True
    timeout_seconds: float = 30.0
    max_output_bytes: int = 1_000_000
    env_passthrough: tuple[str, ...] = ()
    extra_env: dict[str, str] = field(default_factory=dict)

    def __post_init__(self) -> None:
        exe = Path(self.executable)
        if not exe.is_absolute():
            raise ValueError("executable must be an absolute path")
        workdir = Path(self.workdir)
        if not workdir.is_absolute():
            raise ValueError("workdir must be an absolute path")
        for token in self.subcommand:
            if not token or token.startswith("-") or "/" in token:
                raise ValueError(f"invalid subcommand token: {token!r}")
        names = [arg.name for arg in self.arguments]
        if len(set(names)) != len(names):
            raise ValueError("duplicate argument names in spec")
        if not (0 < self.timeout_seconds <= 300):
            raise ValueError("timeout_seconds must be in (0, 300]")
        if self.max_output_bytes <= 0:
            raise ValueError("max_output_bytes must be positive")
        for name in self.env_passthrough:
            if not re.fullmatch(r"[A-Z][A-Z0-9_]*", name):
                raise ValueError(f"invalid env var name: {name!r}")


def _refuse(message: str) -> ValueError:
    return ValueError(f"cli argument refused: {message}")


def _scalar_to_text(name: str, value: Any) -> str:
    if isinstance(value, bool) or value is None:
        raise _refuse(f"{name} must be a string or number")
    if isinstance(value, (int, float)):
        return repr(value)
    if not isinstance(value, str):
        raise _refuse(f"{name} must be a string or number")
    if "\x00" in value:
        raise _refuse(f"{name} contains NUL")
    if value.startswith("-"):
        raise _refuse(f"{name} looks like a flag")
    return value


def build_argv(spec: CliOperationSpec, inputs: dict[str, Any]) -> list[str]:
    """Build argv from allowlisted fields only; refuse everything else."""
    declared = {arg.name: arg for arg in spec.arguments}
    unknown = sorted(set(inputs) - set(declared))
    if unknown:
        raise _refuse(f"unknown fields: {', '.join(unknown)}")
    workdir = Path(spec.workdir).resolve()
    argv: list[str] = [spec.executable, *spec.argv_prefix, *spec.subcommand]
    for arg in spec.arguments:
        if arg.name not in inputs or inputs[arg.name] is None:
            if arg.required:
                raise _refuse(f"{arg.name} is required")
            continue
        value = inputs[arg.name]
        if arg.kind == "flag_bool":
            if not isinstance(value, bool):
                raise _refuse(f"{arg.name} must be a boolean")
            if value:
                argv.append(arg.flag)  # type: ignore[arg-type]
        elif arg.kind == "path":
            text = _scalar_to_text(arg.name, value)
            resolved = (workdir / text).resolve()
            if resolved != workdir and workdir not in resolved.parents:
                raise _refuse(f"{arg.name} escapes the workdir")
            argv.append(str(resolved))
        elif arg.kind == "positional":
            argv.append(_scalar_to_text(arg.name, value))
        else:  # flag_value
            argv.extend([arg.flag, _scalar_to_text(arg.name, value)])  # type: ignore[list-item]
    if spec.json_output:
        argv.append("--json")
    return argv


def _child_env(spec: CliOperationSpec) -> dict[str, str]:
    env = {
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "LANG": os.environ.get("LANG", "C.UTF-8"),
        "HOME": spec.workdir,
        # Never let a harness phone home through analytics defaults.
        "CLI_HUB_NO_ANALYTICS": "1",
        "DO_NOT_TRACK": "1",
    }
    for name in spec.env_passthrough:
        if name in os.environ:
            env[name] = os.environ[name]
    env.update(spec.extra_env)
    return env


def _error(code: str, message: str) -> dict[str, Any]:
    return {"success": False, "error_code": code, "error_message": message}


def run_cli_operation(spec: CliOperationSpec, inputs: dict[str, Any]) -> dict[str, Any]:
    """Execute one operation under containment; return a result dict."""
    argv = build_argv(spec, inputs)  # ValueError propagates: no subprocess
    workdir = Path(spec.workdir)
    if not workdir.is_dir():
        return _error("cli_workdir_missing", "CLI workdir does not exist.")
    if not Path(spec.executable).is_file():
        return _error("cli_executable_missing", "CLI executable not installed.")
    with tempfile.TemporaryFile(dir=workdir) as out_file, tempfile.TemporaryFile(
        dir=workdir
    ) as err_file:
        try:
            proc = subprocess.Popen(
                argv,
                shell=False,
                cwd=workdir,
                env=_child_env(spec),
                stdin=subprocess.DEVNULL,
                stdout=out_file,
                stderr=err_file,
                # Own process group so a timeout kills grandchildren the
                # harness may have spawned, not just the direct child.
                # POSIX only; on Windows fall back to killing the child.
                start_new_session=(os.name == "posix"),
            )
        except OSError as exc:
            return _error("cli_spawn_failed", f"Could not start CLI ({type(exc).__name__}).")
        try:
            proc.wait(timeout=spec.timeout_seconds)
        except subprocess.TimeoutExpired:
            try:
                if os.name == "posix":
                    os.killpg(proc.pid, 9)
                else:
                    proc.kill()
            except (ProcessLookupError, PermissionError, AttributeError):
                proc.kill()
            proc.wait()
            return _error("cli_timeout", "CLI exceeded its timeout and was killed.")
        out_size = out_file.tell()
        err_size = err_file.tell()
        if out_size > spec.max_output_bytes or err_size > spec.max_output_bytes:
            return _error("cli_output_too_large", "CLI output exceeded the byte cap.")
        out_file.seek(0)
        stdout = out_file.read().decode("utf-8", errors="replace")
    if proc.returncode != 0:
        return _error(
            "cli_nonzero_exit", f"CLI exited with code {proc.returncode}."
        )
    if not spec.json_output:
        return {"stdout": stdout}
    try:
        parsed = json.loads(stdout)
    except json.JSONDecodeError:
        return _error("cli_invalid_json", "CLI stdout is not valid JSON.")
    if not isinstance(parsed, dict):
        return _error("cli_invalid_json", "CLI JSON output must be an object.")
    return parsed


class CliToolAdapter:
    """Nexus-resolvable adapter exposing CLI operations as methods.

    One adapter instance wraps one executable (one admitted harness);
    each operation name becomes a method the dispatcher can call with
    the manifest's validated arguments.
    """

    def __init__(self, operations: dict[str, CliOperationSpec]) -> None:
        if not operations:
            raise ValueError("at least one operation is required")
        self._operations = dict(operations)
        for name, spec in self._operations.items():
            if not _FIELD_PATTERN.fullmatch(name):
                raise ValueError(f"invalid operation name: {name!r}")
            setattr(self, name, self._make_method(spec))

    @staticmethod
    def _make_method(spec: CliOperationSpec):
        def operation(**inputs: Any) -> dict[str, Any]:
            return run_cli_operation(spec, inputs)

        return operation

    @property
    def operation_names(self) -> tuple[str, ...]:
        return tuple(sorted(self._operations))
