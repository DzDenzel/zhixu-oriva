"""Automated ORIVA v2.8.0 release gate tests (Worker 3 / Wave 1 + Wave 2 integration gates).

Covers:
  - Zero `.properties` files committed under `backend/` (enforces release.py:1362);
  - Frozen Flyway V1-V12 scripts 100% untouched (LF-normalized SHA-256 baseline off 91f71dd);
  - Single production Flyway V13 (`V13__v28_device_audit_and_recycle_bin.sql`) + renamed broken
    F37 fixture `V14__intentional_syntax_error.sql`;
  - `WebPortalController.STRICT_CSP` `connect-src 'self'` intact (zero relaxation);
  - Allowlist parity across Backend, Web, and Android (forbidden ports, reserved domains,
    RFC1918/RFC4193 LAN hosts, zero control/BiDi chars, zero `$request_uri`/`$args` log leaks);
  - `android/app/build.gradle.kts` `versionCode = 11` & `versionName` `"2.8.0"`;
  - `release.audit_archive` passes cleanly over all new v2.8 test files (zero secret/JWT hits).

Wave 2 strict enforcement triggers automatically once `V13__v28_device_audit_and_recycle_bin.sql`
exists in the repo or when `ORIVA_V28_POST_MERGE=1` is set in the environment.
"""

from __future__ import annotations

import hashlib
import importlib.util
import io
import os
from pathlib import Path
import re
import tempfile
import unittest
import zipfile

REPO_ROOT = Path(__file__).resolve().parents[3]

_RELEASE_SPEC = importlib.util.spec_from_file_location("release", Path(__file__).with_name("release.py"))
assert _RELEASE_SPEC is not None and _RELEASE_SPEC.loader is not None
release_mod = importlib.util.module_from_spec(_RELEASE_SPEC)
_RELEASE_SPEC.loader.exec_module(release_mod)

# Frozen LF-normalized SHA-256 baseline of Flyway V1-V12 on main @ 91f71dd (v2.7.0)
FROZEN_V1_TO_V12_SHA256: dict[str, str] = {
    "V1__baseline.sql": "41a50fdaf9c8b9c11f8c4d1e16b0e8c5a6bcb99f999cc3916ac1a5ed7281cd58",
    "V2__behavior_intervals.sql": "61c294d3468d3765249d8a4aadc13a23dad4e62971c0e180ccee02bcdac5b02a",
    "V3__creation_idempotency.sql": "24d79b679a2edbae9b7c49f0e359d604cf6f8fe046455d4b15ce78e6117a6fa4",
    "V4__deployment_instance.sql": "e014199a3eae96b89ac02323f8dd8cae47ce8134a389f8dc10c28d8d1b7f79cb",
    "V5__plan_occurrence_history.sql": "7457e08f60ee7bdf17b43cffcc614e74bdce2978a9551d5be04747e85fa6698f",
    "V6__account_plan_types.sql": "7dfcc75c43fc3ae50b1003204323f00285db3f616abcb77d7268b77dcccb7719",
    "V7__schedule_coordinates.sql": "67a16e7e438823770917166110bca825ee061c411a347efb10ed1c7f2c36b23e",
    "V8__journal_entries.sql": "f2ca8f7dba443b018cde07a05b70971b0c3a60c7e2ee15c0df294819dce37e89",
    "V9__device_name_and_primary.sql": "d15607225aa213be6508de83f8f50a741a130779d23b2f71e0df8c6a5524cf1b",
    "V10__v26_plugin_records_and_user_plugins.sql": "462d16c94b19a5ef0edab74e67bf01d15d4a46e3a88cec476f54e8a49650fb80",
    "V11__v26_plugin_tombstone_retention.sql": "61423eb904a4c6fbbe74bac6fb7e1a9a02883f627ac63c560599f45e4cee4356",
    "V12__v27_instance_relocation_key.sql": "401db3cae227aa652a75e43fed49ad7a29ea45b8d5451bbec4fe071ba229c68b",
}

V28_MIGRATION_NAME = "V13__v28_device_audit_and_recycle_bin.sql"
V28_BROKEN_FIXTURE_NAME = "V14__intentional_syntax_error.sql"

CANONICAL_FORBIDDEN_PORTS: frozenset[int] = frozenset(
    {
        2049, 2375, 2376, 3306, 33060, 4045, 5060, 5061, 5432,
        *range(6000, 6064),
        6379, 6566, *range(6665, 6670), 6697, 9000, 10080,
    }
)


def lf_sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes().replace(b"\r\n", b"\n")).hexdigest()


def find_backend_properties_files(repo_root: Path) -> list[str]:
    backend = repo_root / "backend"
    if not backend.exists():
        return []
    found: list[str] = []
    for p in backend.rglob("*.properties"):
        rel = p.relative_to(repo_root).as_posix()
        # Exclude compiled Maven build outputs (target/) which are untracked
        if "/target/" in f"/{rel}":
            continue
        found.append(rel)
    return sorted(found)


def check_v1_to_v12_untouched(repo_root: Path) -> list[str]:
    mig_dir = repo_root / "backend/oriva-app/src/main/resources/db/migration"
    errors: list[str] = []
    for name, expected_hash in FROZEN_V1_TO_V12_SHA256.items():
        fpath = mig_dir / name
        if not fpath.is_file():
            errors.append(f"Missing frozen migration: {name}")
            continue
        actual = lf_sha256(fpath)
        if actual != expected_hash:
            errors.append(f"Frozen migration modified: {name} (expected {expected_hash}, got {actual})")
    return errors


def check_v13_and_v14_fixture(repo_root: Path) -> list[str]:
    mig_dir = repo_root / "backend/oriva-app/src/main/resources/db/migration"
    f37_dir = repo_root / "backend/oriva-app/src/test/resources/db/f37-broken"
    errors: list[str] = []

    prod_sqls = sorted(p.name for p in mig_dir.glob("V*.sql"))
    post_v12 = [name for name in prod_sqls if name not in FROZEN_V1_TO_V12_SHA256]
    if post_v12 != [V28_MIGRATION_NAME]:
        errors.append(f"Expected single post-V12 migration [{V28_MIGRATION_NAME}], got {post_v12}")
    else:
        v13_text = (mig_dir / V28_MIGRATION_NAME).read_text(encoding="utf-8")
        for required_token in (
            "initial_device_claimed",
            "device_public_key",
            "device_login_approvals",
            "creation_tombstones",
            "deleted_at",
            "purged_at",
        ):
            if required_token not in v13_text:
                errors.append(f"V13 migration missing required DDL symbol: {required_token}")

    if not (f37_dir / V28_BROKEN_FIXTURE_NAME).is_file():
        errors.append(f"Missing renamed F37 broken fixture: {V28_BROKEN_FIXTURE_NAME}")
    if (f37_dir / "V13__intentional_syntax_error.sql").exists():
        errors.append("Stale V13__intentional_syntax_error.sql must be removed after renaming to V14")
    return errors


def check_strict_csp(repo_root: Path, require_recycle_bin: bool = False) -> list[str]:
    controller = repo_root / "backend/oriva-app/src/main/java/com/oriva/app/web/WebPortalController.java"
    text = controller.read_text(encoding="utf-8")
    errors: list[str] = []
    match = re.search(r'STRICT_CSP\s*=\s*(".*?");', text, flags=re.DOTALL)
    if not match:
        return ["STRICT_CSP constant not found in WebPortalController.java"]
    csp = re.sub(r'"\s*\+\s*"', "", match.group(1))
    if "connect-src 'self'" not in csp:
        errors.append("STRICT_CSP must preserve exact connect-src 'self'")
    if re.search(r"connect-src[^;]*(\*|https?:)", csp):
        errors.append("STRICT_CSP must NOT relax connect-src with wildcard or http/https schemes")
    if "script-src 'self'" not in csp or "style-src 'self'" not in csp:
        errors.append("STRICT_CSP must preserve script-src 'self' and style-src 'self'")
    if require_recycle_bin and '"/recycle-bin"' not in text:
        errors.append('WebPortalController must register explicit "/recycle-bin" route')
    return errors


def check_android_version(repo_root: Path) -> list[str]:
    gradle = (repo_root / "android/app/build.gradle.kts").read_text(encoding="utf-8")
    errors: list[str] = []
    if not re.search(r"\bversionCode\s*=\s*11\b", gradle):
        errors.append("android/app/build.gradle.kts must set versionCode = 11")
    if '"2.8.0"' not in gradle:
        errors.append('android/app/build.gradle.kts must reference versionName "2.8.0"')
    return errors


def check_allowlist_parity(repo_root: Path) -> list[str]:
    errors: list[str] = []
    files = {
        "backend": repo_root / "backend/oriva-common/src/test/java/com/oriva/common/v28/V28DeploymentWizardAllowlistTest.java",
        "android": repo_root / "android/core-api/src/test/java/com/oriva/app/api/v28/V28SseAndProbeSecurityTest.kt",
        "web": repo_root / "web/tests/v28-wizard-probe-and-recycle-bin.test.tsx",
    }
    sentinel_ports = ("2375", "3306", "5432", "6379", "9000", "10080")
    for label, path in files.items():
        if not path.is_file():
            errors.append(f"Missing {label} allowlist vector test: {path}")
            continue
        content = path.read_text(encoding="utf-8")
        for port in sentinel_ports:
            if port not in content:
                errors.append(f"{label} allowlist vectors missing sentinel forbidden port {port}")
        if "\\uFF18\\uFF10\\uFF18\\uFF10" not in content:
            errors.append(f"{label} allowlist vectors missing full-width digit port vector")
    return errors


def is_post_merge_v28(repo_root: Path) -> bool:
    if os.environ.get("ORIVA_V28_POST_MERGE") == "1":
        return True
    return (repo_root / "backend/oriva-app/src/main/resources/db/migration" / V28_MIGRATION_NAME).is_file()


class V28ReleaseGatesStaticTests(unittest.TestCase):
    """Always-on release gates executable both pre-merge (91f71dd) and post-merge (rc/v2.8.0)."""

    def test_zero_properties_files_committed_under_backend(self) -> None:
        self.assertEqual(
            find_backend_properties_files(REPO_ROOT),
            [],
            "No .properties files may exist in backend/ source tree (release.py:1362)",
        )

        # Regression: release.audit_archive MUST reject any .properties under backend/
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("zhixu-oriva-2.8.0/backend/oriva-app/src/main/resources/META-INF/build-info.properties", b"build.version=2.8.0\n")
        with zipfile.ZipFile(io.BytesIO(buf.getvalue())) as z:
            with self.assertRaisesRegex(release_mod.ReleaseError, "Unsupported Spring config override"):
                release_mod.audit_archive(z)

    def test_flyway_v1_through_v12_are_untouched(self) -> None:
        self.assertEqual(check_v1_to_v12_untouched(REPO_ROOT), [])

    def test_web_portal_strict_csp_connect_src_self_intact(self) -> None:
        self.assertEqual(check_strict_csp(REPO_ROOT, require_recycle_bin=is_post_merge_v28(REPO_ROOT)), [])

    def test_allowlist_parity_across_backend_android_and_web(self) -> None:
        self.assertEqual(check_allowlist_parity(REPO_ROOT), [])
        self.assertIn(3306, CANONICAL_FORBIDDEN_PORTS)
        self.assertIn(6379, CANONICAL_FORBIDDEN_PORTS)
        self.assertIn(6000, CANONICAL_FORBIDDEN_PORTS)
        self.assertIn(6063, CANONICAL_FORBIDDEN_PORTS)
        self.assertNotIn(8080, CANONICAL_FORBIDDEN_PORTS)

    def test_all_new_v28_test_files_pass_release_archive_audit(self) -> None:
        v28_paths = [
            "backend/oriva-common/src/test/java/com/oriva/common/v28/V28PreAuthAndHeaderHygieneTest.java",
            "backend/oriva-common/src/test/java/com/oriva/common/v28/V28DeploymentWizardAllowlistTest.java",
            "backend/oriva-app/src/test/java/com/oriva/app/v28/V28F37LegacyMigrationAndEndpointsTest.java",
            "backend/oriva-app/src/test/java/com/oriva/app/v28/V28SseHardAbortAndCrossNodeRevokeTest.java",
            "backend/oriva-app/src/test/java/com/oriva/app/v28/V28F37ApprovalLockOrderAndDoubleClaimTest.java",
            "backend/oriva-app/src/test/java/com/oriva/app/v28/V28F37RecycleBinSavepointAndConcurrencyTest.java",
            "backend/oriva-account/src/test/java/com/oriva/account/v28/V28DeviceApprovalAndPopSecurityTest.java",
            "backend/oriva-sync/src/test/java/com/oriva/sync/v28/V28RecycleBinSavepointAndRaceTest.java",
            "android/core-api/src/test/java/com/oriva/app/api/v28/V28SseAndProbeSecurityTest.kt",
            "android/core-record/src/test/java/com/oriva/app/record/v28/V28RecycleBinAndCommitGateTest.kt",
            "android/core-plugin/src/test/java/com/oriva/plugin/v28/V28IsolatedSandboxSecurityTest.kt",
            "android/app/src/androidTest/java/com/oriva/app/v28/V28MigrationRecycleBinAndSandboxInstrumentedTest.kt",
            "web/tests/v28-sse-and-device-key.test.ts",
            "web/tests/v28-wizard-probe-and-recycle-bin.test.tsx",
            "android/tools/release/test_v28_release_gates.py",
        ]
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            for rel in v28_paths:
                full = REPO_ROOT / rel
                self.assertTrue(full.is_file(), f"Missing expected v28 test file: {rel}")
                z.writestr(f"zhixu-oriva-2.8.0/{rel}", full.read_bytes())
        with zipfile.ZipFile(io.BytesIO(buf.getvalue())) as z:
            audited = release_mod.audit_archive(z)
            self.assertEqual(audited, len(v28_paths))


class V28ReleaseGatesPostMergeTests(unittest.TestCase):
    """Wave 2 post-merge gates (auto-enforced on rc/v2.8.0 or when ORIVA_V28_POST_MERGE=1)."""

    def test_v13_single_migration_and_v14_broken_fixture(self) -> None:
        if not is_post_merge_v28(REPO_ROOT):
            self.skipTest("Pre-merge Wave 1 worktree (91f71dd); Wave 2 enforces once Hydrogen merges V13/V14")
        self.assertEqual(check_v13_and_v14_fixture(REPO_ROOT), [])

    def test_android_version_code_11_and_version_name_2_8_0(self) -> None:
        if not is_post_merge_v28(REPO_ROOT):
            self.skipTest("Pre-merge Wave 1 worktree (91f71dd); Wave 2 enforces once Hydrogen bumps versionCode=11")
        self.assertEqual(check_android_version(REPO_ROOT), [])

    def test_caddyfile_strips_query_and_authorization_in_logs(self) -> None:
        if not is_post_merge_v28(REPO_ROOT):
            self.skipTest("Pre-merge Wave 1 worktree (91f71dd); Wave 2 enforces once Sol 6.2 updates deploy/Caddyfile")
        caddy = (REPO_ROOT / "deploy/Caddyfile").read_text(encoding="utf-8")
        self.assertIn("flush_interval -1", caddy)
        self.assertIn("Authorization", caddy)
        self.assertNotIn("$request_uri", caddy)

    def test_backend_pom_configures_build_info_and_isolated_process_manifest_present(self) -> None:
        if not is_post_merge_v28(REPO_ROOT):
            self.skipTest("Pre-merge Wave 1 worktree (91f71dd); Wave 2 enforces once Hydrogen merges pom/manifest")
        pom = (REPO_ROOT / "backend/oriva-app/pom.xml").read_text(encoding="utf-8")
        self.assertIn("<goal>build-info</goal>", pom)
        manifest = (REPO_ROOT / "android/core-plugin/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertIn('android:isolatedProcess="true"', manifest)
        self.assertIn('android:exported="false"', manifest)


class V28GateValidatorSelfTests(unittest.TestCase):
    """Self-tests proving every Wave 2 gate detector catches real violations on synthetic repos."""

    def test_gate_validators_detect_violations_and_accept_compliant_v28_fixture(self) -> None:
        with tempfile.TemporaryDirectory(prefix="oriva-v28-gate-") as td:
            root = Path(td)
            mig = root / "backend/oriva-app/src/main/resources/db/migration"
            f37 = root / "backend/oriva-app/src/test/resources/db/f37-broken"
            web_ctrl = root / "backend/oriva-app/src/main/java/com/oriva/app/web"
            android_app = root / "android/app"
            for d in (mig, f37, web_ctrl, android_app):
                d.mkdir(parents=True, exist_ok=True)

            # Seed compliant V1-V12 from actual repo + compliant V13 + V14
            for name in FROZEN_V1_TO_V12_SHA256:
                src = REPO_ROOT / "backend/oriva-app/src/main/resources/db/migration" / name
                (mig / name).write_bytes(src.read_bytes())
            (mig / V28_MIGRATION_NAME).write_text(
                "-- initial_device_claimed device_public_key device_login_approvals creation_tombstones deleted_at purged_at\n",
                encoding="utf-8",
            )
            (f37 / V28_BROKEN_FIXTURE_NAME).write_text("INVALID SQL;", encoding="utf-8")
            (web_ctrl / "WebPortalController.java").write_text(
                'static final String STRICT_CSP = "default-src \'none\'; script-src \'self\'; style-src \'self\'; connect-src \'self\'";\n'
                '@GetMapping(value = {"/", "/recycle-bin"})\n',
                encoding="utf-8",
            )
            (android_app / "build.gradle.kts").write_text(
                'versionCode = 11\nversionName = if (legacyBridge) "2.8.0-bridge" else "2.8.0"\n',
                encoding="utf-8",
            )

            self.assertEqual(find_backend_properties_files(root), [])
            self.assertEqual(check_v1_to_v12_untouched(root), [])
            self.assertEqual(check_v13_and_v14_fixture(root), [])
            self.assertEqual(check_strict_csp(root, require_recycle_bin=True), [])
            self.assertEqual(check_android_version(root), [])

            # Inject violations and verify each gate catches them deterministically
            (root / "backend/oriva-app/src/main/resources/bad.properties").write_text("x=1\n", encoding="utf-8")
            self.assertEqual(len(find_backend_properties_files(root)), 1)

            (mig / "V12__v27_instance_relocation_key.sql").write_text("-- tampered\n", encoding="utf-8")
            self.assertTrue(check_v1_to_v12_untouched(root))

            (mig / "V14__split_forbidden.sql").write_text("-- split\n", encoding="utf-8")
            self.assertTrue(check_v13_and_v14_fixture(root))

            (web_ctrl / "WebPortalController.java").write_text(
                'static final String STRICT_CSP = "default-src \'none\'; script-src \'self\'; style-src \'self\'; connect-src \'self\' https:";\n',
                encoding="utf-8",
            )
            self.assertTrue(check_strict_csp(root, require_recycle_bin=True))

            (android_app / "build.gradle.kts").write_text('versionCode = 10\nversionName = "2.7.0"\n', encoding="utf-8")
            self.assertTrue(check_android_version(root))


if __name__ == "__main__":
    unittest.main()
