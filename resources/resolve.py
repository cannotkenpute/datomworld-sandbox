"""Offline dependency resolver for the session runner's isolated Python process."""
import ast
import json
import re
import sys


NAME = re.compile(r"[a-z0-9](?:[a-z0-9._-]*[a-z0-9])?", re.ASCII | re.I)
VERSION = re.compile(
    r"v?(?:\d+!)?(?P<release>\d+(?:\.\d+)*)"
    r"(?:[-_.]?(?:a|alpha|b|beta|rc|c|pre|preview)[-_.]?\d*)?"
    r"(?:-\d+|[-_.]?(?:post|rev|r)[-_.]?\d*)?"
    r"(?:[-_.]?dev[-_.]?\d*)?",
    re.ASCII | re.I,
)
ARCHIVES = (".whl", ".zip", ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tar.xz")


def valid_constraint(value):
    match = re.fullmatch(r"(==|!=|~=|<=?|>=?)\s*(\S+)", value.strip())
    if not match:
        return False
    operator, version = match.groups()
    if operator in ("==", "!="):
        if version.endswith(".*"):
            return bool(re.fullmatch(r"[vV]?(?:\d+!)?\d+(?:\.\d+)*\.\*", version, re.ASCII))
        version, plus, local = version.partition("+")
        if plus and not re.fullmatch(r"[A-Za-z0-9]+(?:[-_.][A-Za-z0-9]+)*", local):
            return False
    parsed = VERSION.fullmatch(version)
    return bool(parsed and (operator != "~=" or "." in parsed["release"]))


def requirements(text):
    result = []
    for number, line in enumerate(text.splitlines(), 1):
        line = re.split(r"(?:^|\s)#", line, maxsplit=1)[0].strip()
        if not line:
            continue
        name = NAME.match(line)
        if not name or name[0].lower().endswith(ARCHIVES):
            raise ValueError(f"requirements.txt line {number}: expected a distribution name")
        constraints = line[name.end():].strip()
        if constraints and not all(valid_constraint(c) for c in constraints.split(",")):
            raise ValueError(f"requirements.txt line {number}: invalid version constraints")
        result.append(re.sub(r"\s+", "", line))
    return result


# Never turn an unknown import into a package index lookup.
DISTRIBUTIONS = {
    "PIL": "Pillow",
    "bs4": "beautifulsoup4",
    "colorama": "colorama",
    "flask": "Flask",
    "matplotlib": "matplotlib",
    "numpy": "numpy",
    "pandas": "pandas",
    "requests": "requests",
    "scipy": "scipy",
    "sklearn": "scikit-learn",
    "sympy": "sympy",
    "yaml": "PyYAML",
}


def imports(source):
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, ast.Import):
            for alias in node.names:
                yield alias.name.partition(".")[0]
        elif isinstance(node, ast.ImportFrom) and not node.level and node.module:
            yield node.module.partition(".")[0]


def resolve(payload):
    if not isinstance(payload, dict) or not isinstance(payload.get("code"), str):
        raise ValueError("expected an object with a code string")
    files = payload.get("files")
    if not isinstance(files, dict) or not all(isinstance(s, str) for s in files.values()):
        raise ValueError("expected files to map filenames to source strings")
    if "requirements.txt" in files:
        return requirements(files["requirements.txt"])
    entry_path = payload.get("path") or "code"
    try:
        modules = set(imports(payload["code"]))
    except SyntaxError as error:
        # A syntax error in the file being run is a code error, not a
        # dependency-resolution failure: carry the real location so the IDE
        # can show it as a syntax error.
        lineno = error.lineno or "?"
        raise SyntaxError(f"{error.msg} ({entry_path}, line {lineno})") from None
    local = set()
    for path, source in files.items():
        if path.endswith(".py"):
            local.add(path.removesuffix(".py").partition("/")[0])
            try:
                modules.update(imports(source))
            except SyntaxError:
                # An unfinished sibling should not prevent running another file.
                continue
    mapped = modules.intersection(DISTRIBUTIONS) - sys.stdlib_module_names - local
    return sorted({DISTRIBUTIONS[name] for name in mapped})


if __name__ == "__main__":
    try:
        print(json.dumps(resolve(json.load(sys.stdin))))
    except SyntaxError as error:
        # Code that doesn't parse is the user's program, not a resolver problem:
        # label it a syntax error (with its line) instead of a dependency failure.
        sys.exit(f"Syntax error: {error}")
    except (ValueError, RecursionError) as error:
        sys.exit(f"Dependency resolution failed: {error}")
