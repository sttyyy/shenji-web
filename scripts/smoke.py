"""Exercise the packaged application with disposable local data."""
import json
import re
import subprocess
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "target/shenji-p2.jar"
client = build_opener(ProxyHandler({}))


@contextmanager
def server(home):
    log = home / "boot.log"
    with log.open("wb") as output:
        proc = subprocess.Popen([
            "java", "-jar", str(JAR), "--server.address=127.0.0.1",
            "--server.port=0", f"--shenji.home={home}", "--spring.output.ansi.enabled=never",
        ], cwd=home, stdout=output, stderr=subprocess.STDOUT)
        try:
            for _ in range(360):
                match = re.search(rb"Tomcat started on port (\d+)", log.read_bytes())
                if match and proc.poll() is None:
                    yield f"http://127.0.0.1:{int(match[1])}"
                    return
                if proc.poll() is not None:
                    break
                time.sleep(0.25)
            raise RuntimeError(log.read_bytes()[-2500:].decode(errors="replace"))
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


def fetch(url, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    request = Request(url, data=data, headers={"Content-Type": "application/json"})
    with client.open(request, timeout=15) as response:
        return response.read()


def main():
    with tempfile.TemporaryDirectory(prefix="shenji-") as tmp:
        home = Path(tmp)
        with server(home) as base:
            if json.loads(fetch(base + "/api/v1/health")).get("status") != "ok":
                raise RuntimeError("Health check failed")
            html = fetch(base + "/").decode()
            for ext in ("js", "css"):
                asset = re.search(r'"/assets/[^"]+\.' + ext + '"', html)
                if not asset or not fetch(base + asset[0].strip('"')).strip():
                    raise RuntimeError(f"Missing bundled {ext}")
            project = json.loads(fetch(base + "/api/v1/projects", {"name": "验收项目"}))
        with server(home) as base:
            saved = json.loads(fetch(base + "/api/v1/projects/" + project["id"]))
            if saved["name"] != "验收项目":
                raise RuntimeError("Project did not survive restart")
    print("PASS: health, bundled UI, project creation and persistence after restart")


if __name__ == "__main__":
    main()
