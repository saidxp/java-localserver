#!/usr/bin/env python3
"""CGI demo that sets an explicit status and a JSON body, proving the server
parses a CGI 'Status:' header and content-type. Also echoes the method."""
import os
import sys

method = os.environ.get("REQUEST_METHOD", "GET")
cl = int(os.environ.get("CONTENT_LENGTH", "0") or 0)
body = sys.stdin.buffer.read(cl).decode("utf-8", "replace") if cl else ""

status = "201 Created" if method == "POST" else "200 OK"
print("Status: " + status)
print("Content-Type: application/json")
print("")
print('{"cgi":"status.py","method":"%s","echo":"%s"}' % (method, body.replace('"', "'")))
