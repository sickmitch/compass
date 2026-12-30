"""Real HAProxy and PgBouncer with the deployed configuration.

TEST_BALANCER_COMMAND starts docker_host/config/balancer/start.sh, on this host's network.
TEST_DATABASE_POOLER is the host:port of a PgBouncer in front of TEST_DATABASE_URL.
"""

import json
import os
import shlex
import socket
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import suppress
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import httpx
import pytest
from sqlalchemy import create_engine, text

from compass.db import pooled_url

pytestmark = pytest.mark.integration


class Server(ThreadingHTTPServer):
    request_queue_size = 128  # The default of 5 delays simultaneous connections by a second.


class Node:
    """A small API or router that can be stopped, or drop the next request."""

    def __init__(self, name, port=0):
        self.name, self.requests, self.drop, self.healthy = name, [], False, True
        self.busy, self.delay = False, 0.05
        node = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                while node.busy:  # The check waits, as behind the calculations of a router.
                    time.sleep(0.05)
                self.answer(200 if node.healthy else 503)

            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                node.requests.append(dict(self.headers))
                if node.drop:
                    node.drop = False
                    self.connection.shutdown(socket.SHUT_RDWR)
                    self.close_connection = True
                    return
                time.sleep(node.delay)
                self.answer(200)

            def answer(self, status):
                body = json.dumps({
                    "node": node.name, "forwarded": self.headers.get_all("X-Forwarded-For"),
                }).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_args):
                pass

        self.server = Server(("127.0.0.1", port), Handler)
        self.port = self.server.server_port
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def stop(self):
        self.server.shutdown()
        self.server.server_close()


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


@pytest.fixture(params=["api", "valhalla"])
def balanced(request):
    command = os.environ.get("TEST_BALANCER_COMMAND")
    if not command:
        pytest.skip("set TEST_BALANCER_COMMAND to test the balancer")
    nodes, port = [Node("one"), Node("two")], free_port()
    names = " ".join(f"127.0.0.1:{node.port}" for node in nodes)
    process = subprocess.Popen(
        [*shlex.split(command), request.param],
        env={**os.environ, "BALANCER_PORT": str(port), "API_NODES": f"{names} absent.invalid:8000",
             "API_PACKAGE_NODES": names.split()[0], "VALHALLA_NODES": names,
             "VALHALLA_NODE_CALLS": "0.5"},
    )
    try:
        with httpx.Client(base_url=f"http://127.0.0.1:{port}", timeout=10) as client:
            wait_for(lambda: post(client).status_code == 200)
            yield request.param, client, nodes
    finally:
        for node in nodes:
            node.busy = False
        process.terminate()
        process.wait(timeout=20)
        for node in nodes:
            node.stop()


@pytest.fixture
def with_worker():
    command = os.environ.get("TEST_BALANCER_COMMAND")
    if not command:
        pytest.skip("set TEST_BALANCER_COMMAND to test the balancer")
    # "graph" stands for graph-share, which answers whether every worker has the same map.
    nodes = {name: Node(name) for name in ("local", "worker", "graph")}
    port, address = free_port(), {name: f"127.0.0.1:{node.port}" for name, node in nodes.items()}
    process = subprocess.Popen(
        [*shlex.split(command), "valhalla"],
        env={**os.environ, "BALANCER_PORT": str(port), "VALHALLA_NODES": address["local"],
             "VALHALLA_NODE_CALLS": "3", "VALHALLA_WORKERS": address["worker"] + "*1",
             "GRAPH_SHARE": address["graph"]},
    )
    try:
        with httpx.Client(base_url=f"http://127.0.0.1:{port}", timeout=10) as client:
            wait_for(lambda: post(client).status_code == 200)
            yield client, nodes
    finally:
        process.terminate()
        process.wait(timeout=20)
        for node in nodes.values():
            node.stop()


def post(client, **headers):
    try:
        return client.post("/route", json={}, headers=headers)
    except httpx.TransportError:
        return httpx.Response(599)


def wait_for(check, timeout=20):
    deadline = time.monotonic() + timeout
    while not check():
        assert time.monotonic() < deadline, "the balancer did not reach the expected state"
        time.sleep(0.1)


def test_requests_are_shared_and_survive_the_loss_of_a_node(balanced):
    role, client, nodes = balanced
    with ThreadPoolExecutor(8) as executor:
        used = {r.json()["node"] for r in executor.map(lambda _: post(client), range(40))}
    assert used == {"one", "two"}

    # An unhealthy node leaves the rotation while it still accepts connections.
    nodes[1].healthy = False
    wait_for(lambda: {post(client).json()["node"] for _ in range(6)} == {"one"})
    nodes[1].healthy = True
    wait_for(lambda: {post(client).json()["node"] for _ in range(6)} == {"one", "two"})

    # A node that stops loses no request, even before the next health check.
    nodes[0].stop()
    assert [post(client).status_code for _ in range(20)] == [200] * 20

    # Only routing calls, which change nothing, are repeated after they reached a node.
    nodes[0] = Node("one", nodes[0].port)
    wait_for(lambda: {post(client).json()["node"] for _ in range(6)} == {"one", "two"})
    for node in nodes:
        node.requests.clear()
    nodes[0].drop = True
    statuses = [post(client).status_code for _ in range(4)]
    assert statuses.count(200) == (4 if role == "valhalla" else 3)


def test_busy_nodes_keep_receiving_requests(balanced):
    _role, client, nodes = balanced
    for node in nodes:
        node.busy = True
    # Two checks of 3 seconds used to take out every node here.
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        assert post(client).status_code == 200
        time.sleep(0.2)


def test_short_calls_and_old_plans_go_first(balanced):
    role, client, nodes = balanced
    if role == "api":
        pytest.skip("only routing calls have an order")
    nodes[1].healthy = False
    wait_for(lambda: {post(client).json()["node"] for _ in range(6)} == {"one"})
    nodes[0].requests.clear()
    nodes[0].delay = 1
    calls = [("running", "0"), ("young", "10"), ("old", "60000"), ("route", None)]
    with ThreadPoolExecutor(len(calls)) as executor:
        for name, age in calls:
            executor.submit(post, client, **{"X-Name": name}, **(
                {"X-Compass-Plan-Age": age} if age else {}
            ))
            time.sleep(0.2)
    served = [{k.lower(): v for k, v in seen.items()}["x-name"] for seen in nodes[0].requests]
    assert served == ["running", "route", "old", "young"]


def test_worker_has_its_own_limit_and_serves_only_the_same_map(with_worker):
    client, nodes = with_worker

    def used(calls=6):
        with ThreadPoolExecutor(calls) as executor:
            answers = list(executor.map(lambda _: post(client), range(calls)))
        assert {answer.status_code for answer in answers} == {200}
        return [answer.json()["node"] for answer in answers]

    wait_for(lambda: set(used()) == {"local", "worker"})
    for node in nodes.values():
        node.delay = 1
    for _ in range(3):
        assert sorted(used(4)) == ["local", "local", "local", "worker"]
    for node in nodes.values():
        node.delay = 0.05

    nodes["graph"].healthy = False  # The map differs, although the worker still answers.
    wait_for(lambda: set(used()) == {"local"})
    nodes["graph"].healthy = True
    wait_for(lambda: set(used()) == {"local", "worker"})

    # A worker that stops loses no call, even while the other node is full.
    for node in nodes.values():
        node.delay = 0.3
    nodes["worker"].stop()
    assert set(used(30)) == {"local"}

    # The same when only the router stops: the gateway of its host still accepts connections.
    nodes["worker"] = Node("worker", nodes["worker"].port)
    wait_for(lambda: set(used()) == {"local", "worker"})
    nodes["worker"].stop()
    with socket.create_server(("127.0.0.1", nodes["worker"].port), backlog=128) as gateway:
        def refuse():
            with suppress(OSError):
                while True:
                    gateway.accept()[0].close()

        threading.Thread(target=refuse, daemon=True).start()
        assert set(used(30)) == {"local"}
        gateway.shutdown(socket.SHUT_RDWR)


def test_api_gets_one_forwarding_header_and_packages_stay_on_their_host(balanced):
    role, client, _nodes = balanced
    if role == "valhalla":
        pytest.skip("internal calls carry no client address")
    packages = {client.get("/api/v1/offline-routing/packages").json()["node"] for _ in range(6)}
    assert packages == {"one"}  # The host that holds the files.
    assert post(client).json()["forwarded"] == ["127.0.0.1"]
    answer = post(client, **{"X-Forwarded-For": "203.0.113.2, 192.0.2.1"})
    assert answer.json()["forwarded"] == ["203.0.113.2, 192.0.2.1, 127.0.0.1"]


def test_pooler_shares_few_connections_and_keeps_the_limits():
    pooler, database = os.environ.get("TEST_DATABASE_POOLER"), os.environ.get("TEST_DATABASE_URL")
    if not pooler or not database:
        pytest.skip("set TEST_DATABASE_POOLER and TEST_DATABASE_URL to test the pooler")
    engine = create_engine(
        pooled_url(database, pooler, read_only=True), pool_size=80, max_overflow=0,
        connect_args={"prepare_threshold": None},
    )

    def query(number):
        with engine.begin() as connection:
            connection.execute(text("SET LOCAL plan_cache_mode = force_custom_plan"))
            row = connection.execute(text(
                "SELECT CAST(:number AS int), pg_backend_pid(), pg_sleep(0.01),"
                " current_setting('statement_timeout'), current_setting('lock_timeout')"
            ), {"number": number}).one()
            return row[0], row[1], row[3], row[4]

    try:
        with ThreadPoolExecutor(80) as executor:
            rows = list(executor.map(query, range(400)))
        assert [row[0] for row in rows] == list(range(400))
        assert len({row[1] for row in rows}) <= 49
        assert {row[2:] for row in rows} == {("15s", "3s")}
        with create_engine(pooled_url(database, pooler, read_only=False)).connect() as connection:
            assert connection.execute(text("SELECT 1")).scalar_one() == 1
    finally:
        engine.dispose()
