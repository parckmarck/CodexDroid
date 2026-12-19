"""Verify the Android host identity, runtime inventory, DEX boundaries and R8 mappings."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import struct
import sys
from typing import NamedTuple
import zipfile

ROOT = Path(__file__).resolve().parents[1]
STUDIO = "studio"
FULL = "codex-full"
REMOTE = "codex-remote"
CLI_NAMES = {"agy", "antigravity", "codex", "codex-code-mode-host"}
SHIMS = {"agy", "codex", "proot-launch", "termux-open", "termux-open-url", "xdg-open"}
ASSETS = {"assets/bootstrap-aarch64.zip", "assets/cacert.pem"} | {"assets/shims/" + s for s in SHIMS}
BASELINE = {"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}
GRAPHICS_LIB = "libandroidx.graphics.path.so"
PINS = {
    "assets/bootstrap-aarch64.zip": "TERMUX_BOOTSTRAP_SHA256",
    "assets/cacert.pem": "CURL_CACERT_SHA256",
    "lib/arm64-v8a/libproot.so": "TERMUX_PROOT_SO_SHA256",
    "lib/arm64-v8a/libproot-loader.so": "TERMUX_PROOT_LOADER_SO_SHA256",
    "lib/arm64-v8a/libtalloc.so": "TERMUX_LIBTALLOC_SO_SHA256",
    "lib/arm64-v8a/libandroid-shmem.so": "TERMUX_SHMEM_SO_SHA256",
}
LIBS = {n for n in PINS if n.startswith("lib/")} | {"lib/arm64-v8a/" + s for s in ("libtermux.so", GRAPHICS_LIB)}
REMOTE_LIMIT = 15 * 1024 * 1024
COMMON_MODULES = ("codex-rpc", "mcp-host", "runtime-base")
ACP_PACKAGE = "io.evanescia.agydroid.core.acp."
AGY_CLASSES = ("AcpSessionController", "AgyBinaryManager", "AgyAuthManager", "RuntimeEnvManager")


class Profile(NamedTuple):
    package: str
    target: int
    source: str | None
    modules: tuple[str, ...]
    forbidden_packages: tuple[str, ...] = ()
    forbidden_classes: tuple[str, ...] = ()


PROFILES = {
    STUDIO: Profile("io.evanescia.agydroid", 28, "app/src/main",
                    COMMON_MODULES + ("acp", "runtime", "runtime-agy")),
    FULL: Profile("io.evanescia.codexdroid", 28, "app-codex/src/full",
                  COMMON_MODULES + ("runtime",), (ACP_PACKAGE,), AGY_CLASSES),
    REMOTE: Profile("io.evanescia.codexdroid.remote", 35, None, COMMON_MODULES,
                    (ACP_PACKAGE, "io.evanescia.agydroid.feature.terminal.", "com.termux.terminal.", "com.termux.view."),
                    AGY_CLASSES + ("BootstrapInstaller", "ProotCommandBuilder", "CodexRuntimeInstaller", "SourceTrustLevel")),
}


def verify_tracked_files(raw):
    """Read NUL-separated paths from git ls-files -z, including paths with newlines."""
    if not raw or not raw.endswith(b"\0"):
        raise ValueError("Expected nonempty output from git ls-files -z")
    for entry in raw[:-1].split(b"\0"):
        path = entry.decode("utf-8", errors="surrogateescape").replace("\\", "/").lower()
        name = path.rsplit("/", 1)[-1]
        asset = re.fullmatch(r"(app|app-codex)/src/([^/]+)/assets/(.+)", path, re.DOTALL)
        if asset:
            module, flavor, relative = asset.groups()
            if ((module == "app-codex" and (flavor == "remote" or relative == "shims/agy"))
                    or relative in {"bootstrap-aarch64.zip", "cacert.pem"}
                    or (name in CLI_NAMES and relative not in {"shims/agy", "shims/codex"})):
                raise ValueError(f"Forbidden tracked file: {path!r}")
        if (name in {"implementation_plan.md", "local.properties", "keystore.properties", "signing.properties"}
                or name.endswith((".jks", ".keystore", ".p12", ".pfx", ".key", ".pkcs12", ".p8", ".sha256"))
                or name == ".env" or (name.startswith(".env.") and name != ".env.example")
                or path.startswith(("dist/", "release-artifacts/"))
                or (re.match(r"(?:app|app-codex)/src/[^/]+/jnilibs/", path) and name.endswith(".so"))):
            raise ValueError(f"Forbidden tracked file: {path!r}")


def verify_version(path, expected_version_name=None, profile=STUDIO):
    path = Path(path)
    metadata = json.loads(path.with_name("output-metadata.json").read_text(encoding="utf-8"))
    if not isinstance(metadata, dict) or not isinstance(metadata.get("elements"), list):
        raise ValueError(f"{path}: missing or invalid APK metadata elements")
    if "applicationId" in metadata and metadata["applicationId"] != PROFILES[profile].package:
        raise ValueError(f"{path}: incorrect applicationId {metadata['applicationId']!r} for {profile}")
    matches = [item for item in metadata["elements"] if isinstance(item, dict) and item.get("outputFile") == path.name]
    if len(matches) != 1:
        raise ValueError(f"{path}: expected exactly one matching APK metadata entry")
    name, code = matches[0].get("versionName"), matches[0].get("versionCode")
    if not isinstance(name, str) or not name.strip() or (expected_version_name is not None and name != expected_version_name):
        raise ValueError(f"{path}: versionName {name!r} does not match expected {expected_version_name!r}")
    if type(code) is not int or code < 2:
        raise ValueError(f"{path}: versionCode must be an integer >= 2, got {code!r}")
    variant = metadata.get("variantName", "")
    if not isinstance(variant, str) or (profile == REMOTE and variant.lower() not in {"remotedebug", "remoterelease"}):
        raise ValueError(f"{path}: invalid variantName {variant!r} for {profile}")
    return variant


def _string_pool(chunk, header):
    """ResStringPool: string offsets are relative to stringsStart, not to the chunk."""
    count, styles, flags, start, styles_start = struct.unpack_from("<5I", chunk, 8)
    end = styles_start or len(chunk)
    if header < 28 or not header + 4 * (count + styles) <= start <= end <= len(chunk):
        raise ValueError("Invalid AXML string pool bounds")
    utf8 = flags & 0x100
    unit, marker, fmt = (1, 0x80, "<B") if utf8 else (2, 0x8000, "<H")

    def length(pos):
        value, = struct.unpack_from(fmt, chunk, pos)
        pos += unit
        if value & marker:
            low, = struct.unpack_from(fmt, chunk, pos)
            value = ((value ^ marker) << (unit * 8)) | low
            pos += unit
        return value, pos

    strings = []
    for i in range(count):
        offset, = struct.unpack_from("<I", chunk, header + 4 * i)
        size, pos = length(start + offset)
        if utf8:  # First length is in UTF-16 code units, second in encoded bytes.
            size, pos = length(pos)
        stop = pos + size * unit
        if stop + unit > end or any(chunk[stop:stop + unit]):
            raise ValueError("Unterminated AXML string")
        strings.append(bytes(chunk[pos:stop]).decode("utf-8" if utf8 else "utf-16-le"))
    return strings


def parse_manifest(data):
    """Read Android binary XML without relying on the host's SDK tools."""
    strings, resources, permissions = [], (), set()
    package = target = None
    try:
        root, pos, total = struct.unpack_from("<HHI", data)
        if root != 0x0003 or total != len(data) or not 8 <= pos <= total:
            raise ValueError("Invalid AXML document header")
        while pos < total:
            kind, header, size = struct.unpack_from("<HHI", data, pos)
            if not 8 <= header <= size <= total - pos:
                raise ValueError("Invalid AXML chunk bounds")
            chunk = memoryview(data)[pos:pos + size]
            pos += size
            if kind == 0x0001:
                strings = _string_pool(chunk, header)
            elif kind == 0x0180:
                resources = tuple(rid for rid, in struct.iter_unpack("<I", chunk[header:]))
            elif kind == 0x0102:
                # ResXMLTree_attrExt follows the node header. attributeStart is relative to the extension.
                _, element, start, stride, count = struct.unpack_from("<IIHHH", chunk, header)
                tag = strings[element]
                if header < 16 or start < 20 or stride < 20 or header + start + count * stride > size:
                    raise ValueError("Invalid AXML attributes")
                for i in range(count):
                    offset = header + start + i * stride
                    _, name, raw, _, _, value_type, value = struct.unpack_from("<IIIHBBI", chunk, offset)
                    key = strings[name]
                    rid = resources[name] if name < len(resources) else 0
                    if value_type == 0x03:
                        value = strings[value]
                    elif value_type not in (0x10, 0x11):
                        value = strings[raw] if raw != 0xFFFFFFFF else None
                    if tag == "manifest" and key == "package":
                        if package is not None or not isinstance(value, str):
                            raise ValueError("Invalid or duplicate manifest package")
                        package = value
                    elif tag == "uses-sdk" and (rid == 0x01010270 or key == "targetSdkVersion"):
                        if target is not None or value is None:
                            raise ValueError("Invalid or duplicate targetSdkVersion")
                        target = int(value)
                    elif tag in ("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m") and (
                            key == "name" or rid == 0x01010003):
                        if not isinstance(value, str) or not value:
                            raise ValueError("Invalid permission name")
                        permissions.add(value)
    except (struct.error, IndexError, UnicodeError) as exc:
        raise ValueError("Malformed AXML manifest") from exc
    if not package or target is None:
        raise ValueError("Missing manifest package or targetSdkVersion")
    return package, target, permissions


def verify_manifest(data, profile):
    package, target, permissions = parse_manifest(data)
    spec = PROFILES[profile]
    if package != spec.package or target != spec.target:
        raise ValueError(f"{profile}: package={package}, targetSdkVersion={target}; expected {spec.package}, {spec.target}")
    if profile == REMOTE:
        forbidden = permissions & {"android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE",
                                   "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"}
        if forbidden:
            raise ValueError(f"{profile}: forbidden permissions {sorted(forbidden)}")
        if "android.permission.FOREGROUND_SERVICE_DATA_SYNC" not in permissions:
            raise ValueError(f"{profile}: missing FOREGROUND_SERVICE_DATA_SYNC")


def _dex_string(data, pos):
    # string_data_item: ULEB128 UTF-16 length, modified UTF-8 payload, NUL.
    units = 0
    for shift in range(0, 35, 7):
        byte = data[pos]
        pos += 1
        units |= (byte & 0x7F) << shift
        if byte < 0x80:
            break
    else:
        raise ValueError("Invalid DEX ULEB128 length")
    end = data.find(b"\0", pos, pos + 3 * units + 1)
    if end < 0:
        raise ValueError("Unterminated DEX string")
    encoded = data[pos:end]
    if encoded.isascii() and len(encoded) == units:
        return encoded.decode("ascii")
    text = encoded.replace(b"\xc0\x80", b"\0").decode("utf-8", "surrogatepass")
    utf16 = text.encode("utf-16-le", "surrogatepass")
    if len(utf16) != 2 * units:
        raise ValueError("Incorrect DEX string length")
    return utf16.decode("utf-16-le", "surrogatepass")


def dex_type_descriptors(data):
    """Read only string_ids referenced by type_ids, including referenced but undefined classes."""
    if len(data) < 112 or not re.fullmatch(rb"dex\n[0-9]{3}\x00", data[:8]):
        raise ValueError("Invalid DEX header")
    size, header, endian = struct.unpack_from("<III", data, 32)
    if size != len(data) or header != 112 or endian != 0x12345678:
        raise ValueError("Invalid or unsupported DEX layout")
    strings, string_off, types, type_off = struct.unpack_from("<4I", data, 56)
    if not types or not strings or min(string_off, type_off) < header or (
            string_off + strings * 4 > size or type_off + types * 4 > size):
        raise ValueError("Invalid DEX ID table bounds")
    result = set()
    try:
        for i in range(types):
            index, = struct.unpack_from("<I", data, type_off + i * 4)
            if index >= strings:
                raise ValueError("Invalid DEX type string index")
            offset, = struct.unpack_from("<I", data, string_off + index * 4)
            result.add(_dex_string(data, offset))
    except (IndexError, UnicodeError, struct.error) as exc:
        raise ValueError("Malformed DEX descriptor") from exc
    return result


def verify_dex(apk, names, profile):
    files = sorted(n for n in names if n.startswith("classes") and n.endswith(".dex"))
    if "classes.dex" not in files:
        raise ValueError("Missing classes.dex")
    spec = PROFILES[profile]
    for filename in files:
        for descriptor in dex_type_descriptors(apk.read(filename)):
            cls = descriptor.lstrip("[")
            if not cls.startswith("L"):
                continue
            if not cls.endswith(";"):
                raise ValueError(f"{filename}: invalid DEX class descriptor {descriptor!r}")
            name = cls[1:-1].replace("/", ".")
            simple = name.rsplit(".", 1)[-1].split("$", 1)[0]
            if name.startswith(spec.forbidden_packages) or simple in spec.forbidden_classes:
                raise ValueError(f"{profile}: forbidden DEX type in {filename}: {descriptor}")


def verify_local_runtime(apk, runtime, profile):
    assets = ASSETS if profile == STUDIO else ASSETS - {"assets/shims/agy"}
    difference = runtime ^ (assets | LIBS)
    if difference:
        raise ValueError(f"{profile}: unexpected runtime inventory: {sorted(difference)}")
    wrappers = ("agy", "codex") if profile == STUDIO else ("codex",)
    for shim in wrappers:
        if not apk.read("assets/shims/" + shim).startswith(b"#!/system/bin/sh\n"):
            raise ValueError(f"{profile}: {shim} must be the terminal shell wrapper")

    source = ROOT / PROFILES[profile].source
    lock = dict(token.split("=", 1) for token in shlex.split(
        (ROOT / "config/upstream-assets.lock.env").read_text(encoding="utf-8"), comments=True))
    for name in sorted(assets | PINS.keys()):
        staged = source / name.replace("lib/", "jniLibs/", 1)
        content = apk.read(name)
        if content != staged.read_bytes():
            raise ValueError(f"{profile}: {name} differs from the staged input {staged}")
        if name in PINS and hashlib.sha256(content).hexdigest() != lock.get(PINS[name]):
            raise ValueError(f"{profile}: {name} differs from the pinned SHA-256")


def verify_remote_runtime(apk, runtime):
    abis = set()
    for name in runtime:
        parts = name.split("/")
        if len(parts) != 3 or parts[0] != "lib" or not parts[1] or parts[2] != GRAPHICS_LIB:
            raise ValueError(f"{REMOTE}: unexpected runtime inventory: {name}")
        info = apk.getinfo(name)
        if info.compress_type != zipfile.ZIP_STORED:
            raise ValueError(f"{REMOTE}: native library must be uncompressed: {name}")
        # zipalign pads the local header; central-directory extra fields can differ.
        apk.fp.seek(info.header_offset)
        header = apk.fp.read(30)
        if len(header) != 30 or header[:4] != b"PK\x03\x04":
            raise ValueError(f"{REMOTE}: invalid local ZIP header: {name}")
        fname_len, extra_len = struct.unpack_from("<HH", header, 26)
        data_offset = info.header_offset + 30 + fname_len + extra_len
        if data_offset % 16384:
            raise ValueError(f"{REMOTE}: native library data offset {data_offset} is not 16 KB aligned: {name}")
        abis.add(parts[1])
    missing = {"arm64-v8a", "x86_64"} - abis
    if missing:
        raise ValueError(f"{REMOTE}: missing graphics library for {sorted(missing)}")


def verify_apk(path, expected_version_name=None, profile=STUDIO):
    path = Path(path)
    variant = verify_version(path, expected_version_name, profile)
    if profile == REMOTE and variant.lower().endswith("release") and path.stat().st_size >= REMOTE_LIMIT:
        raise ValueError(f"{path}: Remote release APK must be smaller than 15 MiB")
    with zipfile.ZipFile(path) as apk:
        entries = apk.namelist()
        if len(entries) != len(set(entries)):
            raise ValueError(f"{path}: duplicate ZIP entries")
        names = {n for n in entries if not n.endswith("/")}
        for name in names:
            base = name.replace("\\", "/").rsplit("/", 1)[-1].lower()
            if base in CLI_NAMES and name not in {"assets/shims/agy", "assets/shims/codex"}:
                kind = "Codex" if base.startswith("codex") else "CLI"
                raise ValueError(f"{path}: unexpected {kind} binary: {name}")
            if "\\" in name or any(part in {"", ".", ".."} for part in name.split("/")):
                raise ValueError(f"{path}: unsafe APK entry: {name!r}")
            if name.lower().endswith(".so") and not name.startswith("lib/"):
                raise ValueError(f"{path}: native library outside lib/: {name}")
        runtime = {n for n in names if n.startswith(("assets/", "lib/"))} - BASELINE
        if profile == REMOTE:
            verify_remote_runtime(apk, runtime)
        else:
            verify_local_runtime(apk, runtime, profile)
        if "AndroidManifest.xml" not in names:
            raise ValueError(f"{path}: missing AndroidManifest.xml")
        verify_manifest(apk.read("AndroidManifest.xml"), profile)
        verify_dex(apk, names, profile)
    return variant


def verify_mapping(path, profile=STUDIO):
    spec = PROFILES[profile]
    required = {"moe.shizuku.server.IShizukuService$Stub",
                "rikka.shizuku.Shizuku", "io.evanescia.agydroid.core.device.service.AgyAccessibilityService"}
    required.update("io.evanescia.agydroid.core.device.driver." + name for name in
                    ("ShizukuShellUserService", "PrivilegedClipboardHelper", "PrivilegedUiTreeDumper"))
    # Serializable enums don't generate a dedicated $$serializer class.
    required.add("io.evanescia.agydroid.core.runtime.ThirdPartyProtocol")
    if profile != REMOTE:
        required.update({"com.termux.terminal.JNI", "io.evanescia.agydroid.core.runtime.SourceTrustLevel"})
    for module in spec.modules + ("agent-api",):
        # Use the release compiler output, not mapping.txt itself, as the model inventory.
        classes = ROOT / "core" / module / "build/tmp/kotlin-classes/release"
        if not classes.is_dir():
            raise ValueError(f"Missing release compiler output: {classes}")
        models = {p.relative_to(classes).as_posix()[:-6].replace("/", ".")
                  for p in classes.rglob("*$$serializer.class") if p.is_file()}
        if not models and module != "agent-api":
            raise ValueError(f"No compiled serializers under {classes}")
        required.update(models)
        required.update(s.removesuffix("$$serializer") for s in models)
    # R8 may inline an entire forbidden class, leaving only a member signature or source position.
    forbidden = [re.escape(pkg) for pkg in spec.forbidden_packages]
    forbidden.extend(r"\b" + cls + r"\b" for cls in spec.forbidden_classes)
    pattern = re.compile("|".join(forbidden)) if forbidden else None
    with open(path, encoding="utf-8") as mapping:
        for number, line in enumerate(mapping, 1):
            if pattern and (match := pattern.search(line)):
                raise ValueError(f"{path}:{number}: forbidden R8 reference for {profile}: {match.group()}")
            if line.startswith((" ", "#")):
                continue
            name, _, target = line.rstrip().partition(" -> ")
            if target == name + ":":
                required.discard(name)
    if required:
        raise ValueError(f"Missing or renamed R8 entry points: {sorted(required)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=PROFILES, default=STUDIO)
    parser.add_argument("--check-tracked-files", action="store_true", help="Check git ls-files -z from stdin only")
    parser.add_argument("--expected-version-name", help="Required APK versionName, without the tag prefix")
    parser.add_argument("paths", nargs="*", metavar="PATH", help="mapping.txt followed by one or more APKs")
    args = parser.parse_args()
    if args.check_tracked_files:
        if args.paths or args.expected_version_name is not None:
            parser.error("--check-tracked-files cannot be combined with APK checks")
        verify_tracked_files(sys.stdin.buffer.read())
        return
    if len(args.paths) < 2:
        parser.error("expected mapping.txt and one or more APKs")
    verify_mapping(args.paths[0], args.profile)
    for apk_path in args.paths[1:]:
        variant = verify_apk(apk_path, args.expected_version_name, args.profile)
        print(f"{apk_path}: {variant}, targetSdk={PROFILES[args.profile].target}, {Path(apk_path).stat().st_size:,} bytes")
    print(f"{args.profile}: verified APK versions, manifests, DEX, R8 entry points, serializers and runtime inventory.")


if __name__ == "__main__":
    main()
