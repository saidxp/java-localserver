#!/usr/bin/env perl
use strict;
use warnings;

my $method = $ENV{REQUEST_METHOD} // "GET";
my $path = $ENV{PATH_INFO} // "";
my $query = $ENV{QUERY_STRING} // "";
my $script = $ENV{SCRIPT_FILENAME} // "";
my $cl = $ENV{CONTENT_LENGTH} // 0;

my $body = "";
if ($cl > 0) {
    read(STDIN, $body, $cl);
    $body =~ s/&/&amp;/g;
    $body =~ s/</&lt;/g;
    $body =~ s/>/&gt;/g;
}

print "Content-Type: text/html\n\n";
print "<!DOCTYPE html><html><head><meta charset='utf-8'><title>Perl CGI hello</title></head><body>";
print "<h1>Hello from Perl CGI (hello.pl)</h1><ul>";
print "<li>REQUEST_METHOD: $method</li>";
print "<li>PATH_INFO: $path</li>";
print "<li>QUERY_STRING: $query</li>";
print "<li>SCRIPT_FILENAME: $script</li>";
print "</ul>";
if ($cl > 0) {
    print "<p>Body ($cl bytes): <code>$body</code></p>";
}
print "<p><a href='/'>back home</a></p>";
print "</body></html>\n";
