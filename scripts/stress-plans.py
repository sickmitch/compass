#!/usr/bin/env python3
"""Request CNG and LPG plans at the same time for a growing number of simulated users.

Settings come from COMPASS_STRESS_* variables, see config/stress-plans.env.example. Run it only
against a server you operate: it loads the live service.
"""

import argparse
import asyncio
import base64
import hashlib
import html
import json
import math
import os
import re
import secrets
import sys
import time
from collections import Counter
from collections.abc import Mapping
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import parse_qs, urljoin, urlsplit

import httpx

PREFIX = "COMPASS_STRESS_"
PLACEHOLDER = "CHANGE_ME"
REDIRECT_URI = "org.compass.cng.oauth:/callback"
DEFAULT_LEVELS = (5, 15, 30, 60, 120)
PLAN_STATES = {"not_needed", "suggested", "gasoline_fallback", "mixed_fuel"}
# Longer than the server's own 90 s limit, so that its answer is the one recorded.
CLIENT_TIMEOUT_SECONDS = 120
# Let the server finish the work that a step with timeouts left behind.
TIMEOUT_PAUSE_SECONDS = 30
# Long mainland trips, which need at least one stop.
TRIPS = (
    ((45.4642, 9.1900), (41.9028, 12.4964)),  # Milano - Roma
    ((45.0703, 7.6869), (43.7696, 11.2558)),  # Torino - Firenze
    ((45.4384, 10.9916), (40.8518, 14.2681)),  # Verona - Napoli
    ((44.4949, 11.3426), (41.1171, 16.8719)),  # Bologna - Bari
    ((45.4408, 12.3155), (43.6158, 13.5189)),  # Venezia - Ancona
    ((44.4056, 8.9463), (45.6495, 13.7768)),  # Genova - Trieste
    ((41.9028, 12.4964), (38.1113, 15.6473)),  # Roma - Reggio Calabria
    ((46.0748, 11.1217), (42.4618, 14.2161)),  # Trento - Pescara
)
# Full, remaining and reserve range in km.
VEHICLES = {"cng": (300, 120, 30), "lpg": (400, 150, 40)}


class StressError(Exception):
    """A setup problem to show without a traceback. It never contains a secret."""


@dataclass(frozen=True)
class Account:
    username: str
    password: str = field(repr=False)


@dataclass(frozen=True)
class Target:
    api_url: str
    issuer: str
    client_id: str
    accounts: tuple[Account, ...]


def load_target(environ: Mapping[str, str]) -> Target:
    def value(name: str) -> str:
        found = environ.get(PREFIX + name, "").strip()
        if not found or PLACEHOLDER in found:
            raise StressError(f"set {PREFIX}{name}")
        return found

    urls = {name: value(name).rstrip("/") for name in ("API_URL", "OIDC_ISSUER")}
    for name, url in urls.items():
        parts = urlsplit(url)
        if parts.scheme != "https" or not parts.hostname or parts.username or parts.query:
            raise StressError(f"{PREFIX}{name} must be a plain HTTPS URL")
    accounts = [Account(value("USERNAME"), value("PASSWORD"))]
    while environ.get(f"{PREFIX}USERNAME_{len(accounts) + 1}"):
        number = len(accounts) + 1
        accounts.append(Account(value(f"USERNAME_{number}"), value(f"PASSWORD_{number}")))
    if len({account.username for account in accounts}) != len(accounts):
        raise StressError("each account must be listed once")
    return Target(urls["API_URL"], urls["OIDC_ISSUER"], value("OIDC_CLIENT_ID"), tuple(accounts))


class _LoginForm(HTMLParser):
    """Find the form that holds the password field, whatever the Keycloak theme."""

    def __init__(self) -> None:
        super().__init__()
        self.action: str | None = None
        self.hidden: dict[str, str] = {}
        self._current: tuple[str | None, dict[str, str]] | None = None

    def handle_starttag(self, tag, attrs):
        values = {name: value or "" for name, value in attrs}
        if tag == "form":
            self._current = (values.get("action"), {})
        elif tag == "input" and self._current is not None:
            if values.get("type") == "hidden" and values.get("name"):
                self._current[1][values["name"]] = values.get("value", "")
            elif values.get("type") == "password" and self.action is None:
                self.action, self.hidden = self._current

    def handle_endtag(self, tag):
        if tag == "form":
            self._current = None


def refusal_reason(response: httpx.Response, account: Account) -> str:
    """What the identity server says on the page that is shown instead of the redirect."""
    found = re.findall(
        r"""<[^>]*(?:id="(?:input-error[^"]*|kc-error-message|kc-page-title)"|"""
        r"""class="[^"]*kc-feedback-text[^"]*")[^>]*>(.*?)</(?:span|div|h1|h2|p)>""",
        response.text, re.DOTALL,
    )
    texts = [" ".join(html.unescape(re.sub(r"<[^>]*>", " ", text)).split()) for text in found]
    # Keycloak names a pending step, such as UPDATE_PROFILE, in the address of its page.
    texts += parse_qs(urlsplit(str(response.url)).query).get("execution", []) \
        if "required-action" in response.url.path else []
    reason = "; ".join(dict.fromkeys(text for text in texts if text))[:300]
    for private in (account.password, account.username):
        reason = reason.replace(private, "***")
    return reason or "no message"


class Session:
    """One account signed in like the app: authorization code with PKCE S256."""

    def __init__(self, target: Target, account: Account, *, transport=None) -> None:
        self._target, self._account = target, account
        self._client = httpx.AsyncClient(timeout=30, transport=transport)
        self._lock = asyncio.Lock()
        self._endpoints: dict[str, str] = {}
        self._tokens: dict[str, str] = {}
        self._expires = 0.0

    async def token(self) -> str:
        async with self._lock:
            if time.monotonic() > self._expires - 60:
                await (self._refresh() if self._tokens else self._login())
            return self._tokens["access_token"]

    async def close(self) -> None:
        try:
            if "refresh_token" in self._tokens and "end_session_endpoint" in self._endpoints:
                await self._client.post(self._endpoints["end_session_endpoint"], data={
                    "client_id": self._target.client_id,
                    "refresh_token": self._tokens["refresh_token"],
                })
        except httpx.HTTPError:
            print("warning: one session was not signed out; it will expire", file=sys.stderr)
        finally:
            await self._client.aclose()

    async def _discover(self) -> None:
        response = await self._client.get(
            self._target.issuer + "/.well-known/openid-configuration"
        )
        if response.status_code != 200:
            raise StressError(f"identity discovery returned HTTP {response.status_code}")
        document = response.json()
        names = ("authorization_endpoint", "token_endpoint", "end_session_endpoint")
        self._endpoints = {name: document[name] for name in names if name in document}
        if document.get("issuer") != self._target.issuer or not all(
            self._trusted(url) for url in self._endpoints.values()
        ):
            raise StressError("identity discovery does not match the configured issuer")

    def _trusted(self, url: str) -> bool:
        """Credentials go only to the configured identity server."""
        issuer, other = urlsplit(self._target.issuer), urlsplit(url)
        return (other.scheme, other.hostname, other.port) == (
            "https", issuer.hostname, issuer.port
        )

    async def _login(self) -> None:
        await self._discover()
        verifier, state = secrets.token_urlsafe(48), secrets.token_urlsafe(24)
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest())
        page = await self._client.get(self._endpoints["authorization_endpoint"], params={
            "response_type": "code", "client_id": self._target.client_id,
            "redirect_uri": REDIRECT_URI, "scope": "openid compass:access", "state": state,
            "code_challenge": challenge.rstrip(b"=").decode(), "code_challenge_method": "S256",
        })
        form = _LoginForm()
        form.feed(page.text)
        action = urljoin(str(page.url), form.action or "")
        if page.status_code != 200 or form.action is None or not self._trusted(action):
            raise StressError(f"no usable login form (HTTP {page.status_code})")
        response = await self._client.post(action, data={
            **form.hidden, "username": self._account.username, "password": self._account.password,
        })
        for _ in range(5):
            location = response.headers.get("location", "")
            if not response.is_redirect or location.startswith(REDIRECT_URI):
                break
            location = urljoin(str(response.url), location)
            if not self._trusted(location):
                raise StressError("the login redirected to another server")
            response = await self._client.get(location)
        location = response.headers.get("location", "")
        if not location.startswith(REDIRECT_URI):
            raise StressError(
                "login refused: check the credentials and that the account has no pending "
                "action, such as a second factor or a password change. "
                f"The server answered HTTP {response.status_code}: "
                f"{refusal_reason(response, self._account)}"
            )
        answer = parse_qs(urlsplit(location).query)
        if answer.get("state") != [state] or "code" not in answer:
            raise StressError("the identity server refused the authorization")
        await self._exchange({
            "grant_type": "authorization_code", "code": answer["code"][0],
            "redirect_uri": REDIRECT_URI, "code_verifier": verifier,
        })

    async def _refresh(self) -> None:
        await self._exchange({
            "grant_type": "refresh_token", "refresh_token": self._tokens["refresh_token"],
        })

    async def _exchange(self, data: dict[str, str]) -> None:
        response = await self._client.post(
            self._endpoints["token_endpoint"], data={**data, "client_id": self._target.client_id}
        )
        if response.status_code != 200:
            raise StressError(f"the token request returned HTTP {response.status_code}")
        self._tokens = response.json()
        self._expires = time.monotonic() + float(self._tokens["expires_in"])


@dataclass(frozen=True)
class Outcome:
    fuel: str
    kind: str
    seconds: float


def plan_request(user: int, departure: datetime) -> dict:
    """Users alternate CNG and LPG; both fuels go through the same trips."""
    fuel = "lpg" if user % 2 else "cng"
    pair = user // 2
    origin, destination = TRIPS[pair % len(TRIPS)]
    # A few hundred metres apart, so that no two users of a fuel send the same request.
    shift = (pair // len(TRIPS)) * 0.003
    full, remaining, reserve = VEHICLES[fuel]
    return {
        "fuel_type": fuel,
        "origin": {"latitude": origin[0] + shift, "longitude": origin[1]},
        "destination": {"latitude": destination[0], "longitude": destination[1]},
        "costing": "auto",
        "language": "it-IT",
        "effective_cng_range_km": full,
        "estimated_remaining_cng_range_km": remaining,
        "reserve_cng_range_km": reserve,
        "maximum_detour_minutes": 15,
        "departure_at": departure.isoformat(timespec="seconds"),
    }


def classify(response: httpx.Response) -> str:
    if response.status_code == 200:
        state = response.json().get("suggestion_state")
        return "plan" if state in PLAN_STATES else "no_plan"
    try:
        code = response.json().get("code")
    except (ValueError, AttributeError):
        code = None
    return f"{response.status_code} {code or 'unknown'}"


async def run_level(
    client: httpx.AsyncClient, api_url: str, sessions: list, users: int
) -> tuple[list[Outcome], float]:
    """Release every user at the same moment and wait for all the answers."""
    departure = datetime.now().astimezone() + timedelta(hours=1)
    tokens = await asyncio.gather(*(session.token() for session in sessions))
    start = asyncio.Event()

    async def one(user: int) -> Outcome:
        payload = plan_request(user, departure)
        headers = {"Authorization": f"Bearer {tokens[user % len(tokens)]}"}
        await start.wait()
        began = time.perf_counter()
        try:
            response = await client.post(
                f"{api_url}/api/v1/cng/predictive-candidates", json=payload, headers=headers
            )
            kind = classify(response)
        except httpx.TimeoutException:
            kind = "client_timeout"
        except httpx.TransportError:
            kind = "connection_error"
        return Outcome(payload["fuel_type"], kind, time.perf_counter() - began)

    tasks = [asyncio.create_task(one(user)) for user in range(users)]
    await asyncio.sleep(0)
    began = time.perf_counter()
    start.set()
    outcomes = await asyncio.gather(*tasks)
    return outcomes, time.perf_counter() - began


def percentile(values: list[float], fraction: float) -> float | None:
    """Nearest rank, so that the value is one that was measured."""
    if not values:
        return None
    return round(sorted(values)[max(0, math.ceil(fraction * len(values)) - 1)], 2)


def summarize(users: int, outcomes: list[Outcome], elapsed: float) -> dict:
    def group(items: list[Outcome]) -> dict:
        answered = [item.seconds for item in items if item.kind in {"plan", "no_plan"}]
        return {
            "requests": len(items),
            "results": dict(sorted(Counter(item.kind for item in items).items())),
            "p50_seconds": percentile(answered, 0.50),
            "p95_seconds": percentile(answered, 0.95),
            "max_seconds": percentile(answered, 1.0),
        }

    answered = sum(item.kind in {"plan", "no_plan"} for item in outcomes)
    return {
        "users": users,
        "elapsed_seconds": round(elapsed, 2),
        "answers_per_second": round(answered / elapsed, 2) if elapsed else None,
        **group(outcomes),
        "fuels": {
            fuel: group([item for item in outcomes if item.fuel == fuel]) for fuel in VEHICLES
        },
    }


def overloaded(outcomes: list[Outcome]) -> bool:
    """Whether most users got a server failure. A 429 is the limit doing its job."""
    failed = sum(
        item.kind.startswith("5") or item.kind in {"client_timeout", "connection_error"}
        for item in outcomes
    )
    return failed * 2 > len(outcomes)


def left_slots_behind(outcomes: list[Outcome]) -> bool:
    return any(item.kind.startswith("504") or item.kind in {"client_timeout", "connection_error"}
               for item in outcomes)


def show(level: dict) -> None:
    def seconds(value: float | None) -> str:
        return "-" if value is None else f"{value:.2f}s"

    print(f"\n{level['users']} users: {level['answers_per_second']} answers/s, "
          f"{level['elapsed_seconds']:.1f}s in total", flush=True)
    for name, part in (("all", level), *level["fuels"].items()):
        results = ", ".join(f"{kind}={count}" for kind, count in part["results"].items())
        print(f"  {name:<4} p50 {seconds(part['p50_seconds']):>8}  "
              f"p95 {seconds(part['p95_seconds']):>8}  max {seconds(part['max_seconds']):>8}  "
              f"{results}", flush=True)


async def run(target: Target, args: argparse.Namespace) -> list[dict]:
    levels = []
    largest = max(args.levels)
    sessions = [Session(target, account) for account in target.accounts]
    print(f"{len(sessions)} accounts, up to {math.ceil(largest / len(sessions))} "
          "simultaneous requests each. The server answers 429 beyond its limits.")
    limits = httpx.Limits(max_connections=largest, max_keepalive_connections=largest)
    timeout = httpx.Timeout(CLIENT_TIMEOUT_SECONDS, connect=15)
    try:
        async with httpx.AsyncClient(limits=limits, timeout=timeout) as client:
            for position, users in enumerate(args.levels):
                outcomes, elapsed = await run_level(client, target.api_url, sessions, users)
                levels.append(summarize(users, outcomes, elapsed))
                show(levels[-1])
                if position + 1 == len(args.levels):
                    break
                if overloaded(outcomes) and not args.keep_going:
                    print("\nStopped: most requests failed. Use --keep-going to continue.")
                    break
                pause = max(args.pause, TIMEOUT_PAUSE_SECONDS if left_slots_behind(outcomes) else 0)
                print(f"  waiting {pause:g}s", flush=True)
                await asyncio.sleep(pause)
    finally:
        await asyncio.gather(*(session.close() for session in sessions))
    return levels


def main() -> int:
    def level(value: str) -> int:
        number = int(value)
        if not 1 <= number <= 1000:
            raise argparse.ArgumentTypeError("must be between 1 and 1000")
        return number

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--levels", type=level, nargs="+", default=list(DEFAULT_LEVELS),
                        help="simultaneous users of each step")
    parser.add_argument("--pause", type=float, default=10,
                        help="seconds between steps, at least 30 after a timeout; "
                             "use 70 with the default server limits")
    parser.add_argument("--keep-going", action="store_true",
                        help="continue after a step where most requests failed")
    parser.add_argument("--output", type=Path, help="also write the report as JSON")
    args = parser.parse_args()
    try:
        levels = asyncio.run(run(load_target(os.environ), args))
    except StressError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    except httpx.HTTPError as error:
        print(f"error: sign-in failed ({type(error).__name__})", file=sys.stderr)
        return 2
    if args.output:
        args.output.write_text(json.dumps(levels, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
