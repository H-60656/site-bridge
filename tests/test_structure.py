"""项目结构登记的单元测试：根目录每个目录都得说清它是哪一类。

这条约束的载体是 ``scripts/sites.py`` 的六个登记处（``SITES`` / ``EXTENSIONS`` /
``SOFTWARE_PROJECTS`` / ``SHARED_LIBRARIES`` / ``EXTERNAL_PROJECTS`` / ``INFRA_DIRS``）
与 ``dir_owners()``，执行者是 ``scripts/check_boundary.py`` 的 ``check_projects()``、
``check_imports()`` 与 ``check_methods()``。

分层是这份文件的前提：``SITES`` 里的接口项目是**方法的验证载体**（把直连方法写成
能跑的代码与能回归的测试），``SOFTWARE_PROJECTS`` 里的才是**软件子项目**（真正要
交付的东西），``SHARED_LIBRARIES`` 里的是**共享库**（被多个项目复用的通用件，
不属于框架、不许 import 框架与站点、不进分享包）。方法卡落在
``docs/methods/<站点目录名>.md``，接口项目的 ``method_doc`` 指向它、软件子项目的
``uses_methods`` 消费它 —— 两头都在这儿被断言。

``scripts/`` 不是包（没有 ``__init__.py``），所以这里用 ``importlib`` 按文件路径
加载 —— 与 ``tests/test_packaging.py`` 同一套做法。``check_boundary.py`` 自己写了
``from sites import ...``，所以得先把 ``scripts/`` 放进 ``sys.path``，并按名字登记
``sites`` 到 ``sys.modules``，再加载检查脚本。
"""

import contextlib
import importlib.util
import io
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

PROJECT_ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = PROJECT_ROOT / "scripts"


def load_script(name):
    """按文件路径加载 ``scripts/<name>.py``（加载过一次就复用）。"""
    cached = sys.modules.get(name)
    if cached is not None:
        return cached

    path = SCRIPTS_DIR / ("%s.py" % name)
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    # 先登记再执行：脚本里有 `from __future__ import annotations`，
    # dataclasses 解析字符串注解时会回头查 sys.modules[cls.__module__]。
    sys.modules[spec.name] = module
    try:
        spec.loader.exec_module(module)
    except BaseException:
        sys.modules.pop(spec.name, None)
        raise
    return module


if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

sites = load_script("sites")
boundary = load_script("check_boundary")


def root_dirs():
    """根目录下「算项目」的目录名（与 check_projects 的过滤规则一致）。"""
    names = []
    for path in sorted(PROJECT_ROOT.iterdir()):
        if not path.is_dir():
            continue
        if path.name.startswith(".") or path.name in sites.SKIP_DIRS:
            continue
        names.append(path.name)
    return names


class RegistryTestCase(unittest.TestCase):
    """六个登记处本身要自洽：名字唯一、字段齐全、互不重叠。"""

    def test_every_site_has_the_fields_the_build_tools_need(self):
        self.assertEqual(len(sites.SITES), 5)
        for site in sites.SITES:
            self.assertTrue(site.name)
            self.assertTrue(site.title)
            self.assertEqual(site.directory, site.name)
            self.assertEqual(site.entry, site.name + "/run.py")
            self.assertEqual(site.path, PROJECT_ROOT / site.name)

    def test_software_and_external_projects_declare_what_makes_them_projects(self):
        # 软件子项目：至少一条、名字不重复、摘要非空，且消费的方法卡都登记过。
        self.assertTrue(sites.SOFTWARE_PROJECTS)
        names = [item.name for item in sites.SOFTWARE_PROJECTS]
        self.assertEqual(len(names), len(set(names)))
        for software in sites.SOFTWARE_PROJECTS:
            self.assertTrue(software.title, software.name)
            self.assertTrue(software.summary, software.name)
            # 软件子项目不是接口项目：它没有 run.py，也不该进分享包。
            self.assertNotIn("run.py", software.build_script, software.name)
            # upstream 可以空（本项目自己维护的软件），写了就必须是 URL。
            if software.upstream:
                self.assertTrue(
                    software.upstream.startswith("https://"), software.name
                )
            # 它消费的是方法卡，所以 uses_methods 只能填 SITES 里有的站点名。
            for name in software.uses_methods:
                self.assertIn(name, sites.SITES_BY_NAME, software.name)
            # 每个软件子项目都得说清「它消费的是哪一站的方法」——空着等于没说清
            # 它到底验证过什么，而那一层正是这个项目要交付的东西。
            self.assertTrue(software.uses_methods, software.name)
        # 现有条目，别在改名时悄悄漏掉一个。
        self.assertEqual(set(names), {"hiwara"})

        self.assertEqual(
            [item.name for item in sites.EXTERNAL_PROJECTS],
            ["hiwara-endpoints", "asmr_player", "nightread"],
        )
        external = sites.EXTERNAL_PROJECTS_BY_NAME["hiwara-endpoints"]
        self.assertTrue(external.upstream.startswith("https://"))
        # consumed_by 必须指向本项目里真实存在、且已登记归属的目录
        # （这里是软件子项目 hiwara/，不是接口项目）。
        self.assertIn(external.consumed_by, sites.dir_owners())
        self.assertTrue((PROJECT_ROOT / external.consumed_by).is_dir())

        # 拆出去的 Android 客户端：各有自己的公开远端，且不能再被当成软件子项目。
        for name in ("asmr_player", "nightread"):
            with self.subTest(project=name):
                self.assertNotIn(name, sites.SOFTWARE_PROJECTS_BY_NAME)
                self.assertTrue(
                    sites.EXTERNAL_PROJECTS_BY_NAME[name].upstream.startswith(
                        "https://github.com/H-60656/"
                    )
                )

    def test_shared_libraries_declare_what_makes_them_libraries(self):
        """共享库：名字唯一、摘要非空、说明文件在、且不混进别的登记处。

        共享库是「被多个项目复用的通用件」，它的价值全在边界上：不属于框架、
        不是接口项目、不进分享包。这里把那些「它不该出现的地方」逐条钉住，
        因为混进去的表现是沉默的（分享包里多一个目录、边界检查少一条约束）。
        """
        self.assertTrue(sites.SHARED_LIBRARIES)
        names = [item.name for item in sites.SHARED_LIBRARIES]
        self.assertEqual(len(names), len(set(names)))
        self.assertEqual(sites.SHARED_PACKAGES, tuple(names))
        for library in sites.SHARED_LIBRARIES:
            self.assertTrue(library.title, library.name)
            self.assertTrue(library.summary, library.name)
            self.assertEqual(library.path, PROJECT_ROOT / library.name)
            # 说明文件是它的契约载体（方法卡在哪、分享包怎么办），目录在就得有。
            if (PROJECT_ROOT / library.name).is_dir():
                self.assertTrue(library.doc, library.name)
                self.assertTrue((PROJECT_ROOT / library.doc).is_file(), library.doc)
        # 它不是接口项目，也不是扩展：名字不许出现在那两处。
        self.assertFalse(set(names) & set(sites.SITES_BY_NAME))
        self.assertFalse(set(names) & set(sites.EXTENSIONS_BY_NAME))

    def test_project_paths_exist_when_the_directory_is_there(self):
        """登记的脚本 / 文档路径必须真在盘上；目录本身缺席则跳过。

        软件子项目与独立仓库都是「可能不在」的 —— 分享包里没有，别人 clone
        了只关心接口服务时也可能没拉。登记的路径写错（改名、挪走）才是要报的
        错误，而那种情况一定是「目录在、文件不在」，所以只在目录存在时才断言。
        空串表示「这一项没有」（例如自己维护的软件没有同步脚本）。
        """
        for software in sites.SOFTWARE_PROJECTS:
            if not (PROJECT_ROOT / software.name).is_dir():
                continue
            for rel in (software.sync_script, software.build_script, software.doc):
                if not rel:
                    continue
                self.assertTrue((PROJECT_ROOT / rel).is_file(), rel)

        for ext in sites.EXTERNAL_PROJECTS:
            if not (PROJECT_ROOT / ext.name).is_dir():
                continue
            if ext.consumed_by:
                self.assertTrue((PROJECT_ROOT / ext.consumed_by).is_dir(), ext.consumed_by)

    def test_software_projects_do_not_leak_into_the_share_package_registry(self):
        # 分享包数量断言是 len(SITES) + 4：软件子项目一旦混进 SITES 就会炸。
        # 共享库同理 —— 它不进分享包，混进 SITES 会让每个包都多带一个目录。
        names = {site.name for site in sites.SITES}
        for software in sites.SOFTWARE_PROJECTS:
            self.assertNotIn(software.name, names)
        for library in sites.SHARED_LIBRARIES:
            self.assertNotIn(library.name, names)
        for external in sites.EXTERNAL_PROJECTS:
            self.assertNotIn(external.name, names)

    def test_a_directory_name_belongs_to_exactly_one_registry(self):
        seen = {}
        for name in [site.directory for site in sites.SITES]:
            seen.setdefault(name, []).append("SITES")
        for name in [ext.name for ext in sites.EXTENSIONS]:
            seen.setdefault(name, []).append("EXTENSIONS")
        for name in [item.name for item in sites.SOFTWARE_PROJECTS]:
            seen.setdefault(name, []).append("SOFTWARE_PROJECTS")
        for name in [item.name for item in sites.SHARED_LIBRARIES]:
            seen.setdefault(name, []).append("SHARED_LIBRARIES")
        for name in [item.name for item in sites.EXTERNAL_PROJECTS]:
            seen.setdefault(name, []).append("EXTERNAL_PROJECTS")
        for name, where in seen.items():
            self.assertEqual(len(where), 1, "%s 同时登记在 %r 里" % (name, where))

    def test_skip_dirs_and_infra_dirs_do_not_overlap(self):
        for name in sites.SKIP_DIRS:
            self.assertNotIn(name, sites.INFRA_DIRS)


class DirOwnersTestCase(unittest.TestCase):
    """``dir_owners()`` 覆盖根目录下所有真实目录，且分类标签可读。"""

    def test_every_directory_in_the_project_root_has_an_owner(self):
        owners = sites.dir_owners()
        missing = [name for name in root_dirs() if name not in owners]
        self.assertEqual(missing, [], "这些目录没有归属：%r" % (missing,))

    def test_owner_labels_are_prefixed_by_kind(self):
        owners = sites.dir_owners()
        for name in root_dirs():
            label = owners[name]
            self.assertTrue(
                label.split("（")[0]
                in {
                    "接口项目",
                    "扩展",
                    "软件子项目",
                    "共享库",
                    "独立仓库",
                    "基础设施",
                },
                "%s 的归属标签读不出类别：%r" % (name, label),
            )

    def test_registered_sites_and_extensions_exist_on_disk(self):
        owners = sites.dir_owners()
        for site in sites.SITES:
            self.assertTrue((PROJECT_ROOT / site.directory).is_dir(), site.entry)
        for ext in sites.EXTENSIONS:
            self.assertTrue((PROJECT_ROOT / ext.name).is_dir(), ext.name)
            self.assertIn(ext.name, owners)


class MethodsTestCase(unittest.TestCase):
    """方法层：卡片真的存在，且软件子项目依赖的站点都登记过。"""

    def test_every_site_points_at_an_existing_method_card(self):
        for site in sites.SITES:
            self.assertTrue(
                site.method_doc,
                "%s 没登记 method_doc（接口项目是方法的验证载体）" % site.name,
            )
            self.assertEqual(site.method_doc, "docs/methods/%s.md" % site.name)
            self.assertTrue(
                (PROJECT_ROOT / site.method_doc).is_file(), site.method_doc
            )

    def test_software_projects_only_use_registered_sites(self):
        for software in sites.SOFTWARE_PROJECTS:
            for name in software.uses_methods:
                self.assertIn(name, sites.SITES_BY_NAME)
                self.assertTrue(
                    (PROJECT_ROOT / sites.SITES_BY_NAME[name].method_doc).is_file(),
                    name,
                )

    def test_check_methods_passes_on_the_real_project(self):
        errors = []
        with contextlib.redirect_stdout(io.StringIO()):
            boundary.check_methods(errors)
        self.assertEqual(errors, [])

    def test_a_missing_method_card_is_reported(self):
        # 把卡片指向一个不存在的路径，等价于「这一站的结论没留下来」。
        broken = sites.SiteInfo(
            name="ghost",
            directory="ghost",
            title="Ghost",
            method_doc="docs/methods/ghost.md",
        )
        errors = []
        with patch.object(boundary, "SITES", tuple(sites.SITES) + (broken,)):
            with contextlib.redirect_stdout(io.StringIO()):
                boundary.check_methods(errors)
        self.assertTrue(any("方法卡不存在" in line for line in errors), errors)

    def test_an_unknown_method_dependency_is_reported(self):
        broken = sites.SoftwareProjectInfo(
            name="ghost-app", title="Ghost", summary="", uses_methods=("nope",)
        )
        errors = []
        with patch.object(
            boundary, "SOFTWARE_PROJECTS", tuple(sites.SOFTWARE_PROJECTS) + (broken,)
        ):
            with contextlib.redirect_stdout(io.StringIO()):
                boundary.check_methods(errors)
        self.assertTrue(
            any("uses_methods" in line and "nope" in line for line in errors), errors
        )


class CheckImportsTestCase(unittest.TestCase):
    """``check_imports()``：共享库只许依赖标准库与第三方库，站点反过来可以用它。"""

    def _patch_imports(self, mapping):
        """用「假文件 → 假 import 集合」顶替真实扫描，不落盘。

        ``check_imports`` 只通过 ``iter_py()`` 找文件、``imports_of()`` 读 import，
        把这两个换掉就够了。刻意不在磁盘上造样本：这台机器的沙箱不允许往新建的
        临时子目录里写文件（``PermissionError``），而为了测一条 AST 规则去踩沙箱
        不值得。
        """
        fake_paths = {name: PROJECT_ROOT / name / "sample.py" for name in mapping}

        def fake_iter_py(root):
            return [fake_paths[root]] if root in fake_paths else []

        def fake_imports_of(path):
            for name, sample in fake_paths.items():
                if sample == path:
                    return set(mapping[name])
            return set()

        return [
            patch.object(boundary, "iter_py", fake_iter_py),
            patch.object(boundary, "imports_of", fake_imports_of),
        ]

    def test_real_project_passes(self):
        errors = []
        boundary.check_imports(errors)
        self.assertEqual(errors, [])

    def test_a_shared_library_must_not_import_the_framework(self):
        # 共享库一旦依赖框架就再也拆不出去（这是它被单列成一类的全部理由）。
        fake = sites.SharedLibraryInfo(name="fakelib", title="假共享库", summary="测试用")
        errors = []
        with contextlib.ExitStack() as stack:
            for patcher in self._patch_imports({"fakelib": {"site_bridge"}}):
                stack.enter_context(patcher)
            stack.enter_context(patch.object(boundary, "SHARED_LIBRARIES", (fake,)))
            stack.enter_context(patch.object(boundary, "SHARED_PACKAGES", ("fakelib",)))
            boundary.check_imports(errors)
        self.assertTrue(
            any("fakelib" in line and "site_bridge" in line for line in errors), errors
        )

    def test_a_shared_library_must_not_import_a_site(self):
        fake = sites.SharedLibraryInfo(name="fakelib", title="假共享库", summary="测试用")
        errors = []
        with contextlib.ExitStack() as stack:
            for patcher in self._patch_imports({"fakelib": {"iwara"}}):
                stack.enter_context(patcher)
            stack.enter_context(patch.object(boundary, "SHARED_LIBRARIES", (fake,)))
            stack.enter_context(patch.object(boundary, "SHARED_PACKAGES", ("fakelib",)))
            boundary.check_imports(errors)
        self.assertTrue(
            any("fakelib" in line and "iwara" in line for line in errors), errors
        )

    def test_a_site_may_import_a_shared_library(self):
        # 合法方向：共享库是通用能力，站点可以用它。今天还没人走，但不能判成越界。
        errors = []
        with contextlib.ExitStack() as stack:
            for patcher in self._patch_imports({"pixiv": {"dnsrank"}}):
                stack.enter_context(patcher)
            boundary.check_imports(errors)
        self.assertEqual(errors, [])


class CheckProjectsTestCase(unittest.TestCase):
    """``check_projects()`` 在真实项目上通过，并能报出来路不明的目录。"""

    def test_real_project_root_passes(self):
        errors = []
        with contextlib.redirect_stdout(io.StringIO()):
            boundary.check_projects(errors)
        self.assertEqual(errors, [])

    def test_an_unregistered_directory_is_reported(self):
        # 把归属表清空，等价于「根目录下全是陌生目录」——必须逐条报出来。
        errors = []
        with patch.object(boundary, "dir_owners", lambda: {}):
            with contextlib.redirect_stdout(io.StringIO()):
                boundary.check_projects(errors)
        reported = " ".join(errors)
        self.assertIn("没有归属", reported)
        for name in ("site_bridge", "pixiv", "hiwara"):
            self.assertIn(name + "/", reported)

    def test_a_missing_site_directory_is_reported(self):
        # 注册表里留着一条幽灵条目同样要报错：三处构建工具都会跟着它出错。
        ghost = sites.SiteInfo(name="ghost", directory="ghost", title="Ghost")
        errors = []
        with patch.object(boundary, "SITES", tuple(sites.SITES) + (ghost,)):
            with contextlib.redirect_stdout(io.StringIO()):
                boundary.check_projects(errors)
        self.assertTrue(
            any("ghost" in line and "不存在" in line for line in errors), errors
        )


if __name__ == "__main__":
    unittest.main()
