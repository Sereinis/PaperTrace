"""隔离真实密钥与外网，验证请求专属生成认证和后台任务边界。"""

import json
import threading
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import pytest

from papertrace import generation
from papertrace.generation import GenerationResult
from papertrace.internal_service import QuestionService, ServiceError, serve
from papertrace.keyword_search import KeywordRetriever
from papertrace.report_jobs import ReportJobs
from papertrace.experiment_report import ReportError
from test_report_jobs import payload, report, finish


class DefaultGenerator:
    """默认生成器不能在显式传入密钥时被调用。"""

    model = "deepseek-flash"
    timeout = 12

    def generate(self, *args, **kwargs):
        """阻止意外使用服务器默认认证。"""
        pytest.fail("不应使用默认密钥")


@pytest.fixture
def service(monkeypatch):
    """禁用本地配置读取并创建可命中证据的离线服务。"""
    monkeypatch.setattr(generation, "_resolve_api_key", lambda key: key if key is not None else pytest.fail("读取默认配置"))
    return QuestionService([{"chunk_id": "a1", "document_id": "a", "page_number": 1,
                             "text": "Alpha."}], KeywordRetriever, DefaultGenerator())


@pytest.mark.parametrize("key", ["", "white space", "line\nbreak", "中文", "a" * 513, 123, True])
def test_invalid_key_stops_before_retrieval_and_storage(service, tmp_path, key):
    """非法自填密钥不回退默认，不创建报告文件或锁住服务。"""
    with pytest.raises(ServiceError, match="invalid_api_key"):
        service.answer("Alpha", "a", api_key=key)
    jobs = ReportJobs(service, tmp_path)
    with pytest.raises(ServiceError, match="invalid_api_key"):
        jobs.submit(payload(), api_key=key)
    assert not jobs.list() and not list(tmp_path.iterdir())
    assert not service._lock.locked()


def test_explicit_keys_are_isolated_and_imported_service_uses_override(service, monkeypatch):
    """连续请求及已导入论文都使用各自密钥，不修改共享生成器。"""
    seen = []
    def post(body, key, timeout):
        """捕获适配器认证，但只返回合成答案。"""
        seen.append((key, timeout))
        return b"unused"
    content = json.dumps({"status": "answered", "claims": [{"text": "Alpha",
                          "citations": [{"segment_id": "E1.S1"}]}], "missing_info": []})
    monkeypatch.setattr(generation, "_post_json", post)
    monkeypatch.setattr(generation, "_parse_result", lambda *a: GenerationResult(content, "test", "test", "id", None))
    original = service.generator
    service.answer("Alpha", "a", api_key="synthetic-first")
    service.answer("Alpha", "a", api_key="synthetic-second")
    outer = QuestionService([], KeywordRetriever, DefaultGenerator())
    class Library:
        """返回复用的论文服务。"""
        def service(self, identity):
            """模拟已导入论文选择。"""
            return service
    outer.library = Library()
    outer.answer("Alpha", "a", api_key="synthetic-imported")
    assert seen == [("synthetic-first", 12), ("synthetic-second", 12), ("synthetic-imported", 12)]
    assert service.generator is original and outer.generator is not original
    assert service.generator_for() is original


def test_report_captures_key_in_memory_only_and_duplicate_never_restarts(service, tmp_path):
    """后台捕获提交认证；重复提交不换认证，公开投影和持久文件不含密钥。"""
    entered, release = threading.Event(), threading.Event()
    seen = []
    def builder(*args, **kwargs):
        """暂停任务以检查执行中的磁盘与内存边界。"""
        seen.append(kwargs["generator"])
        entered.set()
        assert release.wait(3)
        return report()
    jobs = ReportJobs(service, tmp_path, builder=builder)
    request = payload()
    jobs.submit(request, api_key="synthetic-report")
    try:
        assert entered.wait(2)
        jobs.submit(request, api_key="synthetic-replacement")
        assert "synthetic-" not in json.dumps(jobs.list())
        assert "synthetic-" not in next(tmp_path.glob("*.json")).read_text(encoding="utf-8")
    finally:
        release.set()
    assert finish(jobs)["status"] == "ready"
    assert len(seen) == 1 and seen[0]._api_key == "synthetic-report"
    assert service.generator_for() is service.generator
    assert "synthetic-" not in next(tmp_path.glob("*.json")).read_text(encoding="utf-8")
    assert ReportJobs(service, tmp_path).list() == jobs.list()
    assert "synthetic-" not in repr(jobs._thread)


@pytest.mark.parametrize("fail_on", [1, 2])
def test_real_report_pipeline_classifies_extraction_and_review_balance_failure(service, tmp_path, monkeypatch, fail_on):
    """走实际抽取与复核引擎验证余额失败停止、用量保留且不重试。"""
    calls = []
    content = json.dumps({"status": "answered", "claims": [{"text": "Alpha",
                          "citations": [{"segment_id": "E1.S1"}]}], "missing_info": []})
    def post(body, key, timeout):
        """指定调用失败，其余只返回离线合成响应。"""
        calls.append(key)
        if len(calls) == fail_on:
            raise HTTPError(generation.CHAT_URL, 402, "synthetic-secret", {}, None)
        return b"unused"
    monkeypatch.setattr(generation, "_post_json", post)
    monkeypatch.setattr(generation, "_parse_result", lambda *a: GenerationResult(content, "test", "test", "id",
        {"prompt_tokens": 10, "completion_tokens": 2, "total_tokens": 12}))
    jobs = ReportJobs(service, tmp_path)
    jobs.submit(payload(), api_key="synthetic-secret")
    failed = finish(jobs)
    assert failed["error_code"] == "generation_balance_insufficient"
    assert failed["generation"]["generation_calls"] == fail_on
    assert failed["generation"]["unknown_usage_calls"] == 1
    assert failed["result"] is None and calls == ["synthetic-secret"] * fail_on
    assert not service._lock.locked()
    assert "synthetic-secret" not in next(tmp_path.glob("*.json")).read_text(encoding="utf-8")


@pytest.mark.parametrize("status,code", [(401, "generation_auth_failed"), (403, "generation_auth_failed"),
    (402, "generation_balance_insufficient"), (429, "generation_rate_limited")])
def test_http_error_classification_and_failed_report_restart(service, monkeypatch, tmp_path, status, code):
    """实际本机HTTP链路将生成失败分码，后台失败可重启读取且不泄漏。"""
    calls = []
    def post(*args):
        """模拟官方HTTP错误，不访问外网。"""
        calls.append(1)
        raise HTTPError(generation.CHAT_URL, status, "synthetic-secret", {}, None)
    monkeypatch.setattr(generation, "_post_json", post)
    server = serve(service, port=0)
    worker = threading.Thread(target=server.serve_forever, daemon=True)
    worker.start()
    try:
        req = Request(f"http://127.0.0.1:{server.server_port}/v1/question",
                      data=b'{"query":"Alpha","document_id":"a"}',
                      headers={"Content-Type": "application/json", "X-DeepSeek-Api-Key": "synthetic-secret"})
        with pytest.raises(HTTPError) as failure:
            urlopen(req, timeout=3)
        response = failure.value.read().decode()
        assert failure.value.code == 502 and json.loads(response)["error"]["code"] == code
        assert "synthetic-secret" not in response and calls == [1]
    finally:
        server.shutdown()
        server.server_close()
        worker.join(2)
    def builder(*args, **kwargs):
        """复用正式报告引擎的安全失败诊断结构。"""
        raise ReportError("字段失败", failed_field="model", cause={"code": "generation_failed", "http_status": status})
    jobs = ReportJobs(service, tmp_path, builder=builder)
    jobs.submit(payload(), api_key="synthetic-secret")
    assert finish(jobs)["error_code"] == code
    assert ReportJobs(service, tmp_path).list() == jobs.list()
