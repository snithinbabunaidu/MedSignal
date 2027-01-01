#!/usr/bin/env python3
"""Fills a local, empty MedSignal with a fictional hospital for a demo.

The recalls are real FDA data. The hospital, its people, its purchases and the lots of other products are
made up. It only talks to an app on this machine and makes its own passwords, which it writes to the file
given with --accounts (git-ignored under data/).

    python3 scripts/hospital/demo/seed.py --url http://127.0.0.1:8080 --accounts data/serving/demo-accounts.txt
"""
import argparse
import csv
import io
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
PEOPLE = [
    ("avery.admin", "Avery Admin (demo)", "admin"),
    ("priya.pharmacist", "Priya Pharmacist (demo)", "pharmacist"),
    ("noor.nurse", "Noor Nurse (demo)", "viewer"),
]
UNITS = ["Main pharmacy", "Intensive care", "Emergency", "Operating rooms", "Medical ward", "Infusion clinic"]


class App:
    def __init__(self, url):
        if urllib.parse.urlsplit(url).hostname not in ("127.0.0.1", "localhost", "::1"):
            sys.exit("The demo data is for an app on this machine only.")
        self.url = url.rstrip("/")
        cookies = urllib.request.HTTPCookieProcessor(CookieJar())
        self.open = urllib.request.build_opener(cookies).open

    def __call__(self, method, path, body=None):
        data = None if body is None else json.dumps(body).encode()
        headers = {"Content-Type": "application/json", "Origin": self.url, "User-Agent": "medsignal-demo"}
        request = urllib.request.Request(self.url + path, data, headers, method=method)
        try:
            with self.open(request, timeout=60) as answer:
                return json.loads(answer.read() or b"null")
        except urllib.error.HTTPError as e:
            sys.exit(f"{method} {path}: {e.code} {e.read().decode()[:400]}")


def wait_for_alerts(app):
    """The app loads the recalls and then looks for matches by itself; the first load takes minutes."""
    print("Waiting for the FDA's recalls and the first check against the purchases...", flush=True)
    began = time.time()
    while time.time() - began < 20 * 60:
        if app("GET", "/api/feed")["recalls"] and app("GET", "/api/alerts?state=open"):
            return
        time.sleep(5)
    print("No alerts yet. See Data health in the app, and app.log.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:8080")
    parser.add_argument("--accounts", required=True)
    args = parser.parse_args()
    app = App(args.url)
    if not app("GET", "/api/auth/setup")["needed"]:
        sys.exit("This app already has users: the demo data is only for an empty one.")
    accounts = [(u, n, r, "-".join(secrets.token_hex(3) for _ in range(3))) for u, n, r in PEOPLE]
    handle = os.open(args.accounts, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(handle, "w") as f:
        f.writelines(f"{role}\t{user}\t{password}\n" for user, _, role, password in accounts)
    user, name, _, password = accounts[0]
    app("POST", "/api/auth/setup", {"username": user, "name": name, "password": password})
    for u, n, r, p in accounts[1:]:
        # as in real use: the admin gives a first password and the person replaces it
        first = secrets.token_hex(12)
        app("POST", "/api/users", {"username": u, "name": n, "role": r, "password": first})
        person = App(args.url)
        person("POST", "/api/auth/login", {"username": u, "password": first})
        person("POST", "/api/auth/password", {"current": first, "password": p})

    with open(ROOT / "data/reference/formulary.csv", encoding="utf-8") as f:
        drugs = list(csv.DictReader(f))
    out = io.StringIO()
    writer = csv.writer(out, lineterminator="\n")
    writer.writerow(["name", "rxcui"])
    writer.writerows([d["ingredient"], d["rxcui"]] for d in drugs)
    app("POST", "/api/site/formulary", {"user": name, "fileName": "demo-formulary.csv", "csv": out.getvalue()})
    purchases = (HERE / "purchases.csv").read_text(encoding="utf-8")
    app("POST", "/api/purchases", {"user": name, "fileName": "demo-purchases.csv", "csv": purchases})
    for unit in UNITS:
        app("POST", "/api/units", {"name": unit})
    wait_for_alerts(app)
    print(f"Demo hospital ready. Accounts are in {args.accounts}.")


if __name__ == "__main__":
    main()
