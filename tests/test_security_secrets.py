import importlib.util
import json
import subprocess
from pathlib import Path


def scanner():
    spec = importlib.util.spec_from_file_location("secret_guard", "scripts/security-secrets.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_secret_findings_never_contain_values():
    secret = "synthetic-value-that-must-not-appear"
    results = scanner().findings(".env.backup", "API_AUTH_PASSWORD=" + secret)
    assert len(results) == 2
    assert results[1]["key"] == "API_AUTH_PASSWORD"
    assert secret not in json.dumps(results)


def test_only_explicit_placeholders_are_accepted_in_environment_template():
    module = scanner()
    assert module.findings(".env.example", "API_KEY=\nAPI_PASSWORD=replace-me\n") == []
    assert module.findings(".env.example", "API_PASSWORD=seemingly-harmless-default")


def test_nested_backups_are_private_but_templates_are_allowed():
    module = scanner()
    assert module.private_path("deploy/.env.old")
    assert module.private_path(".env")
    assert not module.private_path("deploy/.env.example")


def test_staged_scan_reads_index_not_cleaned_worktree(tmp_path, monkeypatch):
    module = scanner()
    subprocess.run(["git", "init", "-q", str(tmp_path)], check=True)
    secret_file = tmp_path / ".env.example"
    secret_file.write_text("API_KEY=synthetic-sensitive-value\n")
    subprocess.run(["git", "-C", str(tmp_path), "add", ".env.example"], check=True)
    secret_file.write_text("API_KEY=replace-me\n")
    monkeypatch.chdir(tmp_path)
    assert module.scan(staged=True)
    assert module.scan() == []


def test_secret_patterns_excluded_from_git_and_docker_build_context():
    for filename in (".gitignore", ".dockerignore"):
        lines = Path(filename).read_text().splitlines()
        assert ".env.*" in lines
        assert "**/.env.*" in lines


def test_security_workflows_have_read_only_permissions_and_immutable_actions():
    import re

    text = Path(".github/workflows/security.yml").read_text()
    assert "contents: read" in text
    assert "pull_request_target" not in text
    assert "persist-credentials: false" in text
    for reference in re.findall(r"uses:\s+(\S+)", text):
        assert re.fullmatch(r"[^@]+@[0-9a-f]{40}", reference)
    assert "--redact=100" in text
    assert "bandit" in text and "pip-audit" in text and "grype" in text



def test_worktree_scan_includes_new_files_and_url_passwords(tmp_path, monkeypatch):
    module = scanner()
    subprocess.run(["git", "init", "-q", str(tmp_path)], check=True)
    template = tmp_path / "deploy/security/public.env.example"
    template.parent.mkdir(parents=True)
    template.write_text("RUNTIME_DATABASE_URL=postgresql://u:synthetic-value@db/project\n")
    monkeypatch.chdir(tmp_path)
    findings = module.scan()
    assert [item["key"] for item in findings] == ["RUNTIME_DATABASE_URL"]
    assert "synthetic-value" not in json.dumps(findings)
    assert module.scan(staged=True) == []
