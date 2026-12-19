"""Offline regression tests for the Git, APK and R8 release gates."""

import hashlib
import json
from pathlib import Path
import runpy
import struct
import tempfile
import unittest
from unittest.mock import patch
import zipfile

GATES = runpy.run_path(str(Path(__file__).with_name("verify-apk-release-gates.py")))
PACKAGES = {
    "studio": ("io.evanescia.agydroid", 28, "release"),
    "codex-full": ("io.evanescia.codexdroid", 28, "fullRelease"),
    "codex-remote": ("io.evanescia.codexdroid.remote", 35, "remoteRelease"),
}
DATA_SYNC = "android.permission.FOREGROUND_SERVICE_DATA_SYNC"
GRAPHICS = "libandroidx.graphics.path.so"
RUNTIME = "io.evanescia.agydroid.core.runtime."
ACP = "io.evanescia.agydroid.core.acp.protocol.Initialize"
NO_INDEX = 0xFFFFFFFF


def manifest(package, sdk, permissions=(), *, utf8=True, by_id=False):
    """Build a small binary manifest with both raw and typed Android values."""
    target = "sdkFromMap" if by_id else "targetSdkVersion"
    strings = [target, "name", "manifest", "package", package, "uses-sdk", "uses-permission", *permissions]

    def length(n):
        if utf8:
            return bytes([n]) if n < 128 else struct.pack(">H", n | 0x8000)
        return struct.pack("<H", n) if n < 32768 else struct.pack("<HH", (n >> 16) | 0x8000, n & 0xffff)

    offsets, contents = bytearray(), bytearray()
    for name in strings:
        offsets += struct.pack("<I", len(contents))
        wide = name.encode("utf-16-le")
        contents += length(len(wide) // 2)
        if utf8:
            encoded = name.encode("utf-8")
            contents += length(len(encoded)) + encoded + b"\0"
        else:
            contents += wide + b"\0\0"
    contents += bytes(-len(contents) % 4)
    start = 28 + len(offsets)
    pool = struct.pack("<HH6I", 1, 28, start + len(contents), len(strings), 0, 256 if utf8 else 0, start, 0)
    body = pool + offsets + contents + struct.pack("<HHIII", 0x180, 8, 16, 0x01010270 if by_id else 0, 0x01010003)

    def element(tag, name, value, children=b""):
        attr = struct.pack("<IIIHBBI", NO_INDEX, strings.index(name), NO_INDEX, 8, 0,
                           16 if isinstance(value, int) else 3, value if isinstance(value, int) else strings.index(value))
        node = struct.pack("<HHIII", 0x102, 16, 56, 1, NO_INDEX)
        ext = struct.pack("<II6H", NO_INDEX, strings.index(tag), 20, 20, 1, 0, 0, 0)
        end = struct.pack("<HH5I", 0x103, 16, 24, 1, NO_INDEX, NO_INDEX, strings.index(tag))
        return node + ext + attr + children + end

    children = element("uses-sdk", target, sdk)
    for permission in permissions:
        children += element("uses-permission", "name", permission)
    body += element("manifest", "package", package, children)
    return struct.pack("<HHI", 3, 8, 8 + len(body)) + body


def dex(*descriptors, noise=()):
    """Only descriptors are in type_ids. Ordinary string constants also appear in string_ids."""
    strings = (*noise, *descriptors)
    type_offset = 112 + 4 * len(strings)
    data = bytearray(type_offset + 4 * len(descriptors))
    data[:8] = b"dex\n039\0"
    struct.pack_into("<4I", data, 56, len(strings), 112, len(descriptors), type_offset)
    for i, text in enumerate(strings):
        struct.pack_into("<I", data, 112 + 4 * i, len(data))
        wide = text.encode("utf-16-le")
        size = len(wide) // 2
        while size >= 128:
            data.append((size & 127) | 128)
            size >>= 7
        data.append(size)
        for unit, in struct.iter_unpack("<H", wide):
            data += chr(unit).encode("utf-8", "surrogatepass") if unit else b"\xc0\x80"
        data.append(0)
    for i in range(len(descriptors)):
        struct.pack_into("<I", data, type_offset + 4 * i, i + len(noise))
    struct.pack_into("<3I", data, 32, len(data), 112, 0x12345678)
    return bytes(data)


class AndroidFormatTest(unittest.TestCase):
    def test_manifest_string_encodings_long_lengths_and_resource_map(self):
        for utf8 in (True, False):
            for by_id in (True, False):
                for package, sdk, _ in PACKAGES.values():
                    with self.subTest(utf8=utf8, by_id=by_id, package=package):
                        long_name = "perm." + "\u754c" * (140 if utf8 else 32768)
                        xml = manifest(package, sdk, [DATA_SYNC, long_name], utf8=utf8, by_id=by_id)
                        self.assertEqual((package, sdk, {DATA_SYNC, long_name}), GATES["parse_manifest"](xml))

    def test_malformed_manifest_rejected(self):
        xml = manifest("example.test", 28)
        bad = bytearray(xml)
        struct.pack_into("<I", bad, 12, 0)
        for data in (b"<manifest/>", xml[:-1], bad, b"\x03\x00\x08\x00\x08\x00\x00\x00"):
            with self.assertRaises(ValueError):
                GATES["parse_manifest"](data)

    def test_dex_reads_mutf8_and_only_type_ids(self):
        types = {"Lexample/" + "A" * 140 + ";", "[Lexample/\u5546\U00010400;", "I", "Lfixture/\x00;"}
        data = dex(*types, noise=("Lio/evanescia/agydroid/core/acp/NotAType;",))
        self.assertEqual(types, GATES["dex_type_descriptors"](data))
        bad = bytearray(data)
        struct.pack_into("<I", bad, 68, len(data))
        for malformed in (b"dex\n039\0", data[:-1], bad, data[:-1] + b"x"):
            with self.assertRaises(ValueError):
                GATES["dex_type_descriptors"](malformed)


class ApkGateTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "test.apk"
        self.verify = GATES["verify_apk"]
        roots = patch.dict(self.verify.__globals__, ROOT=self.root)
        roots.start()
        self.addCleanup(roots.stop)
        self.entries = {}
        pins = {}
        for profile, source in (("studio", "app/src/main"), ("codex-full", "app-codex/src/full")):
            shims = ["codex", "proot-launch", "termux-open", "termux-open-url", "xdg-open"]
            if profile == "studio":
                shims.append("agy")
            files = {"assets/shims/" + s: b"#!/system/bin/sh\n# " + s.encode() for s in shims}
            files.update({"assets/bootstrap-aarch64.zip": b"bootstrap", "assets/cacert.pem": b"cert"})
            for lib in ("libproot.so", "libproot-loader.so", "libandroid-shmem.so", "libtalloc.so"):
                files["lib/arm64-v8a/" + lib] = lib.encode()
            for name, content in files.items():
                staged = self.root / source / name.replace("lib/", "jniLibs/", 1)
                staged.parent.mkdir(parents=True, exist_ok=True)
                staged.write_bytes(content)
                if name in GATES["PINS"]:
                    pins[GATES["PINS"][name]] = hashlib.sha256(content).hexdigest()
            files["lib/arm64-v8a/libtermux.so"] = b"terminal"
            files["lib/arm64-v8a/" + GRAPHICS] = b"graphics"
            self.entries[profile] = files
        (self.root / "config").mkdir()
        (self.root / "config/upstream-assets.lock.env").write_text(
            "".join(f"{k}={v}\n" for k, v in pins.items()), encoding="utf-8")
        self.entries["codex-remote"] = {f"lib/{abi}/{GRAPHICS}": b"graphics" for abi in ("arm64-v8a", "x86_64")}

    def build(self, profile, *, extra=None, omit=(), compressed=None, variant=None, app_id=None,
              package=None, target=None, permissions=(DATA_SYNC,), misaligned=None):
        app, sdk, release = PACKAGES[profile]
        metadata = {"variantName": release if variant is None else variant, "applicationId": app_id or app,
                    "elements": [{"outputFile": self.path.name, "versionCode": 2, "versionName": "1.0.0"}]}
        self.path.with_name("output-metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
        files = {
            **self.entries[profile],
            "AndroidManifest.xml": manifest(package or app, target or sdk, permissions, utf8=profile != "studio"),
            "classes.dex": dex("Lexample/Host;", noise=("Lio/evanescia/agydroid/core/acp/NotAType;",)),
            **(extra or {}),
        }
        with zipfile.ZipFile(self.path, "w") as apk:
            for name, data in files.items():
                if name not in omit:
                    method = zipfile.ZIP_DEFLATED if name == compressed else zipfile.ZIP_STORED
                    info = zipfile.ZipInfo(name)
                    if profile == "codex-remote" and name.startswith("lib/") and name.endswith(".so"):
                        offset = apk.fp.tell() + 30 + len(name.encode("utf-8"))
                        padding = (-offset) % 16384
                        if name == misaligned:
                            padding += 1
                        if 0 < padding < 4:
                            padding += 16384
                        if padding:
                            info.extra = struct.pack("<HH", 0xCAFE, padding - 4) + bytes(padding - 4)
                    apk.writestr(info, data, compress_type=method)

    def test_remote_rejects_misaligned_library_data_in_each_abi(self):
        for name in self.entries["codex-remote"]:
            with self.subTest(name=name):
                self.build("codex-remote", misaligned=name)
                with self.assertRaisesRegex(ValueError, "not 16 KB aligned"):
                    self.verify(self.path, profile="codex-remote")

    def test_valid_apks_and_optional_baselines(self):
        for profile in PACKAGES:
            with self.subTest(profile=profile):
                self.build(profile)
                self.verify(self.path, "1.0.0", profile)
                self.build(profile, extra={"assets/dexopt/baseline.prof": b"x", "assets/dexopt/baseline.profm": b"y"})
                self.verify(self.path, profile=profile)

    def test_manifest_identity_and_metadata_are_independently_required(self):
        for profile in PACKAGES:
            for kwargs, reason in (({"app_id": "wrong.app"}, "applicationId"),
                                   ({"package": "wrong.app"}, "package="),
                                   ({"target": 34}, "targetSdkVersion"),
                                   ({"omit": ["AndroidManifest.xml"]}, "missing AndroidManifest"),
                                   ({"omit": ["classes.dex"]}, "Missing classes.dex")):
                with self.subTest(profile=profile, kwargs=kwargs):
                    self.build(profile, **kwargs)
                    with self.assertRaisesRegex(ValueError, reason):
                        self.verify(self.path, profile=profile)

    def test_remote_requires_data_sync_without_storage_or_special_use(self):
        for permission in ("READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "FOREGROUND_SERVICE_SPECIAL_USE"):
            with self.subTest(permission=permission):
                self.build("codex-remote", permissions=(DATA_SYNC, "android.permission." + permission))
                with self.assertRaisesRegex(ValueError, permission):
                    self.verify(self.path, profile="codex-remote")
        self.build("codex-remote", permissions=())
        with self.assertRaisesRegex(ValueError, "FOREGROUND_SERVICE_DATA_SYNC"):
            self.verify(self.path, profile="codex-remote")

    def test_studio_and_full_have_exact_independent_staged_inputs(self):
        for profile in ("studio", "codex-full"):
            for name in self.entries[profile]:
                with self.subTest(profile=profile, missing=name):
                    self.build(profile, omit=[name])
                    with self.assertRaisesRegex(ValueError, "inventory"):
                        self.verify(self.path, profile=profile)
            for name in ("assets/cacert.pem", "assets/shims/termux-open", "lib/arm64-v8a/libproot-loader.so"):
                with self.subTest(profile=profile, changed=name):
                    self.build(profile, extra={name: b"changed"})
                    with self.assertRaisesRegex(ValueError, "staged input"):
                        self.verify(self.path, profile=profile)
        self.build("codex-full", extra={"assets/shims/agy": b"#!/system/bin/sh\n"})
        with self.assertRaisesRegex(ValueError, "assets/shims/agy"):
            self.verify(self.path, profile="codex-full")
        for name in ("assets/shims/agy", "assets/shims/codex"):
            self.build("studio", extra={name: b"\x7fELF"})
            with self.assertRaisesRegex(ValueError, "shell wrapper"):
                self.verify(self.path)

        # If both the APK and staged input change, the independent lock must still catch the change.
        for name in GATES["PINS"]:
            with self.subTest(pin=name):
                staged = self.root / "app-codex/src/full" / name.replace("lib/", "jniLibs/", 1)
                staged.write_bytes(b"tampered")
                self.build("codex-full", extra={name: b"tampered"})
                with self.assertRaisesRegex(ValueError, "pinned SHA-256"):
                    self.verify(self.path, profile="codex-full")
                staged.write_bytes(self.entries["codex-full"][name])

    def test_rejects_proprietary_clis_outside_the_runtime_inventory(self):
        for profile in PACKAGES:
            for name in ("AGY", "antigravity", "codex", "codex-code-mode-host"):
                with self.subTest(profile=profile, name=name):
                    self.build(profile, extra={"res/raw/" + name: b"\x7fELF"})
                    with self.assertRaisesRegex(ValueError, "binary"):
                        self.verify(self.path, profile=profile)

    def test_remote_rejects_local_assets_libraries_and_missing_or_compressed_abis(self):
        for name in ("assets/bootstrap-aarch64.zip", "assets/cacert.pem", "assets/shims/codex", "assets/shims/agy",
                     "lib/x86/libproot.so", "lib/x86_64/libtermux.so", "lib/arm64-v8a/libproot-loader.so",
                     "lib/arm64-v8a/libtalloc.so", "lib/armeabi-v7a/libandroid-shmem.so", "lib/x86/libunknown.so"):
            with self.subTest(name=name):
                self.build("codex-remote", extra={name: b"x"})
                with self.assertRaisesRegex(ValueError, "inventory"):
                    self.verify(self.path, profile="codex-remote")
        for name in self.entries["codex-remote"]:
            with self.subTest(name=name):
                self.build("codex-remote", omit=[name])
                with self.assertRaisesRegex(ValueError, "missing graphics"):
                    self.verify(self.path, profile="codex-remote")
                self.build("codex-remote", compressed=name)
                with self.assertRaisesRegex(ValueError, "uncompressed"):
                    self.verify(self.path, profile="codex-remote")

    def test_remote_size_boundary_only_applies_to_release(self):
        self.build("codex-remote", extra={"padding": b""})
        padding = 15 * 1024 * 1024 - self.path.stat().st_size
        for variant, delta in (("remoteRelease", -1), ("remoteRelease", 0), ("remoteRelease", 1), ("remoteDebug", 1)):
            with self.subTest(variant=variant, delta=delta):
                self.build("codex-remote", variant=variant, extra={"padding": bytes(padding + delta)})
                self.assertEqual(15 * 1024 * 1024 + delta, self.path.stat().st_size)
                if variant == "remoteRelease" and delta >= 0:
                    with self.assertRaisesRegex(ValueError, "15 MiB"):
                        self.verify(self.path, profile="codex-remote")
                else:
                    self.verify(self.path, profile="codex-remote")
        self.build("codex-remote", variant="")
        with self.assertRaisesRegex(ValueError, "variantName"):
            self.verify(self.path, profile="codex-remote")

    def test_remote_debug_is_not_exempt_from_isolation_checks(self):
        for args, reason in (({"target": 28}, "targetSdkVersion"),
                             ({"extra": {"assets/cacert.pem": b"certificate"}}, "inventory"),
                             ({"compressed": "lib/x86_64/" + GRAPHICS}, "uncompressed"),
                             ({"extra": {"classes2.dex": dex("Lcom/termux/terminal/JNI;")}}, "forbidden DEX")):
            with self.subTest(reason=reason):
                self.build("codex-remote", variant="remoteDebug", **args)
                with self.assertRaisesRegex(ValueError, reason):
                    self.verify(self.path, profile="codex-remote")

    def test_forbidden_types_in_secondary_dex_and_array_descriptors(self):
        forbidden = [ACP, RUNTIME + "AcpSessionController", RUNTIME + "AgyBinaryManager$Nested",
                     RUNTIME + "AgyAuthManager", RUNTIME + "RuntimeEnvManager"]
        for profile in ("codex-full", "codex-remote"):
            if profile == "codex-remote":
                forbidden += [RUNTIME + "ProotCommandBuilder", RUNTIME + "BootstrapInstaller",
                              RUNTIME + "codex.CodexRuntimeInstaller", "com.termux.terminal.JNI",
                              "io.evanescia.agydroid.feature.terminal.TerminalScreenKt"]
            for cls in forbidden:
                with self.subTest(profile=profile, cls=cls):
                    descriptor = "L" + cls.replace(".", "/") + ";"
                    self.build(profile, extra={"classes12.dex": dex("[[" + descriptor)})
                    with self.assertRaisesRegex(ValueError, "forbidden DEX type in classes12.dex"):
                        self.verify(self.path, profile=profile)


class ReleaseGatesTest(unittest.TestCase):
    def test_mapping_requires_unchanged_models_and_serializers_in_every_module(self):
        for profile in PACKAGES:
            for agent_model in (False, True):
                with self.subTest(profile=profile, agent_model=agent_model):
                    self.check_mapping(profile, agent_model)

    def check_mapping(self, profile, agent_model):
        verify = GATES["verify_mapping"]
        names = {
            "moe.shizuku.server.IShizukuService$Stub", "rikka.shizuku.Shizuku",
            "io.evanescia.agydroid.core.device.service.AgyAccessibilityService",
            "io.evanescia.agydroid.core.device.driver.ShizukuShellUserService",
            "io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper",
            "io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper",
            "io.evanescia.agydroid.core.runtime.ThirdPartyProtocol",
        }
        modules = ["codex-rpc", "mcp-host", "runtime-base"]
        if profile != "codex-remote":
            names.update({"com.termux.terminal.JNI", RUNTIME + "SourceTrustLevel"})
            modules.append("runtime")
        if profile == "studio":
            modules += ["acp", "runtime-agy"]
        if agent_model:
            modules.append("agent-api")
        with tempfile.TemporaryDirectory() as directory, patch.dict(verify.__globals__, ROOT=Path(directory)):
            root = Path(directory)
            mapping = root / "mapping.txt"
            models = set()
            agent_dir = root / "core/agent-api/build/tmp/kotlin-classes/release"
            agent_dir.mkdir(parents=True)
            for module in modules:
                classes = root / "core" / module / "build/tmp/kotlin-classes/release"
                package = "fixture." + module.replace("-", "_")
                model = package + ".Outer$Model"
                serializer = model + "$$serializer"
                compiled = classes / (serializer.replace(".", "/") + ".class")
                compiled.parent.mkdir(parents=True)
                compiled.touch()
                models.update((model, serializer))

            def write_mapping(changed=None, renamed=False):
                entries = {name: name for name in names | models}
                if changed:
                    if renamed:
                        entries[changed] = "a.b"
                    else:
                        del entries[changed]
                mapping.write_text("".join(f"{src} -> {dst}:\n" for src, dst in entries.items()), encoding="utf-8")

            write_mapping()
            verify(mapping, profile)
            for name in sorted(names | models):
                for renamed in (False, True):
                    with self.subTest(profile=profile, name=name, renamed=renamed):
                        write_mapping(name, renamed)
                        with self.assertRaises(ValueError) as error:
                            verify(mapping, profile)
                        self.assertIn(name, str(error.exception))
            forbidden = [] if profile == "studio" else [ACP, RUNTIME + "AgyBinaryManager"]
            if profile == "codex-remote":
                forbidden += ["com.termux.terminal.JNI", "io.evanescia.agydroid.feature.terminal.Screen",
                              RUNTIME + "SourceTrustLevel", RUNTIME + "BootstrapInstaller",
                              RUNTIME + "ProotCommandBuilder", RUNTIME + "codex.CodexRuntimeInstaller"]
            for cls in forbidden:
                for leak in (f"{cls} -> z:\n", f"    1:2:void {cls}.call():3:4 -> a\n"):
                    with self.subTest(profile=profile, leak=leak):
                        write_mapping()
                        with mapping.open("a", encoding="utf-8") as out:
                            out.write(leak)
                        with self.assertRaisesRegex(ValueError, "forbidden R8"):
                            verify(mapping, profile)

            write_mapping()
            agent_dir.rename(root / "missing")
            with self.assertRaisesRegex(ValueError, "agent-api"):
                verify(mapping, profile)
            (root / "missing").rename(agent_dir)
            next((root / "core/codex-rpc").rglob("*$$serializer.class")).unlink()
            with self.assertRaisesRegex(ValueError, "No compiled serializers"):
                verify(mapping, profile)

    def test_tracked_files(self):
        check = GATES["verify_tracked_files"]
        allowed = (b"app/src/main/assets/shims/agy\0config/upstream-assets.lock.env\0"
                   b"app/src/main/assets/shims/codex\0"
                   b"app/src/main/jniLibs/arm64-v8a/.gitkeep\0.env.example\0")
        check(allowed)
        for shim in ("codex", "proot-launch", "termux-open", "termux-open-url", "xdg-open"):
            check(f"app-codex/src/full/assets/shims/{shim}\0".encode())
        check(b"app-codex/src/full/jniLibs/arm64-v8a/.gitkeep\0")
        for filename in ("shims/agy", "agy", "bin/agy", "codex", "bin/codex", "codex-code-mode-host",
                         "bin/codex-code-mode-host", "bootstrap-aarch64.zip", "cacert.pem"):
            with self.subTest(filename=filename), self.assertRaises(ValueError):
                check(f"app-codex/src/full/assets/{filename}\0".encode())
        for filename in ("remote/assets/shims/codex", "remote/assets/.gitkeep", "remote/assets/foo\nbar",
                         "full/jniLibs/arm64-v8a/libproot.so", "remote/jniLibs/x86_64/X.SO", "main/jnilibs/x.so"):
            with self.subTest(filename=filename), self.assertRaises(ValueError):
                check(f"app-codex/src/{filename}\0".encode())
        for path in ("implementation_plan.md", "local.properties", "sub/release.JKS", "sub/a.keystore",
                     "signing/b.p12", "a\nb.pfx", "app/src/main/assets/agy", "app/src/main/assets/bin/agy",
                     "app/src/main/assets/codex", "app/src/main/assets/bin/codex",
                     "app/src/main/assets/codex-code-mode-host", "app/src/main/assets/bin/codex-code-mode-host",
                     "test.SHA256", "test.key", "test.pkcs12", "test.p8", ".env", "sub/.env.local",
                     "keystore.properties", "signing.properties", "dist/output.apk", "release-artifacts/out",
                     "app/src/main/assets/bootstrap-aarch64.zip", "app/src/main/assets/cacert.pem",
                     "app/src/main/jniLibs/arm64-v8a/libproot.so"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                check(allowed + path.encode() + b"\0")
        for invalid in (b"", b"partial output"):
            with self.assertRaises(ValueError):
                check(invalid)

    def test_apk_codex_wrapper_and_unexpected_cli_paths(self):
        self.assertIn("assets/shims/codex", GATES["ASSETS"])
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "test.apk"
            path.with_name("output-metadata.json").write_text(json.dumps({"elements": [
                {"outputFile": path.name, "versionCode": 2, "versionName": "1.0"},
            ]}), encoding="utf-8")
            for extra in (None, "codex", "res/raw/CODEX", "misc/bin/codex-code-mode-host"):
                with self.subTest(extra=extra):
                    with zipfile.ZipFile(path, "w") as apk:
                        for name in GATES["ASSETS"] | GATES["LIBS"]:
                            bad_wrapper = not extra and name == "assets/shims/codex"
                            apk.writestr(name, b"\x7fELF" if bad_wrapper else b"#!/system/bin/sh\n")
                        if extra:
                            apk.writestr(extra, b"\x7fELF")
                    reason = "unexpected Codex binary" if extra else "codex must be the terminal shell wrapper"
                    with self.assertRaisesRegex(ValueError, reason):
                        GATES["verify_apk"](path)

    def test_version_must_match_the_specific_apk(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "app-release.apk"
            metadata = apk.with_name("output-metadata.json")
            entry = {"outputFile": apk.name, "versionCode": 2, "versionName": "1.0.0"}
            other = dict(entry, outputFile="app-debug.apk")

            def verify(elements, expected="1.0.0"):
                metadata.write_text(json.dumps({"elements": elements}), encoding="utf-8")
                GATES["verify_version"](apk, expected)

            verify([other, entry])
            verify([dict(entry, versionCode=3)], None)
            for elements in ([other], [entry, entry], [other, dict(entry, versionName="1.0.1")]):
                with self.subTest(elements=elements), self.assertRaises(ValueError):
                    verify(elements)
            for code in (None, -1, 0, 1, True, 2.0, "2"):
                with self.subTest(code=code), self.assertRaisesRegex(ValueError, "versionCode"):
                    verify([dict(entry, versionCode=code)])
            with self.assertRaisesRegex(ValueError, "versionName"):
                verify([entry], "v1.0.0")
            with self.assertRaisesRegex(ValueError, "versionName"):
                verify([dict(entry, versionName="")], None)
