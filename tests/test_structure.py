"""项目结构登记的单元测试：根目录每个目录都得说清它是哪一类。

这条约束的载体是 ``scripts/sites.py`` 的五个登记处（``SITES`` / ``EXTENSIONS`` /
``TOOL_PROJECTS`` / ``EXTERNAL_PROJECTS`` / ``INFRA_DIRS``）与 ``dir_owners()``，
执行者是 ``scripts/check_boundary.py`` 的 ``check_projects()``。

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
    """五个登记处本身要自洽：名字唯一、字段齐全、互不重叠。"""

    def test_every_site_has_the_fields_the_build_tools_need(self):
        self.assertEqual(len(sites.SITES), 5)
        for site in sites.SITES:
            self.assertTrue(site.name)
            self.assertTrue(site.title)
            self.assertEqual(site.directory, site.name)
            self.assertEqual(site.entry, site.name + "/run.py")
            self.assertEqual(site.path, PROJECT_ROOT / site.name)

    def test_tool_and_external_projects_declare_what_makes_them_tools(self):
        self.assertEqual([tool.name for tool in sites.TOOL_PROJECTS], ["hiwara"])
        tool = sites.TOOL_PROJECTS_BY_NAME["hiwara"]
        # 工具型子项目不是接口项目：它没有 run.py，也不该进分享包。
        self.assertNotIn("run.py", tool.build_script)
        self.assertTrue(tool.upstream.startswith("https://"))

        self.assertEqual(
            [item.name for item in sites.EXTERNAL_PROJECTS], ["hiwara-endpoints"]
        )
        external = sites.EXTERNAL_PROJECTS_BY_NAME["hiwara-endpoints"]
        self.assertTrue(external.upstream.startswith("https://"))
        # consumed_by 必须指向本项目里真实存在、且已登记归属的目录
        # （这里是工具型子项目 hiwara/，不是接口项目）。
        self.assertIn(external.consumed_by, sites.dir_owners())
        self.assertTrue((PROJECT_ROOT / external.consumed_by).is_dir())

    def test_tool_and_external_project_paths_exist_when_the_directory_is_there(self):
        """登记的脚本 / 文档路径必须真在盘上；目录本身缺席则跳过。

        工具型子项目与独立仓库都是「可能不在」的 —— 分享包里没有，别人 clone
        了只关心接口服务时也可能没拉。登记的路径写错（改名、挪走）才是要报的
        错误，而那种情况一定是「目录在、文件不在」，所以只在目录存在时才断言。
        """
        for tool in sites.TOOL_PROJECTS:
            if not (PROJECT_ROOT / tool.name).is_dir():
                continue
            for rel in (tool.sync_script, tool.build_script, tool.doc):
                self.assertTrue((PROJECT_ROOT / rel).is_file(), rel)

        for ext in sites.EXTERNAL_PROJECTS:
            if not (PROJECT_ROOT / ext.name).is_dir():
                continue
            if ext.consumed_by:
                self.assertTrue((PROJECT_ROOT / ext.consumed_by).is_dir(), ext.consumed_by)

    def test_tool_projects_do_not_leak_into_the_share_package_registry(self):
        # 分享包数量断言是 len(SITES) + 4：工具项目一旦混进 SITES 就会炸。
        names = {site.name for site in sites.SITES}
        for tool in sites.TOOL_PROJECTS:
            self.assertNotIn(tool.name, names)
        for external in sites.EXTERNAL_PROJECTS:
            self.assertNotIn(external.name, names)

    def test_a_directory_name_belongs_to_exactly_one_registry(self):
        seen = {}
        for name in [site.directory for site in sites.SITES]:
            seen.setdefault(name, []).append("SITES")
        for name in [ext.name for ext in sites.EXTENSIONS]:
            seen.setdefault(name, []).append("EXTENSIONS")
        for name in [tool.name for tool in sites.TOOL_PROJECTS]:
            seen.setdefault(name, []).append("TOOL_PROJECTS")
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
                    "工具型子项目",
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
