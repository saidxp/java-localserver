#!/usr/bin/env python3
"""
Comprehensive functional tests for the LocalServer HTTP server.
Run with the server already started on the ports defined in config.json:
    python3 tests/run_tests.py [PORT_MAIN] [PORT_SECOND]
Defaults: 8080 and 9090. Exits non-zero if any check fails.
No third-party dependencies (stdlib only).
"""
import http.client
import socket
import sys
import threading
import concurrent.futures

MAIN_PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8080
SECOND_PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 9090
HOST = "127.0.0.1"

passed = 0
failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print(f"  PASS  {name}")
    else:
        failed += 1
        print(f"  FAIL  {name}  {detail}")


def req(method, path, body=None, headers=None, port=MAIN_PORT):
    conn = http.client.HTTPConnection(HOST, port, timeout=5)
    conn.request(method, path, body=body, headers=headers or {})
    r = conn.getresponse()
    data = r.read()
    status = r.status
    hdrs = {k.lower(): v for k, v in r.getheaders()}
    conn.close()
    return status, hdrs, data


def raw_request(payload, port=MAIN_PORT, read_all=True):
    s = socket.create_connection((HOST, port), timeout=5)
    s.sendall(payload)
    chunks = []
    try:
        while True:
            b = s.recv(4096)
            if not b:
                break
            chunks.append(b)
            if not read_all:
                break
    except socket.timeout:
        pass
    s.close()
    return b"".join(chunks)


print(f"Testing LocalServer on {HOST}:{MAIN_PORT} and {HOST}:{SECOND_PORT}\n")

# 1. static GET /
st, hd, body = req("GET", "/")
check("GET / -> 200", st == 200, f"got {st}")
check("GET / text/html", "text/html" in hd.get("content-type", ""))
check("GET / body present", b"LocalServer is running" in body)
check("Content-Length correct", int(hd.get("content-length", -1)) == len(body))

# 2. static file
st, hd, body = req("GET", "/about.html")
check("GET /about.html -> 200", st == 200)

# 3. 404 error page
st, hd, body = req("GET", "/does-not-exist.html")
check("GET missing -> 404", st == 404)
check("404 custom error page", b"404" in body)

# 4. 405 method not allowed + Allow header
st, hd, body = req("PUT", "/")
check("PUT / -> 405", st == 405)
check("405 has Allow header", "allow" in hd)

# 5. redirect route
st, hd, body = req("GET", "/moved")
check("GET /moved -> 301", st == 301)
check("301 has Location", hd.get("location") == "/index.html")

# 6. directory listing toggle
st, hd, body = req("GET", "/files/")
check("GET /files/ -> 200 listing", st == 200 and b"<li>" in body)

# 7. CGI GET with PATH_INFO + query
st, hd, body = req("GET", "/cgi/hello.py?name=world")
check("CGI GET -> 200", st == 200)
check("CGI got PATH_INFO", b"/cgi/hello.py" in body)
check("CGI got QUERY_STRING", b"name=world" in body)

# 8. CGI POST (body via stdin) + custom Status header parsing
st, hd, body = req("POST", "/cgi/status.py", body="hello-cgi",
                   headers={"Content-Type": "text/plain"})
check("CGI POST -> 201 (parsed CGI Status)", st == 201, f"got {st}")
check("CGI POST echoed body", b"hello-cgi" in body)

# 9. HEAD has Content-Length but no body
conn = http.client.HTTPConnection(HOST, MAIN_PORT, timeout=5)
conn.request("HEAD", "/")
r = conn.getresponse(); r.read(); conn.close()
check("HEAD / -> 200", r.status == 200)
check("HEAD Content-Length advertised", int(r.getheader("Content-Length", -1)) > 0)

# 10. raw file upload + read back + delete
st, hd, body = req("POST", "/uploads/?name=harness.txt", body="UPLOADED",
                   headers={"Content-Type": "application/octet-stream"})
check("raw upload -> 201", st == 201, f"got {st}")
st, hd, body = req("GET", "/uploads/harness.txt")
check("uploaded file readable", st == 200 and body == b"UPLOADED")
st, hd, body = req("DELETE", "/uploads/harness.txt")
check("DELETE -> 200", st == 200)
st, hd, body = req("GET", "/uploads/harness.txt")
check("deleted file -> 404", st == 404)

# 11. multipart/form-data upload
boundary = "XYZHARNESS"
part = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"f\"; "
        f"filename=\"mp.txt\"\r\nContent-Type: text/plain\r\n\r\nMPDATA\r\n--{boundary}--\r\n")
st, hd, body = req("POST", "/uploads/", body=part.encode(),
                   headers={"Content-Type": f"multipart/form-data; boundary={boundary}"})
check("multipart upload -> 201", st == 201, f"got {st}")
st, hd, body = req("GET", "/uploads/mp.txt")
check("multipart file saved correctly", st == 200 and body == b"MPDATA")
req("DELETE", "/uploads/mp.txt")

# 12. 413 payload too large (main limit is 1 MB)
big = b"0" * (2 * 1024 * 1024)
st, hd, body = req("POST", "/uploads/?name=big.bin", body=big,
                   headers={"Content-Type": "application/octet-stream"})
check("oversized body -> 413", st == 413, f"got {st}")

# 13. chunked transfer-encoding request (body decodes to "hello-world")
resp = raw_request(
    b"POST /cgi/status.py HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n"
    b"Connection: close\r\n\r\n"
    b"5\r\nhello\r\n6\r\n-world\r\n0\r\n\r\n")
check("chunked request handled (201)", b"201 Created" in resp, resp[:40])
check("chunked body decoded", b"hello-world" in resp, resp[:80])

# 14. path traversal blocked
st, hd, body = req("GET", "/%2e%2e/%2e%2e/etc/passwd")
check("path traversal -> 403", st == 403, f"got {st}")

# 15. malformed request -> 400
resp = raw_request(b"NOT-HTTP-GARBAGE\r\n\r\n")
check("malformed request -> 400", b"400" in resp, resp[:40])

# 16. keep-alive: two requests over one socket
conn = http.client.HTTPConnection(HOST, MAIN_PORT, timeout=5)
conn.request("GET", "/")
r1 = conn.getresponse(); r1.read()
conn.request("GET", "/about.html")
r2 = conn.getresponse(); r2.read()
conn.close()
check("keep-alive request 1", r1.status == 200)
check("keep-alive request 2 (same conn)", r2.status == 200)

# 17. second server on another port
st, hd, body = req("GET", "/", port=SECOND_PORT)
check("second server 9090 -> 200", st == 200)
check("second server content", b"Second server" in body)

# 18. sessions: Set-Cookie on first hit, counter increments with the cookie
st, hd, body = req("GET", "/session")
cookie = hd.get("set-cookie", "")
check("session sets cookie", "SESSIONID=" in cookie)
sid = cookie.split("SESSIONID=")[1].split(";")[0] if "SESSIONID=" in cookie else ""
st, hd2, body = req("GET", "/session", headers={"Cookie": f"SESSIONID={sid}"})
check("session visits increment to 2", b"2</b>" in body, body[-120:])
check("session reuses id (no new cookie)", "set-cookie" not in hd2)

# 19. concurrency on a single thread + server still alive afterward
def hit(_):
    try:
        s, _, _b = req("GET", "/")
        return s
    except Exception as e:
        return 0
with concurrent.futures.ThreadPoolExecutor(max_workers=100) as ex:
    results = list(ex.map(hit, range(300)))
ok = sum(1 for x in results if x == 200)
check("300 concurrent requests all 200", ok == 300, f"ok={ok}")

# 20. server survived the abuse
st, hd, body = req("GET", "/")
check("server alive after stress", st == 200)

print(f"\n==== {passed} passed, {failed} failed ====")
sys.exit(1 if failed else 0)
