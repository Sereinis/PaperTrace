"""离线检查本地容器编排边界；不构建镜像、启动容器或读取模型密钥。"""

import json
import os
from pathlib import Path
import shutil
import subprocess

import pytest


ROOT = Path(__file__).resolve().parent.parent


@pytest.fixture(scope="module")
def compose_config():
    """只解析非敏感Compose配置，无需Docker引擎，不自动读取根目录.env。"""
    docker = shutil.which("docker")
    if docker is None:
        pytest.skip("未安装Docker CLI；容器配置解析需另行验证")
    environment = os.environ.copy()
    environment.update(COMPOSE_DISABLE_ENV_FILE="1", PAPERTRACE_HTTP_PORT="18080")
    environment.pop("COMPOSE_FILE", None)
    environment.pop("COMPOSE_PROJECT_NAME", None)
    try:
        result = subprocess.run(
            [docker, "compose", "--env-file", "deploy/compose.env.example", "-f", "compose.yaml",
             "config", "--format", "json"], cwd=ROOT, env=environment,
            capture_output=True, text=True, encoding="utf-8", timeout=30, check=False,
        )
    except subprocess.TimeoutExpired:
        pytest.fail("Compose配置解析超时；未启动任何容器")
    assert result.returncode == 0, "Compose配置解析失败；不回显环境或配置正文"
    return json.loads(result.stdout)


def test_network_keeps_internal_loopback_and_host_local_only(compose_config):
    """共享网络空间，不放开内部回环白名单，仅发布本机Java端口。"""
    services = compose_config["services"]
    assert set(services) == {"java", "python"}
    assert services["java"]["network_mode"] == "service:python"
    assert not services["java"].get("ports")
    ports = services["python"]["ports"]
    assert len(ports) == 1
    assert (ports[0]["host_ip"], ports[0]["target"], str(ports[0]["published"])) == ("127.0.0.1", 8080, "18080")
    assert services["java"]["environment"]["PAPERTRACE_INTERNAL_URL"] == "http://127.0.0.1:8765"


def test_both_services_share_one_persistent_library(compose_config):
    """两侧论文路径与卷身份相同，不绑定正在使用的本地artifacts。"""
    assert set(compose_config["volumes"]) == {"library"}
    for service in compose_config["services"].values():
        libraries = [v for v in service["volumes"] if v["target"] == "/var/lib/papertrace"]
        assert len(libraries) == 1
        assert libraries[0]["type"] == "volume" and libraries[0]["source"] == "library"
    assert compose_config["services"]["java"]["environment"]["PAPERTRACE_LIBRARY_DIR"] == "/var/lib/papertrace"


def test_key_file_is_python_only_read_only_mount(compose_config):
    """不把密钥插入服务环境或Java，只声明Python的只读文件挂载。"""
    python = compose_config["services"]["python"]
    java = compose_config["services"]["java"]
    mounts = [v for v in python["volumes"] if v["type"] == "bind"]
    assert len(mounts) == 1
    assert mounts[0]["target"] == "/app/.env" and mounts[0]["read_only"] is True
    assert mounts[0]["bind"]["create_host_path"] is False
    assert not any(v["type"] == "bind" for v in java["volumes"])
    for service in (python, java):
        assert not service.get("env_file")
        assert not any("KEY" in name or "SECRET" in name for name in service.get("environment", {}))


def test_health_checks_read_only_and_start_order(compose_config):
    """健康探测只读既有接口，不上传、提问或触发生成，且不自动重启。"""
    services = compose_config["services"]
    assert services["java"]["depends_on"]["python"]["condition"] == "service_healthy"
    assert "/healthz" in " ".join(services["python"]["healthcheck"]["test"])
    assert "/healthz" in " ".join(services["java"]["healthcheck"]["test"])
    for service in services.values():
        assert service["restart"] == "no" and service["read_only"] is True
        assert service["cap_drop"] == ["ALL"]
        assert service["security_opt"] == ["no-new-privileges:true"]
        assert service["init"] is True


def test_image_build_context_is_allowlist():
    """精确约束构建白名单，新增目录不会默认带入密钥或本地数据。"""
    rules = [s for s in (ROOT / ".dockerignore").read_text(encoding="utf-8").splitlines()
             if s and not s.startswith("#")]
    assert rules == ["**", "!requirements.txt", "!papertrace/", "!papertrace/*.py", "!deploy/",
                     "!deploy/*.Dockerfile", "!java-client/", "!java-client/pom.xml", "!java-client/src/",
                     "!java-client/src/main/", "!java-client/src/main/**"]


@pytest.mark.parametrize("name", ["python", "java"])
def test_images_run_non_root_without_copying_repository(name):
    """Dockerfile只复制声明的运行输入，非root运行且预建同属主论文目录。"""
    source = (ROOT / "deploy" / f"{name}.Dockerfile").read_text(encoding="utf-8")
    assert "USER 10001:10001" in source
    assert "chown 10001:10001 /var/lib/papertrace" in source
    assert "COPY . " not in source and "COPY .env" not in source and "artifacts" not in source
    if name == "python":
        assert '"--host", "127.0.0.1"' in source
        assert "python:3.12" in source
    else:
        assert "temurin-21" in source and "temurin:21-jre" in source


def test_maven_proxy_settings_are_optional_build_secret():
    """只允许临时只读构建配置，不把代理写入镜像或降低TLS校验。"""
    source = (ROOT / "deploy" / "java.Dockerfile").read_text(encoding="utf-8")
    assert "--mount=type=secret,id=maven_settings" in source
    assert "--mount=type=cache,target=/root/.m2" in source
    assert "-s /run/secrets/maven_settings" in source
    assert "COPY settings" not in source and "ARG HTTP_PROXY" not in source
    assert "ssl.insecure" not in source and "ssl.allowall" not in source


def test_postgres_overlay_needs_password_and_only_uses_internal_network():
    """数据库模式需要显式凭据，数据库端口与数据卷独立于工作台。"""
    docker = shutil.which("docker")
    if docker is None:
        pytest.skip("未安装 Docker CLI")
    environment = os.environ.copy()
    environment["COMPOSE_DISABLE_ENV_FILE"] = "1"
    environment.pop("PAPERTRACE_DB_PASSWORD", None)
    command = [docker, "compose", "--env-file", "deploy/compose.private.env.example",
               "-f", "compose.yaml", "-f", "compose.postgres.yaml", "config", "--format", "json"]
    missing = subprocess.run(command, cwd=ROOT, env=environment, capture_output=True, timeout=30)
    assert missing.returncode != 0
    assert b"PAPERTRACE_DB_PASSWORD" in missing.stderr
    environment["PAPERTRACE_DB_PASSWORD"] = "compose-test-placeholder"
    result = subprocess.run(command, cwd=ROOT, env=environment, capture_output=True, timeout=30)
    assert result.returncode == 0
    config = json.loads(result.stdout)
    assert config["networks"]["database"]["internal"] is True
    db = config["services"]["postgres"]
    assert set(db["networks"]) == {"database"}
    assert not db.get("ports")
    assert db["volumes"][0]["source"] == "postgres_data"
    assert config["services"]["java"]["depends_on"]["postgres"]["condition"] == "service_healthy"
    assert "PAPERTRACE_DB_PASSWORD" not in config["services"]["python"].get("environment", {})
