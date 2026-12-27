#!/usr/bin/env python3
"""Shared standard-library guards for XML, ZIP manifests and HTTPS downloads."""

import io
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

MAX_XML_BYTES = 16 * 1024 * 1024
MAX_ZIP_MEMBERS = 8192
MAX_ZIP_UNCOMPRESSED_BYTES = 512 * 1024 * 1024
MAX_ZIP_MEMBER_BYTES = 256 * 1024 * 1024
MAX_API_RESPONSE_BYTES = 16 * 1024 * 1024
MAX_LICENSE_BYTES = 1024 * 1024
MAX_DOWNLOAD_BYTES = 1024 * 1024 * 1024
CHUNK_SIZE = 1024 * 1024
HTTPS_PORT = 443

CENTRAL_HOSTS = frozenset({"central.sonatype.com"})
GITHUB_HOSTS = frozenset({
    "github.com",
    "release-assets.githubusercontent.com",
    "raw.githubusercontent.com",
})
HUGGINGFACE_HOSTS = frozenset({
    "huggingface.co",
    "cdn-lfs.huggingface.co",
    "cdn-lfs-us-1.huggingface.co",
    "cdn-lfs-eu-1.huggingface.co",
    "cdn-lfs.hf.co",
    "cdn-lfs-us-1.hf.co",
    "cdn-lfs-eu-1.hf.co",
    "cas-bridge.xethub.hf.co",
    "us.aws.cdn.hf.co",
})
NUGET_HOSTS = frozenset({"api.nuget.org"})

_UTF16_32_BOMS = (b"\xff\xfe\x00\x00", b"\x00\x00\xfe\xff", b"\xff\xfe", b"\xfe\xff")


class InputTooLarge(ValueError):
    """A response exceeded its permitted size."""


class UnsafeRedirectError(ValueError):
    """A redirect target was rejected."""


class NoDTDTreeBuilder(ET.TreeBuilder):
    def doctype(self, name, pubid, system):
        raise ET.ParseError("DTD/entity declarations are not allowed")



def parse_xml_bytes(data: bytes, *, max_bytes: int = MAX_XML_BYTES) -> ET.Element:
    """Parse bounded UTF-8 XML (optional UTF-8 BOM) with DTD/entities blocked."""
    if not isinstance(data, (bytes, bytearray)):
        raise ET.ParseError("XML input must be bytes")
    data = bytes(data)
    if not data:
        raise ET.ParseError("empty XML document")
    if len(data) > max_bytes:
        raise ET.ParseError(f"XML exceeds {max_bytes} bytes")
    if data.startswith(_UTF16_32_BOMS) or b"\x00" in data:
        raise ET.ParseError("UTF-16/UTF-32 XML is not supported")
    if data.startswith(b"\xef\xbb\xbf"):
        data = data[3:]
    try:
        data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise ET.ParseError(f"invalid UTF-8 XML: {error}") from None
    return ET.fromstring(data, parser=ET.XMLParser(target=NoDTDTreeBuilder()))


def parse_xml_file(path, *, max_bytes: int = MAX_XML_BYTES) -> ET.Element:
    """Read and parse an XML file without reading past the byte limit."""
    if path.stat().st_size > max_bytes:
        raise ET.ParseError(f"XML file exceeds {max_bytes} bytes")
    with path.open("rb") as stream:
        return parse_xml_bytes(stream.read(max_bytes + 1), max_bytes=max_bytes)


def copy_capped(source, target, limit: int, *, chunk_size: int = CHUNK_SIZE) -> int:
    """Copy until EOF, raising if the stream produces more than limit bytes."""
    if limit < 0:
        raise ValueError("negative stream limit")
    written = 0
    while written < limit:
        chunk = source.read(min(chunk_size, limit - written))
        if not chunk:
            return written
        # Confirm EOF before committing the last chunk. If that read fails,
        # a resumable download must still be visibly incomplete.
        if written + len(chunk) == limit:
            if source.read(1):
                raise InputTooLarge(f"stream exceeds {limit} bytes")
            target.write(chunk)
            return limit
        target.write(chunk)
        written += len(chunk)
    if source.read(1):
        raise InputTooLarge(f"stream exceeds {limit} bytes")
    return written


def read_bounded(stream, limit: int, *, chunk_size: int = CHUNK_SIZE) -> bytes:
    buffer = io.BytesIO()
    copy_capped(stream, buffer, limit, chunk_size=chunk_size)
    return buffer.getvalue()


def checked_zip_members(
    archive: zipfile.ZipFile,
    *,
    max_members: int = MAX_ZIP_MEMBERS,
    max_uncompressed: int = MAX_ZIP_UNCOMPRESSED_BYTES,
    max_member: int = MAX_ZIP_MEMBER_BYTES,
) -> list:
    """Validate the ZIP member manifest before any member is read or extracted."""
    members = archive.infolist()
    if len(members) > max_members:
        raise ValueError(f"ZIP has too many entries: {len(members)} > {max_members}")
    total = 0
    for info in members:
        if info.file_size < 0 or info.file_size > max_member:
            raise ValueError(f"ZIP entry too large: {info.filename}")
        total += info.file_size
        if total > max_uncompressed:
            raise ValueError("ZIP uncompressed size exceeds limit")
    return members


def read_zip_member(archive: zipfile.ZipFile, name: str, *, max_bytes: int = MAX_ZIP_MEMBER_BYTES) -> bytes:
    info = archive.getinfo(name)
    if info.file_size > max_bytes:
        raise ValueError(f"ZIP entry too large: {name}")
    with archive.open(info) as stream:
        return read_bounded(stream, max_bytes)


def strict_https_url(url: str, allowed_hosts) -> str:
    """Require HTTPS on port 443 without userinfo on an explicitly allowed host."""
    if any(c.isspace() or ord(c) < 32 or c == "\\" for c in url):
        raise ValueError("malformed HTTPS URL")
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != "https":
        raise ValueError("only HTTPS URLs are allowed")
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        raise ValueError("URL userinfo is not allowed")
    host = parsed.hostname
    if not host:
        raise ValueError("URL host is required")
    if host not in allowed_hosts:
        raise ValueError(f"host is not allowed: {host}")
    try:
        port = parsed.port
    except ValueError:
        raise ValueError("invalid URL port") from None
    if parsed.netloc.endswith(":") or (port is not None and port != HTTPS_PORT):
        raise ValueError("only HTTPS port 443 is allowed")
    return url


class StrictRedirectHandler(urllib.request.HTTPRedirectHandler):
    def __init__(self, allowed_hosts):
        self.allowed_hosts = frozenset(allowed_hosts)

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        try:
            strict_https_url(newurl, self.allowed_hosts)
        except ValueError as error:
            fp.close()
            raise UnsafeRedirectError(str(error)) from None
        return super().redirect_request(req, fp, code, msg, headers, newurl)


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        fp.close()
        raise UnsafeRedirectError("redirects are not allowed")


def https_opener(allowed_hosts, *, allow_redirects: bool = True) -> urllib.request.OpenerDirector:
    handler = StrictRedirectHandler(allowed_hosts) if allow_redirects else NoRedirectHandler()
    return urllib.request.build_opener(handler)


def open_checked(opener, url: str, allowed_hosts, *, timeout: float = 90, request=None):
    strict_https_url(url, allowed_hosts)
    if request is not None:
        strict_https_url(request.full_url, allowed_hosts)
    return opener.open(request if request is not None else url, timeout=timeout)
