# 【模块职责】验证 Linux 本地部署计划拒绝越权参数与已有目录。
# 【上游入口与下游输出】对真实临时归档、空数据和只读文件验证输入边界；服务实跑另见 system_smoke.py。
# 【线程模型与不变量】只在独立临时目录写合成测试文件，不启动 JVM、不联网、不读取存档。
# 【安全修改指南】端口与数据库必须继续由内部模板固定，不能加透传选项。

import contextlib
import hashlib
import zipfile
import io
from pathlib import Path
from types import SimpleNamespace
import unittest
import tempfile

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
        files = [Path(name) for name in ("/jdk/bin/java", "/dist", "/artifact/build/server.jar", "/runtime")]
        for mode in ("schema", "serve"):
            argv, environment = service.jvm_plan(mode, *files)
            self.assertEqual(argv.count("org.jfzr.ServerEntry"), 1)
            self.assertEqual(argv[argv.index("-cp") + 1].split(":")[0], "/artifact/build/server.jar")
            self.assertNotIn("/dist/app/server.jar", argv[argv.index("-cp") + 1])
            self.assertEqual("--schema-only" in argv, mode == "schema")
            self.assertEqual(set(environment), {"PATH", "LC_ALL", "HOME", "TMPDIR"})
            self.assertFalse(any("admin" in flag or "control" in flag for flag in argv))

    def test_source_build_jar_fingerprint_and_entrypoint(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            jar = root / "build/server.jar"
            jar.parent.mkdir()
            with zipfile.ZipFile(jar, "x") as archive:
                archive.writestr("META-INF/MANIFEST.MF", "Main-Class: org.jfzr.ServerEntry\n")
                archive.writestr("org/jfzr/Bootstrap.class", b"archive shape only")
            good = hashlib.sha256(jar.read_bytes()).hexdigest()
            service.verify_source_jar(jar, good)
            with self.assertRaisesRegex(ValueError, "mismatch"):
                service.verify_source_jar(jar, "0" * 64)
            with self.assertRaisesRegex(ValueError, "historical"):
                service.verify_source_jar(jar, service.HISTORICAL_JAR)
            moved = root / "app/server.jar"
            moved.parent.mkdir()
            jar.rename(moved)
            with self.assertRaisesRegex(ValueError, "source build"):
                service.verify_source_jar(moved, good)

    def test_catalog_constraints(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            path = root / "static-only.db"
            with self.assertRaisesRegex(ValueError, "static catalog"):
                service.read_seed(root / "jfzr.db")
            with path.open("xb") as handle:
                handle.truncate(service.CATALOG_BYTES)
            path.chmod(0o600)
            with self.assertRaisesRegex(ValueError, "read-only"):
                service.read_seed(path)
            path.chmod(0o400)
            (root / "static-only.db-wal").touch()
            with self.assertRaisesRegex(ValueError, "closed"):
                service.read_seed(path)
        floor = service.CATALOG_BYTES + (512 << 20)
        with self.assertRaisesRegex(ValueError, "space"):
            service.check_capacity(floor - 1)
        service.check_capacity(floor)

    def test_incomplete_resources_are_not_a_schema_seed(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve() / "Resource"
            root.mkdir()
            with self.assertRaisesRegex(ValueError, "independent"):
                service.verify_resources(root, root / "nested")
            with self.assertRaisesRegex(ValueError, "incomplete"):
                service.resource_paths(root)
            for i in range(89):
                (root / str(i)).mkdir()
            for i in range(1392):
                target = root / str(i % 89) / (str(i) + ".xml")
                target.touch(mode=0o400, exist_ok=False)
            self.assertEqual(len(service.resource_paths(root)), 1392)
            with self.assertRaisesRegex(ValueError, "digest"):
                service.verify_resources(root, root.parent / "outside")

    def test_catalog_short_or_corrupted(self):
        expected = b"ABCD"
        digest = hashlib.sha256(expected).hexdigest()
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            source = root / "source"
            for index, content in enumerate((b"ABC", b"ABCDx", b"XYZW")):
                source.write_bytes(content)
                with self.assertRaisesRegex(ValueError, "catalog"):
                    service.write_catalog(source, root / str(index), len(expected), digest)
            source.write_bytes(expected)
            destination = root / "verified"
            service.write_catalog(source, destination, len(expected), digest)
            self.assertEqual(destination.read_bytes(), expected)
            with self.assertRaises(FileExistsError):
                service.write_catalog(source, destination, len(expected), digest)
            self.assertEqual(destination.read_bytes(), expected)


if __name__ == "__main__":
    unittest.main()
