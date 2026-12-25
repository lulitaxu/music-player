import ast
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BACKEND = ROOT / "ytmusic-backend"
MANIFESTS = [
    ROOT / "packaging" / "flatpak" / "me.arafatarzu.arzxsh.yml",
    ROOT / "packaging" / "PKGBUILD",
]


def local_imports(module_file, local_modules):
    tree = ast.parse(module_file.read_text())
    found = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                found.add(alias.name.split(".")[0])
        elif isinstance(node, ast.ImportFrom) and node.module:
            found.add(node.module.split(".")[0])
    return found & local_modules


def required_backend_files():
    local_modules = {
        p.stem for p in BACKEND.glob("*.py") if not p.name.startswith("test_")
    }
    required = {"app"}
    queue = ["app"]
    while queue:
        name = queue.pop()
        for dep in local_imports(BACKEND / f"{name}.py", local_modules):
            if dep not in required:
                required.add(dep)
                queue.append(dep)
    return {f"ytmusic-backend/{name}.py" for name in required}


def test_packaging_installs_every_backend_module():
    required = required_backend_files()
    for manifest in MANIFESTS:
        text = manifest.read_text()
        missing = sorted(f for f in required if f not in text)
        assert not missing, f"{manifest.name} does not install: {missing}"


def test_shell_acceleration_policy_has_webkit6_fallback():
    shell = (ROOT / "linux" / "shell" / "arzxsh_shell.py").read_text()
    assert "HardwareAccelerationPolicy.ON_DEMAND" not in shell
    assert 'getattr(WebKit.HardwareAccelerationPolicy,' in shell
    assert '"ON_DEMAND", None)' in shell
