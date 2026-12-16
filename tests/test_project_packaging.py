"""软件项目包（``scripts/make_project_packages.py``）的单元测试。

与 ``test_packaging.py`` 一样用 ``importlib`` 按文件路径加载脚本：``scripts/``
没有 ``__init__.py``，它不是包。注意必须先塞进 ``sys.modules`` 再
``exec_module`` —— 脚本里有 ``from __future__ import annotations``，dataclasses
解析字符串注解时会回头查 ``sys.modules[cls.__module__]``。

这里的测试跑在**真实仓库**的入库文件上（``git ls-files``），因为四标准里的
「可复现」「可追溯」本来就是在断言「这个仓库当前这份内容能不能自我解释」，
用假数据测不出真问题。写 zip 的部分一律把 ``DIST_DIR`` 换成 ``_tmp_tests/``。
"""

import importlib.util
import itertools
import os
import re
import shutil
import sys
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

PROJECT_ROOT = Path(__file__).resolve().parent.parent
SCRIPT_PATH = PROJECT_ROOT / "scripts" / "make_project_packages.py"
TEST_TMP_ROOT = PROJECT_ROOT / "_tmp_tests"
_TEMP_COUNTER = itertools.count(1)


def make_temp_dir(tag="proj"):
    path = TEST_TMP_ROOT / ("%s_%d_%d" % (tag, os.getpid(), next(_TEMP_COUNTER)))
    path.mkdir(parents=True, exist_ok=True)
    return path


def drop_temp_dir(path):
    shutil.rmtree(path, ignore_errors=True)
    try:
        TEST_TMP_ROOT.rmdir()
    except OSError:
        pass


def load_module():
    spec = importlib.util.spec_from_file_location("make_project_packages", SCRIPT_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    try:
        spec.loader.exec_module(module)
    except BaseException:
        sys.modules.pop(spec.name, None)
        raise
    return module


packaging = load_module()


class RegistryTestCase(unittest.TestCase):
    """脚本与 sites.py 的注册表必须一一对应。"""

    def test_every_software_project_has_notes(self):
        self.assertEqual(packaging.validate_all(), [])

    def test_notes_cover_exactly_the_registered_projects(self):
        registered = {project.name for project in packaging.SOFTWARE_PROJECTS}
        self.assertEqual(set(packaging.NOTES), registered)

    def test_every_project_has_a_build_command_and_toolchain(self):
        for project in packaging.SOFTWARE_PROJECTS:
            notes = packaging.NOTES[project.name]
            with self.subTest(project=project.name):
                self.assertTrue(notes.build_command.strip())
                self.assertTrue(notes.toolchain)
                self.assertTrue(notes.version_sources)

    def test_build_script_is_registered_in_sites(self):
        for project in packaging.SOFTWARE_PROJECTS:
            with self.subTest(project=project.name):
                self.assertTrue(project.build_script)
                self.assertTrue((PROJECT_ROOT / project.build_script).exists())


class ExclusionRuleTestCase(unittest.TestCase):
    """排除表是「内容最小」的核心，也是最容易误伤源码的地方。"""

    def test_build_artifacts_are_excluded_at_project_root(self):
        self.assertNotEqual(packaging.exclude_reason("target/debug/foo"), "")
        self.assertNotEqual(packaging.exclude_reason("app/build/tmp/x"), "")
        self.assertNotEqual(packaging.exclude_reason("node_modules/pkg/index.js"), "")

    def test_tool_directories_are_excluded_at_any_depth(self):
        self.assertNotEqual(packaging.exclude_reason("deep/a/b/node_modules/x.js"), "")
        self.assertNotEqual(packaging.exclude_reason("a/b/.gradle/cache"), "")

    def test_data_package_in_java_sources_is_kept(self):
        """``com/foo/data/`` 是真源码，不能被当成构建产物排掉。

        这是实际踩过的坑：``data`` 一度按全层级匹配，把 asmr_player 的 55 个
        和 nightread 的 14 个源文件排掉，整个 data 层从包里消失。
        """
        for relative in (
            "app/src/main/java/com/asmr/player/data/local/AppDatabase.kt",
            "app/src/main/java/com/nightread/pixiv/data/Db.kt",
            "app/src/test/java/com/asmr/player/data/prefs/AudioTuningTest.kt",
        ):
            with self.subTest(relative=relative):
                self.assertEqual(packaging.exclude_reason(relative), "")

    def test_shallow_names_are_kept_when_deep_enough(self):
        # 深度判定用的是「目录在 parts[:-1] 里的下标」
        self.assertEqual(packaging.exclude_reason("a/b/data/x"), "")
        self.assertNotEqual(packaging.exclude_reason("data/x"), "")

    def test_credentials_and_secrets_are_excluded(self):
        for relative in (
            "keystore.properties",
            "nightread-release.jks",
            "android.keystore",
            "local.properties",
            ".env",
            "tokens.json",
            "build.log",
        ):
            with self.subTest(relative=relative):
                self.assertNotEqual(packaging.exclude_reason(relative), "")

    def test_keystore_template_is_kept(self):
        """``keystore.properties.example`` 是模板，收包的人要照着填。"""
        self.assertEqual(
            packaging.exclude_reason("src-tauri/gen/android/keystore.properties.example"), ""
        )

    def test_android_generated_project_is_kept(self):
        """``src-tauri/gen/android/`` 是入库的 Android 工程本体，不能按 gen 排除。"""
        self.assertEqual(
            packaging.exclude_reason("src-tauri/gen/android/app/build.gradle.kts"), ""
        )


class StagedProjectTestCase(unittest.TestCase):
    """用真实仓库的入库文件做体检。"""

    @classmethod
    def setUpClass(cls):
        cls.staged = {project.name: packaging.stage(project) for project in packaging.SOFTWARE_PROJECTS}

    def test_all_four_standards_pass(self):
        for name, staged in self.staged.items():
            for label, check in packaging.CHECKS:
                with self.subTest(project=name, standard=label):
                    self.assertEqual(check(staged), [], f"{name} 未通过「{label}」")

    def test_no_source_directory_gets_swallowed(self):
        """排除表不许吃掉源码目录 —— 少了整个包也能过结构断言，只能这样验。"""
        for name, staged in self.staged.items():
            dropped = [
                entry["path"]
                for entry in staged.manifest["excluded"]
                if "/src/" in f"/{entry['path']}"
            ]
            with self.subTest(project=name):
                self.assertEqual(dropped, [])

    def test_data_layer_is_present_when_the_project_has_one(self):
        for name, staged in self.staged.items():
            tracked = packaging.project_tracked_files(name)
            expected = [item for item in tracked if "/data/" in f"/{item}"]
            if not expected:
                continue
            with self.subTest(project=name):
                for relative in expected:
                    self.assertIn(relative, staged.files)

    def test_manifest_records_source_and_toolchain(self):
        for name, staged in self.staged.items():
            manifest = staged.manifest
            with self.subTest(project=name):
                self.assertEqual(manifest["schema"], 1)
                self.assertTrue(manifest["version"])
                self.assertRegex(manifest["source"]["commit"], r"^[0-9a-f]{40}$")
                self.assertTrue(manifest["toolchain"])

    def test_version_comes_from_the_authoritative_file(self):
        by_name = {project.name: project for project in packaging.SOFTWARE_PROJECTS}
        hiwara = self.staged["hiwara"].manifest
        self.assertEqual(hiwara["version"], "0.3.7")
        self.assertEqual(hiwara["versionCode"], "8")
        self.assertEqual(set(hiwara["versionSources"]), {
            "package.json",
            "src-tauri/tauri.conf.json",
            "src-tauri/Cargo.toml",
        })
        asmr = self.staged["asmr_player"].manifest
        self.assertEqual(asmr["version"], "3.5.59")
        self.assertEqual(asmr["versionCode"], "146")
        self.assertEqual(asmr["name"], by_name["asmr_player"].name)
        nightread = self.staged["nightread"].manifest
        self.assertEqual(nightread["version"], "1.0.93")
        self.assertEqual(nightread["versionCode"], "94")

    def test_lock_files_are_present_with_hashes(self):
        for name, staged in self.staged.items():
            with self.subTest(project=name):
                self.assertTrue(staged.manifest["lockFiles"])
                for item in staged.manifest["lockFiles"]:
                    self.assertRegex(item["sha256"], r"^[0-9a-f]{64}$")
                    self.assertIn(item["path"], staged.files)

    def test_restore_steps_explain_what_is_missing(self):
        for name, staged in self.staged.items():
            with self.subTest(project=name):
                self.assertTrue(staged.manifest["restore"])
                self.assertTrue(staged.manifest["absent"])


class SecretScanTestCase(unittest.TestCase):
    """内容扫描容易误报，这里把「该报」和「不该报」都钉住。"""

    def test_pixiv_public_constant_is_not_flagged(self):
        """PixivCrypto.kt 里的 SECRET 是网页端公开常量，任何第三方客户端都用。"""
        staged = packaging.stage(
            next(p for p in packaging.SOFTWARE_PROJECTS if p.name == "nightread")
        )
        problems = packaging.check_no_secrets(staged)
        self.assertEqual(problems, [])

    def test_keystore_template_is_not_flagged(self):
        staged = packaging.stage(
            next(p for p in packaging.SOFTWARE_PROJECTS if p.name == "hiwara")
        )
        self.assertEqual(packaging.check_no_secrets(staged), [])

    def test_private_key_block_would_be_flagged(self):
        sample = "-----BEGIN RSA PRIVATE KEY-----\nMIIE...\n-----END RSA PRIVATE KEY-----"
        hit = [pattern for pattern, _ in packaging.SECRET_PATTERNS if re.search(pattern, sample)]
        self.assertTrue(hit)

    def test_literal_keystore_password_would_be_flagged(self):
        sample = 'storePassword = "hunter2hunter2"'
        hit = [pattern for pattern, _ in packaging.SECRET_PATTERNS if re.search(pattern, sample)]
        self.assertTrue(hit)

    def test_property_lookup_is_not_mistaken_for_a_literal(self):
        sample = 'storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))'
        hit = [pattern for pattern, _ in packaging.SECRET_PATTERNS if re.search(pattern, sample)]
        self.assertEqual(hit, [])


class PackageOutputTestCase(unittest.TestCase):
    """写 zip + 回读校验。"""

    def setUp(self):
        self.dist = make_temp_dir("projout")
        self.patch = patch.object(packaging, "DIST_DIR", self.dist)
        self.patch.start()
        self.addCleanup(self.patch.stop)
        self.project = next(p for p in packaging.SOFTWARE_PROJECTS if p.name == "nightread")
        self.staged = packaging.stage(self.project)

    def tearDown(self):
        drop_temp_dir(self.dist)

    def test_zip_has_one_root_folder_named_after_the_project(self):
        target = packaging.write_zip(self.staged)
        self.assertEqual(target.name, "nightread-1.0.93-src.zip")
        with zipfile.ZipFile(target) as archive:
            names = archive.namelist()
        self.assertTrue(all(name.startswith("nightread/") for name in names))
        self.assertIn("nightread/PACKAGE.json", names)
        self.assertIn("nightread/BUILD.md", names)

    def test_inspect_zip_accepts_its_own_output(self):
        """回读用的根目录名必须和写进去的一致（曾经从 zip 名反推，全量误报）。"""
        target = packaging.write_zip(self.staged)
        count, size, problems = packaging.inspect_zip(target, self.staged.root_name)
        self.assertEqual(problems, [])
        self.assertGreater(count, 0)
        self.assertGreater(size, 0)

    def test_inspect_zip_flags_a_wrong_root_name(self):
        target = packaging.write_zip(self.staged)
        _, _, problems = packaging.inspect_zip(target, "nightread-1.0.93-src")
        self.assertTrue(any("不在同名根文件夹里" in item for item in problems))

    def test_build_doc_renders_with_real_manifest(self):
        doc = packaging.render_build_doc(self.staged)
        self.assertIn("nightread", doc)
        self.assertIn("1.0.93", doc)
        self.assertIn(self.staged.manifest["buildCommand"], doc)
        self.assertIn("敏感信息", doc)


class MainCommandTestCase(unittest.TestCase):

    def test_check_mode_is_clean(self):
        self.assertEqual(packaging.main(["--check"]), 0)

    def test_list_mode_mentions_every_project(self):
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            self.assertEqual(packaging.main(["--list"]), 0)
        output = buffer.getvalue()
        for project in packaging.SOFTWARE_PROJECTS:
            self.assertIn(project.name, output)

    def test_unknown_name_returns_two(self):
        import contextlib
        import io

        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(packaging.main(["no-such-project"]), 2)


if __name__ == "__main__":
    unittest.main()
