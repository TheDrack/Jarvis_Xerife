import json
from pathlib import Path

from scripts.audit_mcp_capability_coverage import build_report, render_markdown


def _write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _fixture_repo(root: Path) -> Path:
    _write(
        root / "config/tool_registry.json",
        json.dumps(
            {
                "tools": [
                    {
                        "tool_id": "sample.read",
                        "version": "1.0.0",
                        "adapter_id": "sample_adapter",
                        "capabilities": ["capability:sample.read"],
                        "permissions": ["sample.read"],
                    }
                ]
            }
        ),
    )
    _write(
        root / "app/adapters/edge/jarvis_android_mcp.py",
        """
from mcp.server.fastmcp import FastMCP
from app.adapters.edge.sample_tools import register_sample_tools
mcp = FastMCP("Jarvis Android")
register_sample_tools(mcp)
@mcp.tool()
def direct_android_tool():
    return {"ok": True}
""",
    )
    _write(
        root / "app/adapters/edge/jarvis_desktop_mcp.py",
        """
from mcp.server.fastmcp import FastMCP
mcp = FastMCP("Jarvis Desktop")
@mcp.tool()
def direct_desktop_tool():
    return {"ok": True}
""",
    )
    _write(
        root / "app/adapters/edge/sample_tools.py",
        """
raise RuntimeError("AST audit must never import this module")
def register_sample_tools(mcp):
    @mcp.tool()
    def sample_read():
        return dispatcher.dispatch({"tool_id": SAMPLE_TOOL_ID})
    @mcp.tool()
    def sample_unmapped():
        return {"ok": True}
""",
    )
    _write(
        root / "app/shared/__init__.py",
        "from app.shared.ids import SAMPLE_TOOL_ID\n",
    )
    _write(
        root / "app/shared/ids.py",
        'SAMPLE_TOOL_ID = "sample.read"\n',
    )
    # Replace the import in the sample module after creating the re-export package.
    sample = root / "app/adapters/edge/sample_tools.py"
    sample.write_text(
        "from app.shared import SAMPLE_TOOL_ID\n" + sample.read_text(encoding="utf-8"),
        encoding="utf-8",
    )
    return root


def test_report_maps_manifest_tool_to_registered_host_without_importing_modules(tmp_path):
    root = _fixture_repo(tmp_path)
    report = build_report(root)

    assert report["tool_count"] == 4
    assert report["manifest_backed_tool_count"] == 1
    assert report["unmapped_tool_count"] == 3
    assert report["host_unresolved_tool_count"] == 0

    capability = report["capability_coverage"][0]
    assert capability["capability_id"] == "capability:sample.read"
    assert capability["implementations_by_host"]["host:android-termux"]["implementation_count"] == 1
    assert capability["implementations_by_host"]["host:android-termux"]["coverage"] == "single"
    assert capability["implementations_by_host"]["host:windows-workstation"]["implementation_count"] == 0
    assert {item["tool_name"] for item in report["tools_without_capability"]} == {
        "direct_android_tool",
        "direct_desktop_tool",
        "sample_unmapped",
    }


def test_report_lists_multiple_adapters_per_host_and_is_deterministic(tmp_path):
    root = _fixture_repo(tmp_path)
    registry = json.loads((root / "config/tool_registry.json").read_text())
    registry["tools"].append(
        {
            "tool_id": "sample.read.alt",
            "version": "1.0.0",
            "adapter_id": "sample_adapter_alt",
            "capabilities": ["capability:sample.read"],
            "permissions": ["sample.read"],
        }
    )
    (root / "config/tool_registry.json").write_text(json.dumps(registry))
    sample = root / "app/adapters/edge/sample_tools.py"
    sample.write_text(
        sample.read_text(encoding="utf-8").replace(
            'return dispatcher.dispatch({"tool_id": SAMPLE_TOOL_ID})',
            'return dispatcher.dispatch({"tool_id": SAMPLE_TOOL_ID})\n'
            '    @mcp.tool()\n'
            '    def sample_read_alt():\n'
            '        return dispatcher.dispatch({"tool_id": "sample.read.alt"})',
        ),
        encoding="utf-8",
    )

    first = build_report(root)
    second = build_report(root)
    assert first == second
    capability = first["capability_coverage"][0]
    assert capability["implementations_by_host"]["host:android-termux"]["implementation_count"] == 2
    assert capability["implementations_by_host"]["host:android-termux"]["coverage"] == "multiple"
    assert "0 | none" in render_markdown(first)
