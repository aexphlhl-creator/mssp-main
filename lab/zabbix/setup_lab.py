"""Bootstrap a local Zabbix lab for MSP_V2 and capture API fixtures.

Run after `docker compose up -d` (see README.md):
    python -I lab/zabbix/setup_lab.py --url http://localhost:8081

What it does (idempotent, safe to re-run):
  1. waits for the API, logs in as the image default Admin/zabbix
  2. creates host group "MSP Lab", hosts lab-agent-1/2 (Docker agents) and lab-offline-host
     (unresolvable DNS, so it becomes unavailable), all linked to "Linux by Zabbix agent"
  3. adds a trapper item with two triggers on lab-agent-1 and pushes a value so problems exist
  4. creates a read-only API user + API token, written to lab/zabbix/.lab-credentials-<ver>.json
  5. captures raw JSON responses with that token into
     backend/monitoring/src/test/resources/zabbix/<major.minor>/
Standard library only.
"""
import argparse
import json
import pathlib
import secrets
import string
import sys
import time
import urllib.error
import urllib.request

REPO = pathlib.Path(__file__).resolve().parents[2]
GROUP = "MSP Lab"
TEMPLATE = "Linux by Zabbix agent"
AGENT_HOSTS = ["lab-agent-1", "lab-agent-2"]
OFFLINE_HOST = "lab-offline-host"
API_USER = "msp-api"
TOKEN_NAME = "msp-portal-lab"
ITEM_PREFIXES = ["system.cpu", "vm.memory", "vfs.fs.dependent.size", "vfs.fs.size", "system.uptime", "net.if."]


class ZbxError(Exception):
    def __init__(self, err):
        super().__init__(f"{err.get('code')} {err.get('message')} {err.get('data')}")
        self.err = err


class Api:
    def __init__(self, url):
        self.url = url.rstrip("/") + ("" if url.endswith("api_jsonrpc.php") else "/api_jsonrpc.php")
        self.token = None
        self.bearer = True  # header auth needs Zabbix >= 6.4, body "auth" was removed in 7.2

    def raw(self, method, params, token=None, legacy_auth=False):
        body = {"jsonrpc": "2.0", "method": method, "params": params, "id": 1}
        headers = {"Content-Type": "application/json-rpc"}
        if token and (legacy_auth or not self.bearer):
            body["auth"] = token
        elif token:
            headers["Authorization"] = "Bearer " + token
        req = urllib.request.Request(self.url, json.dumps(body).encode(), headers)
        # host.create with a template can take over 30 s on a freshly started server
        with urllib.request.urlopen(req, timeout=120) as resp:
            return json.loads(resp.read().decode())

    def call(self, method, params, token=None):
        resp = self.raw(method, params, token if token is not None else self.token)
        if "error" in resp:
            raise ZbxError(resp["error"])
        return resp["result"]


def wait_for(what, fn, timeout_s, every_s=5):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        try:
            value = fn()
            if value:
                return value
        except (urllib.error.URLError, ConnectionError, TimeoutError, ZbxError) as e:
            last = e
        time.sleep(every_s)
    print(f"  ! gave up waiting for {what}" + (f" (last error: {last})" if last else ""))
    return None


def one(result, what):
    if not result:
        sys.exit(f"Not found: {what}")
    return result[0]


def ensure_hosts(api, groupid, templateid):
    existing = {h["host"]: h["hostid"] for h in api.call("host.get", {"output": ["hostid", "host"], "filter": {"host": AGENT_HOSTS + [OFFLINE_HOST]}})}
    for name in AGENT_HOSTS + [OFFLINE_HOST]:
        if name in existing:
            continue
        res = api.call("host.create", {
            "host": name,
            "groups": [{"groupid": groupid}],
            "templates": [{"templateid": templateid}],
            "interfaces": [{"type": 1, "main": 1, "useip": 0, "ip": "", "dns": name, "port": "10050"}],
        })
        existing[name] = res["hostids"][0]
        print(f"  + host {name}")
    return existing


def ensure_trapper_problems(api, hostid):
    items = api.call("item.get", {"hostids": [hostid], "filter": {"key_": "lab.test.value"}, "output": ["itemid"]})
    if items:
        itemid = items[0]["itemid"]
    else:
        itemid = api.call("item.create", {"hostid": hostid, "name": "Lab test value", "key_": "lab.test.value", "type": 2, "value_type": 3})["itemids"][0]
        for desc, expr, prio in [("Lab test value is elevated", ">50", 2), ("Lab test value is too high", ">90", 4)]:
            api.call("trigger.create", {"description": desc, "expression": f"last(/lab-agent-1/lab.test.value){expr}", "priority": prio})
        print("  + trapper item and 2 triggers on lab-agent-1")

    def push():
        res = api.call("history.push", [{"itemid": itemid, "value": "95"}])
        return all("error" not in d for d in res.get("data", [])) and res.get("response") == "success"
    if not wait_for("history.push accepted (server config cache)", push, 120):
        print("  ! trapper value not pushed, trapper problems will be missing")


def ensure_api_user(api, groupid):
    role = one(api.call("role.get", {"output": ["roleid", "name", "type"], "filter": {"type": 1}}), "a role of type User")
    groups = api.call("usergroup.get", {"output": ["usrgrpid"], "filter": {"name": "MSP API readers"}})
    usrgrpid = groups[0]["usrgrpid"] if groups else api.call("usergroup.create", {
        "name": "MSP API readers", "hostgroup_rights": [{"id": groupid, "permission": 2}]})["usrgrpids"][0]
    password = "".join(secrets.choice(string.ascii_letters + string.digits) for _ in range(20))
    users = api.call("user.get", {"output": ["userid"], "filter": {"username": API_USER}})
    if users:
        userid = users[0]["userid"]
        api.call("user.update", {"userid": userid, "passwd": password})
    else:
        userid = api.call("user.create", {"username": API_USER, "passwd": password, "roleid": role["roleid"], "usrgrps": [{"usrgrpid": usrgrpid}]})["userids"][0]
        print(f"  + read-only user {API_USER} (role {role['name']})")
    old = api.call("token.get", {"output": ["tokenid"], "userids": [userid], "filter": {"name": TOKEN_NAME}})
    if old:
        api.call("token.delete", [t["tokenid"] for t in old])
    tokenid = api.call("token.create", {"name": TOKEN_NAME, "userid": userid})["tokenids"][0]
    token = api.call("token.generate", [tokenid])[0]["token"]
    return password, token


def capture(api, token, groupid, hosts, out_dir, version):
    out_dir.mkdir(parents=True, exist_ok=True)

    def save(name, response):
        (out_dir / name).write_text(json.dumps(response, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"  = {out_dir.relative_to(REPO) / name}")

    host_ids = list(hosts.values())
    save("apiinfo.version.json", api.raw("apiinfo.version", []))
    save("host.get.json", api.raw("host.get", {
        "groupids": [groupid],
        "output": ["hostid", "host", "name", "status", "maintenance_status", "active_available"],
        "selectInterfaces": ["interfaceid", "ip", "dns", "useip", "type", "main", "available", "error"],
    }, token))
    save("item.get.json", api.raw("item.get", {
        "hostids": host_ids,
        "output": ["itemid", "hostid", "name", "key_", "value_type", "units", "lastvalue", "lastclock", "state", "status"],
        "monitored": True,
        "search": {"key_": ITEM_PREFIXES},
        "startSearch": True,
        "searchByAny": True,  # without it Zabbix ANDs the patterns of one field and returns nothing
    }, token))
    problems = api.raw("problem.get", {
        "hostids": host_ids,
        "recent": True,
        "output": ["eventid", "objectid", "clock", "name", "severity", "acknowledged", "r_eventid", "r_clock", "suppressed"],
        "sortfield": ["eventid"],
        "sortorder": "DESC",
    }, token)
    save("problem.get.json", problems)
    trigger_ids = sorted({p["objectid"] for p in problems.get("result", [])})
    if trigger_ids:
        save("trigger.get.json", api.raw("trigger.get", {"triggerids": trigger_ids, "output": ["triggerid"], "selectHosts": ["hostid"]}, token))
    save("error.invalid-token.json", api.raw("host.get", {"output": ["hostid"], "limit": 1}, "0" * 64))
    save("error.login-failed.json", api.raw("user.login", {"username": "no-such-user", "password": "wrong-password"}))
    save("legacy-auth-property.json", api.raw("host.get", {"output": ["hostid"], "limit": 1}, token, legacy_auth=True))


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--url", default="http://localhost:8081")
    ap.add_argument("--wait-minutes", type=float, default=10)
    args = ap.parse_args()
    api = Api(args.url)

    print(f"Waiting for Zabbix API at {api.url} ...")
    version = wait_for("apiinfo.version", lambda: api.raw("apiinfo.version", []).get("result"), 300)
    if not version:
        sys.exit(1)
    major_minor = ".".join(version.split(".")[:2])
    api.bearer = tuple(int(x) for x in version.split(".")[:2]) >= (6, 4)
    print(f"Zabbix {version}")

    api.token = wait_for("Admin login (DB schema)", lambda: api.call("user.login", {"username": "Admin", "password": "zabbix"}), 300)
    if not api.token:
        sys.exit(1)

    groups = api.call("hostgroup.get", {"output": ["groupid"], "filter": {"name": GROUP}})
    groupid = groups[0]["groupid"] if groups else api.call("hostgroup.create", {"name": GROUP})["groupids"][0]
    templateid = one(api.call("template.get", {"output": ["templateid"], "filter": {"name": TEMPLATE}}), TEMPLATE)["templateid"]
    hosts = ensure_hosts(api, groupid, templateid)
    ensure_trapper_problems(api, hosts["lab-agent-1"])
    password, token = ensure_api_user(api, groupid)

    creds_file = REPO / "lab" / "zabbix" / f".lab-credentials-{major_minor}.json"
    creds_file.write_text(json.dumps({
        "baseUrl": args.url, "version": version,
        "apiToken": token, "username": API_USER, "password": password,
    }, indent=2) + "\n", encoding="utf-8")
    print(f"Credentials written to {creds_file.relative_to(REPO)} (gitignored)")

    budget = args.wait_minutes * 60
    start = time.time()

    def remaining():
        return max(0, budget - (time.time() - start))

    print("Waiting for agent data, problems and the offline host to become unavailable ...")
    wait_for("CPU data on lab-agent-1", lambda: any(
        i["lastclock"] != "0" for i in api.call("item.get", {"hostids": [hosts["lab-agent-1"]], "filter": {"key_": "system.cpu.util"}, "output": ["lastclock"]})), remaining())
    wait_for("2 trapper problems", lambda: len(api.call("problem.get", {"hostids": [hosts["lab-agent-1"]], "output": ["eventid"]})) >= 2, remaining())
    wait_for("lab-offline-host unavailable", lambda: any(
        i["available"] == "2" for h in api.call("host.get", {"hostids": [hosts[OFFLINE_HOST]], "output": ["hostid"], "selectInterfaces": ["available"]}) for i in h["interfaces"]), remaining())

    print("Capturing fixtures with the read-only token ...")
    capture(api, token, groupid, hosts, REPO / "backend" / "monitoring" / "src" / "test" / "resources" / "zabbix" / major_minor, version)
    print("Done.")


if __name__ == "__main__":
    main()
