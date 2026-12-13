#!/usr/bin/env python3
"""Simple CGI demo: prints CGI headers, a blank line, then an HTML body.
Reports the environment the server passed in (PATH_INFO, method, query)."""
import os
import sys

method = os.environ.get("REQUEST_METHOD", "GET")
path_info = os.environ.get("PATH_INFO", "")
query = os.environ.get("QUERY_STRING", "")
script = os.environ.get("SCRIPT_FILENAME", "")

# CGI protocol: headers, blank line, body.
print("Content-Type: text/html")
print("")

print("<!DOCTYPE html><html><head><meta charset='utf-8'><title>CGI hello</title></head><body>")
print("<h1>Hello from CGI (hello.py)</h1>")
print("<ul>")
print("<li>REQUEST_METHOD: %s</li>" % method)
print("<li>PATH_INFO: %s</li>" % path_info)
print("<li>QUERY_STRING: %s</li>" % query)
print("<li>SCRIPT_FILENAME: %s</li>" % script)
print("</ul>")

cl = int(os.environ.get("CONTENT_LENGTH", "0") or 0)
if cl > 0:
    data = sys.stdin.buffer.read(cl)
    print("<p>Body (%d bytes): <code>%s</code></p>" % (cl, data.decode("utf-8", "replace")))

print("<p><a href='/'>back home</a></p>")
print("</body></html>")
