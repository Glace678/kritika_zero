# 【模块职责】验证 Linux 本地部署计划拒绝越权参数与已有目录。
# 【上游入口与下游输出】使用合成路径和内存计划，只验证端口、路径、参数及模板。
# 【线程模型与不变量】不启动 JVM，不建目录，不打开网络，不接触真实保存。
# 【安全修改指南】端口与数据库必须继续由内部模板固定，不能加透传选项。

import contextlib
import hashlib
import zipfile
import io
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import local_service as service


class PlanTests(unittest.TestCase):
    def test_unknown_configuration_and_paths_rejected(self):
        for flag in ("--db.path", "--bind", "--ja", "--config", "--jvm"):
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                with self.assertRaises(SystemExit):
                    service.main(["check", flag, "/tmp/fixture"])
        for path in ("game", "/a//b", "/a/../b", "/a/.", "/a:b", "/a/%n", "/a\nb"):
            with self.assertRaises(ValueError):
                service.clean_path(path)

    def test_ports_and_loopback_config(self):
        for values in ((21200, 21200, 21201), (65536, 21200, 21201), (80, 21200, 21201)):
            with self.assertRaises(ValueError):
                service.port_values(values)
        rendered = service.properties((21200, 21201, 21202), Path("/source/package"))
        value = dict(row.split("=", 1) for row in rendered.splitlines())
        self.assertEqual(value["bind.address"], "127.0.0.1")
        self.assertEqual(value["gateway.advertise.host"], "127.0.0.1")
        self.assertEqual(value["db.path"], "state/local.sqlite")
        self.assertEqual(value["resource.root"], "/source/package")
        self.assertEqual(value["frame.mode"], "framed")

    def test_refuses_existing_or_nested_work_directory(self):
        with self.assertRaisesRegex(ValueError, "must be new"):
            service.validate_workspace(Path("/tmp"), Path("/distribution"), Path("/jdk"))
        with self.assertRaisesRegex(ValueError, "independent"):
            service.validate_workspace(Path("/distribution/run"), Path("/distribution"), Path("/jdk"))

    def test_unit_stays_a_template(self):
        args = SimpleNamespace(bundle="/distribution", java_home="/jdk", work_root="/local/work",
                               worldstatus_port=21200, gateway_port=21201, game_port=21202,
                               jar="/fixture/build/server.jar", jar_sha256="a" * 64,
                               seed="/fixture/static-only.db", resources="/fixture/Resource")
        result = service.unit(args)
        self.assertIn("Restart=no", result)
        self.assertIn(" --seed /fixture/static-only.db", result)
        self.assertIn(" --work-root /local/work", result)
        self.assertIn(" --resources /fixture/Resource", result)
        self.assertNotIn("systemctl", result)
        self.assertNotIn("[Install]", result)

    def test_exec_does_not_inherit_jvm_or_control_environment(self):
        plan = (Path("/jdk/bin/java"), Path("/dist"), Path("/artifact/build/server.jar"),
                Path("/runtime"), (21200, 21201, 21202), Path("/fixture/static-only.db"),
                Path("/fixture/Resource"))
        for mode in ("schema", "serve"):
            execve = self.mock_launch(mode, plan)
            _, argv, environment = execve.call_args.args
            self.assertEqual(argv.count("org.jfzr.ServerEntry"), 1)
            self.assertEqual(argv[argv.index("-cp") + 1].split(":")[0], "/artifact/build/server.jar")
            self.assertNotIn("/dist/app/server.jar", argv[argv.index("-cp") + 1])
            self.assertEqual("--schema-only" in argv, mode == "schema")
            self.assertEqual(set(environment), {"PATH", "LC_ALL", "HOME", "TMPDIR"})
            self.assertFalse(any("admin" in flag or "control" in flag for flag in argv))

    def test_source_build_jar_fingerprint_and_entrypoint(self):
        jar = Path("/fixture/build/server.jar")
        body = io.BytesIO()
        with zipfile.ZipFile(body, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Main-Class: org.jfzr.ServerEntry\n")
            archive.writestr("org/jfzr/Bootstrap.class", b"fixture bytes")
        raw = body.getvalue()
        good = hashlib.sha256(raw).hexdigest()
        open_zip = zipfile.ZipFile
        opener = patch("local_service.Path.open", side_effect=lambda *_: io.BytesIO(raw))
        with patch("local_service.existing"), opener:
            with patch("local_service.zipfile.ZipFile", wraps=zipfile.ZipFile) as constructor:
                constructor.side_effect = lambda _: open_zip(io.BytesIO(raw))
                service.verify_source_jar(jar, good)
            with self.assertRaisesRegex(ValueError, "mismatch"):
                service.verify_source_jar(jar, "0" * 64)
        with patch("local_service.existing"):
            with self.assertRaisesRegex(ValueError, "historical"):
                service.verify_source_jar(jar, service.HISTORICAL_JAR)
            with self.assertRaisesRegex(ValueError, "source build"):
                service.verify_source_jar(Path("/fixture/app/server.jar"), good)

    def test_catalog_constraints(self):
        path = Path("/fixture/static-only.db")
        with self.assertRaisesRegex(ValueError, "static catalog"):
            service.read_seed(Path("/fixture/jfzr.db"))
        metadata = SimpleNamespace(st_mode=0o100600, st_size=service.CATALOG_BYTES)
        with patch("local_service.existing"), patch("local_service.Path.stat", return_value=metadata):
            with self.assertRaisesRegex(ValueError, "read-only"):
                service.read_seed(path)
        with patch("local_service.shutil.disk_usage", return_value=SimpleNamespace(free=service.CATALOG_BYTES)):
            with self.assertRaisesRegex(ValueError, "space"):
                service.staging_capacity(Path("/runtime"))

    def test_incomplete_resources_are_not_a_schema_seed(self):
        with self.assertRaisesRegex(ValueError, "independent"):
            service.verify_resources(Path("/fixture/Resource"), Path("/fixture/Resource/unsafe"))
        with patch("local_service.existing"), patch("local_service.Path.iterdir", return_value=[]):
            with self.assertRaisesRegex(ValueError, "incomplete"):
                service.resource_paths(Path("/fixture/Resource"))
        with patch("local_service.resource_paths", return_value={}):
            with self.assertRaisesRegex(ValueError, "digest"):
                service.verify_resources(Path("/fixture/Resource"), Path("/separate"))

    def test_catalog_short_or_corrupted(self):
        with patch("local_service.staging_capacity"), patch("local_service.CATALOG_BYTES", 4):
            for content in (b"abc", b"abcd", b"abcde"):
                opens = [io.BytesIO(content), io.BytesIO()]
                with patch("local_service.Path.open", side_effect=opens):
                    with self.assertRaisesRegex(ValueError, "catalog"):
                        service.install_seed(Path("/fixture/static-only.db"), Path("/runtime/result"))

    def mock_launch(self, mode, plan):
        with patch("local_service.os.umask"), patch("local_service.Path.mkdir"):
            with patch("local_service.Path.open"), patch("local_service.os.chdir"):
                with patch("local_service.os.execve") as execve, patch("local_service.install_seed") as seed:
                    service.launch(mode, plan)
                    seed.assert_called_once_with(plan[-2], Path("/runtime/state/local.sqlite"))
        return execve


if __name__ == "__main__":
    unittest.main()
