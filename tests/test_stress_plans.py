"""Drive the stress test against a fake identity server and API, without any network."""

import asyncio
import importlib.util
import json
from collections import Counter
from datetime import UTC, datetime
from pathlib import Path
from urllib.parse import parse_qs

import httpx
import pytest

from compass.api.predictive import PredictiveCandidatesApiRequest

ISSUER = "https://id.example.invalid/realms/compass"


@pytest.fixture(scope="module")
def stress():
    spec = importlib.util.spec_from_file_location("stress_plans", "scripts/stress-plans.py")
    module = importlib.util.module_from_spec(spec)
    import sys

    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def environment(**overrides):
    return {
        "COMPASS_STRESS_API_URL": "https://api.example.invalid/",
        "COMPASS_STRESS_OIDC_ISSUER": ISSUER,
        "COMPASS_STRESS_OIDC_CLIENT_ID": "compass-android",
        "COMPASS_STRESS_USERNAME": "first",
        "COMPASS_STRESS_PASSWORD": "synthetic-1",
        **overrides,
    }


def test_example_file_holds_only_placeholders(stress):
    lines = Path("config/stress-plans.env.example").read_text().splitlines()
    values = dict(line.lstrip("# ").split("=", 1) for line in lines if "=" in line)
    assert all(value == "CHANGE_ME" for name, value in values.items()
               if "USERNAME" in name or "PASSWORD" in name or "ISSUER" in name)
    with pytest.raises(stress.StressError, match="COMPASS_STRESS_OIDC_ISSUER"):
        stress.load_target(values)


def test_target_accepts_numbered_accounts_and_hides_passwords(stress):
    target = stress.load_target(environment(
        COMPASS_STRESS_USERNAME_2="second", COMPASS_STRESS_PASSWORD_2="synthetic-2",
    ))
    assert [account.username for account in target.accounts] == ["first", "second"]
    assert "synthetic" not in repr(target)
    with pytest.raises(stress.StressError, match="PASSWORD_2"):
        stress.load_target(environment(COMPASS_STRESS_USERNAME_2="second"))
    with pytest.raises(stress.StressError, match="HTTPS"):
        stress.load_target(environment(COMPASS_STRESS_API_URL="http://api.example.invalid"))


def identity_server(requests, *, action="/realms/compass/login?session=1"):
    def handle(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        path = request.url.path
        if path.endswith("openid-configuration"):
            return httpx.Response(200, json={
                "issuer": ISSUER, "authorization_endpoint": ISSUER + "/auth",
                "token_endpoint": ISSUER + "/token", "end_session_endpoint": ISSUER + "/logout",
            })
        if path.endswith("/auth"):
            return httpx.Response(200, html=(
                '<form action="/search"><input name="q"></form>'
                f'<form action="{action}"><input type="hidden" name="credentialId" value="">'
                '<input name="username"><input type="password" name="password"></form>'
            ))
        if path.endswith("/login"):
            form = parse_qs(request.content.decode())
            if form["password"] != ["synthetic-1"]:
                return httpx.Response(200, html=(
                    '<h1 id="kc-page-title">Sign in</h1><span id="input-error" class="x">'
                    f'Invalid &amp; refused {form["password"][0]}</span>'
                ))
            state = next(r for r in requests if r.url.path.endswith("/auth")).url.params["state"]
            return httpx.Response(302, headers={
                "Location": f"org.compass.cng.oauth:/callback?state={state}&code=one-time",
            })
        if path.endswith("/token"):
            return httpx.Response(200, json={
                "access_token": f"access-{len(requests)}", "refresh_token": "refresh",
                "expires_in": 300,
            })
        return httpx.Response(204)

    return httpx.MockTransport(handle)


def test_login_uses_pkce_and_signs_out(stress):
    requests = []
    target = stress.load_target(environment())

    async def run():
        session = stress.Session(
            target, target.accounts[0], transport=identity_server(requests)
        )
        first = await session.token()
        assert await session.token() == first
        session._expires = 0
        assert await session.token() != first
        await session.close()

    asyncio.run(run())
    authorization = next(r for r in requests if r.url.path.endswith("/auth")).url.params
    assert authorization["code_challenge_method"] == "S256"
    grants = [parse_qs(r.content.decode()) for r in requests if r.url.path.endswith("/token")]
    assert [grant["grant_type"] for grant in grants] == [["authorization_code"], ["refresh_token"]]
    assert "code_verifier" in grants[0]
    assert requests[-1].url.path.endswith("/logout")


@pytest.mark.parametrize(("overrides", "action", "message"), [
    ({"COMPASS_STRESS_PASSWORD": "wrong"}, "/realms/compass/login",
     r"login refused.*HTTP 200: Sign in; Invalid & refused \*\*\*"),
    ({}, "https://elsewhere.invalid/login", "no usable login form"),
])
def test_login_failures_never_leak_credentials(stress, overrides, action, message):
    requests = []
    target = stress.load_target(environment(**overrides))

    async def run():
        session = stress.Session(
            target, target.accounts[0], transport=identity_server(requests, action=action)
        )
        await session.token()

    with pytest.raises(stress.StressError, match=message) as failure:
        asyncio.run(run())
    assert target.accounts[0].password not in str(failure.value)
    assert all(request.url.host == "id.example.invalid" for request in requests)


def test_login_names_the_pending_action(stress):
    response = httpx.Response(
        200, html="<h1 id='x'>Hidden</h1>", request=httpx.Request(
            "GET", ISSUER + "/login-actions/required-action?execution=UPDATE_PROFILE&tab_id=one"),
    )
    account = stress.load_target(environment()).accounts[0]
    assert stress.refusal_reason(response, account) == "UPDATE_PROFILE"


@pytest.mark.parametrize("users", [5, 15, 30, 60, 120])
def test_requests_are_valid_distinct_and_split_between_fuels(stress, users):
    departure = datetime(2026, 12, 26, 12, tzinfo=UTC)
    payloads = [stress.plan_request(user, departure) for user in range(users)]
    for payload in payloads:
        PredictiveCandidatesApiRequest.model_validate(payload)
    assert len({json.dumps(payload) for payload in payloads}) == users
    fuels = Counter(payload["fuel_type"] for payload in payloads)
    assert fuels["cng"] - fuels["lpg"] in (0, 1)


def test_level_releases_users_together_and_separates_the_results(stress):
    users, inside, tokens = 12, 0, Counter()

    class FakeSession:
        def __init__(self, name):
            self.name = name

        async def token(self):
            return self.name

    async def run():
        nonlocal inside
        everyone = asyncio.Event()

        async def api(request: httpx.Request) -> httpx.Response:
            nonlocal inside
            position = inside
            inside += 1
            tokens[request.headers["authorization"]] += 1
            if inside == users:
                everyone.set()
            await everyone.wait()
            if position == 0:
                return httpx.Response(429, json={"code": "rate_limited"})
            if position == 1:
                return httpx.Response(503, text="Service Unavailable")
            if position == 2:
                raise httpx.ReadTimeout("synthetic", request=request)
            state = "no_reachable_station" if position == 3 else "suggested"
            return httpx.Response(200, json={"suggestion_state": state})

        async with (
            asyncio.timeout(10),
            httpx.AsyncClient(transport=httpx.MockTransport(api)) as client,
        ):
            return await stress.run_level(
                client, "https://api.example.invalid", [FakeSession("a"), FakeSession("b")], users
            )

    outcomes, elapsed = asyncio.run(run())
    report = stress.summarize(users, outcomes, elapsed)
    assert report["results"] == {
        "429 rate_limited": 1, "503 unknown": 1, "client_timeout": 1, "no_plan": 1, "plan": 8,
    }
    assert report["fuels"]["cng"]["requests"] == report["fuels"]["lpg"]["requests"] == 6
    assert tokens == {"Bearer a": 6, "Bearer b": 6}
    assert stress.left_slots_behind(outcomes) and not stress.overloaded(outcomes)


def test_only_server_failures_count_as_overload(stress):
    limited = [stress.Outcome("cng", "429 rate_limited", 0.1)] * 3
    failed = [stress.Outcome("cng", "503 admission_unavailable", 3.0)] * 4
    assert not stress.overloaded(limited)
    assert stress.overloaded(limited + failed)
    assert stress.percentile([4.0, 1.0, 3.0, 2.0], 0.5) == 2.0
    assert stress.percentile([], 0.5) is None
